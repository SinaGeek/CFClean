package com.example.cfclean.vpn.client

import android.util.Log
import com.example.cfclean.data.ProxyNode
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * VLESS client for the two transports that can be implemented without native
 * code: WebSocket (ws/wss) and raw TCP (tcp/tls). Every destination gets its own
 * stream, as required by the VLESS protocol: the request header is sent exactly
 * once, followed by raw payload bytes.
 */
class VlessConnection(private val node: ProxyNode) : ProxyConnection {

    private val tag = "VlessConnection"
    private val sniHost = node.sni.ifBlank { node.hostHeader.ifBlank { node.server } }
    private val transport = node.transport.lowercase().ifBlank { "tcp" }
    private val useTls = node.security.equals("tls", ignoreCase = true)

    @Volatile
    private var ws: WebSocket? = null

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var output: OutputStream? = null

    @Volatile
    private var opened = false

    @Volatile
    private var closed = false

    private var listener: ProxyConnection.Listener? = null
    private var destination: Pair<String, Int>? = null
    private val pending = ArrayDeque<ByteArray>()
    private var pendingBytes = 0

    // VLESS server response begins with [version:1][addons_len:1][addons:addons_len].
    // We strip those header bytes once before passing payload bytes to the TCP stream.
    private var responseHeaderRemaining = -1
    private val responseHeaderBuf = ByteArrayOutputStream()
    private var responseHeaderParsed = false

    override fun start(destHost: String, destPort: Int, listener: ProxyConnection.Listener) {
        this.listener = listener
        destination = destHost to destPort
        try {
            if (transport == "ws") startWebSocket(destHost, destPort)
            else startRawSocket(destHost, destPort)
        } catch (e: Exception) {
            listener.onClosed(e)
        }
    }

    // ---------------------------------------------------------------- WebSocket

    private fun startWebSocket(destHost: String, destPort: Int) {
        val scheme = if (useTls) "wss" else "ws"
        val path = node.path.ifBlank { "/" }.let { if (it.startsWith("/")) it else "/$it" }
        val url = "$scheme://$sniHost:${node.port}$path"
        val hostHeader = node.hostHeader.ifBlank { sniHost }

        val request = Request.Builder()
            .url(url)
            .header("Host", hostHeader)
            .header("User-Agent", "Mozilla/5.0")
            .build()

        ws = clients.clientFor(node).newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed) {
                    webSocket.cancel()
                    return
                }
                try {
                    webSocket.send(okio.ByteString.of(*buildRequestHeader(destHost, destPort)))
                    opened = true
                    flushPending(webSocket)
                    this@VlessConnection.listener?.onOpen()
                } catch (e: Exception) {
                    this@VlessConnection.listener?.onClosed(e)
                    close()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                if (!closed) deliverServerBytes(bytes.toByteArray())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!closed && text.isNotEmpty()) {
                    deliverServerBytes(text.toByteArray(Charsets.ISO_8859_1))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!closed) {
                    val detail = response?.let { " (HTTP ${it.code})" } ?: ""
                    this@VlessConnection.listener?.onClosed(
                        Exception("WebSocket handshake failed$detail: ${t.message}", t)
                    )
                }
                close()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!closed) this@VlessConnection.listener?.onClosed(null)
                close()
            }
        })
    }

    private fun flushPending(webSocket: WebSocket) {
        synchronized(pending) {
            for (chunk in pending) {
                if (!webSocket.send(okio.ByteString.of(*chunk))) {
                    // Buffer full: wait briefly for the network thread to drain it.
                    var waited = 0
                    while (webSocket.queueSize() > 1_000_000 && waited < 5000 && !closed) {
                        Thread.sleep(10)
                        waited += 10
                    }
                }
            }
            pending.clear()
            pendingBytes = 0
        }
    }

    // ------------------------------------------------------------------ raw TCP

    private fun startRawSocket(destHost: String, destPort: Int) {
        val raw = Socket()
        raw.tcpNoDelay = true
        raw.connect(java.net.InetSocketAddress(node.server, node.port), 12000)
        val stream: Socket = if (useTls) wrapTls(raw) else raw
        socket = stream
        val out = stream.getOutputStream()
        output = out

        out.write(buildRequestHeader(destHost, destPort))
        out.flush()
        opened = true
        flushPendingRaw(out)
        listener?.onOpen()

        Thread({
            val buffer = ByteArray(16 * 1024)
            try {
                val input: InputStream = stream.getInputStream()
                while (!closed) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) deliverServerBytes(buffer.copyOf(read))
                }
                if (!closed) listener?.onClosed(null)
            } catch (e: Exception) {
                if (!closed) listener?.onClosed(e)
            } finally {
                close()
            }
        }, "vless-raw-reader").apply { isDaemon = true }.start()
    }

    private fun wrapTls(raw: Socket): SSLSocket {
        val factory = if (node.allowInsecure) clients.insecureFactory else SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = factory.createSocket(raw, sniHost, node.port, true) as SSLSocket
        ssl.soTimeout = 0
        val params = ssl.sslParameters
        params.serverNames = listOf(javax.net.ssl.SNIHostName(sniHost))
        if (!node.allowInsecure) {
            params.endpointIdentificationAlgorithm = "HTTPS"
        }
        ssl.sslParameters = params
        ssl.startHandshake()
        return ssl
    }

    // ------------------------------------------------------------------- writes

    override fun write(data: ByteArray) {
        if (data.isEmpty() || closed) return
        if (transport == "ws") {
            val webSocket = ws
            if (webSocket != null && opened) {
                var attempts = 0
                while (webSocket.queueSize() > 2_000_000 && attempts < 500) {
                    Thread.sleep(10)
                    attempts++
                }
                webSocket.send(okio.ByteString.of(*data))
            } else {
                bufferPending(data)
            }
        } else {
            val out = output
            if (out != null && opened) {
                out.write(data)
                out.flush()
            } else {
                bufferPending(data)
            }
        }
    }

    private fun bufferPending(data: ByteArray) {
        synchronized(pending) {
            if (pendingBytes > 1_000_000) return
            pending.add(data)
            pendingBytes += data.size
        }
    }

    private fun flushPendingRaw(out: OutputStream) {
        synchronized(pending) {
            for (chunk in pending) {
                out.write(chunk)
            }
            out.flush()
            pending.clear()
            pendingBytes = 0
        }
    }

    // ----------------------------------------------------------- VLESS request

    private fun deliverServerBytes(data: ByteArray) {
        if (data.isEmpty() || closed) return
        if (responseHeaderParsed) {
            listener?.onData(data)
            return
        }
        var offset = 0
        while (offset < data.size && !responseHeaderParsed) {
            if (responseHeaderRemaining < 0) {
                responseHeaderBuf.write(data[offset].toInt() and 0xFF)
                offset++
                if (responseHeaderBuf.size() == 2) {
                    val hdr = responseHeaderBuf.toByteArray()
                    val addonsLen = hdr[1].toInt() and 0xFF
                    if (addonsLen == 0) {
                        responseHeaderParsed = true
                    } else {
                        responseHeaderRemaining = addonsLen
                    }
                }
            } else {
                val take = minOf(responseHeaderRemaining, data.size - offset)
                offset += take
                responseHeaderRemaining -= take
                if (responseHeaderRemaining == 0) {
                    responseHeaderParsed = true
                }
            }
        }
        if (responseHeaderParsed && offset < data.size) {
            listener?.onData(data.copyOfRange(offset, data.size))
        }
    }

    private fun buildRequestHeader(destHost: String, destPort: Int): ByteArray {
        val uuidBytes = try {
            val u = UUID.fromString(node.uuidOrPassword.trim())
            val buffer = java.nio.ByteBuffer.allocate(16)
            buffer.putLong(u.mostSignificantBits)
            buffer.putLong(u.leastSignificantBits)
            buffer.array()
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid VLESS UUID: ${node.uuidOrPassword}")
        }
        val out = ByteArrayOutputStream()
        out.write(0) // version
        out.write(uuidBytes)
        out.write(0) // no addons
        out.write(1) // command: TCP
        out.write((destPort shr 8) and 0xFF)
        out.write(destPort and 0xFF)

        val literal = runCatching { java.net.InetAddress.getByName(destHost) }.getOrNull()
        when {
            destHost.contains(":") && literal != null && literal.address.size == 16 -> {
                out.write(3) // IPv6
                out.write(literal.address)
            }
            literal != null && literal.address.size == 4 && isLiteralIp(destHost) -> {
                out.write(1) // IPv4
                out.write(literal.address)
            }
            else -> {
                val bytes = destHost.toByteArray(Charsets.UTF_8)
                out.write(2) // domain
                out.write(bytes.size and 0xFF)
                out.write(bytes)
            }
        }
        return out.toByteArray()
    }

    private fun isLiteralIp(host: String): Boolean =
        host.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))

    override fun close() {
        closed = true
        runCatching { ws?.cancel() }
        ws = null
        runCatching { socket?.close() }
        socket = null
        output = null
    }

    private object clients {
        private val cache = ConcurrentHashMap<String, OkHttpClient>()

        val insecureFactory: SSLSocketFactory by lazy {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, trustAll, SecureRandom())
            ctx.socketFactory
        }

        fun clientFor(node: ProxyNode): OkHttpClient {
            val key = listOf(node.server, node.port, node.sni, node.allowInsecure.toString()).joinToString("|")
            return cache.getOrPut(key) {
                val builder = OkHttpClient.Builder()
                    .connectTimeout(12, TimeUnit.SECONDS)
                    .readTimeout(0, TimeUnit.SECONDS)
                    .writeTimeout(0, TimeUnit.SECONDS)
                    .retryOnConnectionFailure(true)
                    .dns(object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> {
                            val target = node.sni.ifBlank { node.hostHeader.ifBlank { node.server } }
                            return if (hostname.equals(target, ignoreCase = true)) {
                                Dns.SYSTEM.lookup(node.server)
                            } else {
                                Dns.SYSTEM.lookup(hostname)
                            }
                        }
                    })
                if (node.allowInsecure) {
                    builder.sslSocketFactory(insecureFactory, object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    })
                    builder.hostnameVerifier { _, _ -> true }
                }
                builder.build()
            }
        }
    }
}
