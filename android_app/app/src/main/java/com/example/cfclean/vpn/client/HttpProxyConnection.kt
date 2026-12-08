package com.example.cfclean.vpn.client

import android.util.Base64
import com.example.cfclean.data.ProxyNode
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Per-stream HTTP/HTTPS CONNECT tunnel implementing [ProxyConnection].
 */
class HttpProxyConnection(private val node: ProxyNode) : ProxyConnection {

    private val username: String
    private val password: String
    private val useTls = node.rawUri.startsWith("https://", ignoreCase = true) ||
        node.security.equals("tls", ignoreCase = true)

    init {
        val parts = node.uuidOrPassword.split(":", limit = 2)
        username = parts.getOrNull(0) ?: ""
        password = parts.getOrNull(1) ?: ""
    }

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var output: OutputStream? = null

    @Volatile
    private var opened = false

    @Volatile
    private var closed = false

    private var listener: ProxyConnection.Listener? = null
    private val pending = ArrayDeque<ByteArray>()
    private var pendingBytes = 0

    override fun start(destHost: String, destPort: Int, listener: ProxyConnection.Listener) {
        this.listener = listener
        try {
            val raw = Socket()
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(node.server, node.port), 12000)
            val s: Socket = if (useTls) {
                (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, node.server, node.port, true)
                    .also { (it as SSLSocket).startHandshake() }
            } else raw
            socket = s

            val input = s.getInputStream()
            val out = s.getOutputStream()
            output = out

            val req = buildString {
                append("CONNECT ").append(destHost).append(":").append(destPort).append(" HTTP/1.1\r\n")
                append("Host: ").append(destHost).append(":").append(destPort).append("\r\n")
                if (username.isNotBlank() || password.isNotBlank()) {
                    val token = Base64.encodeToString(
                        "$username:$password".toByteArray(Charsets.UTF_8),
                        Base64.NO_WRAP
                    )
                    append("Proxy-Authorization: Basic ").append(token).append("\r\n")
                }
                append("Proxy-Connection: keep-alive\r\n\r\n")
            }
            out.write(req.toByteArray(Charsets.ISO_8859_1))
            out.flush()

            // Read HTTP headers up to \r\n\r\n. Any bytes after \r\n\r\n belong to the tunnelled stream.
            val headerBuf = ByteArrayOutputStream()
            val oneByte = ByteArray(1)
            var matched = 0
            while (true) {
                val n = input.read(oneByte)
                if (n <= 0) throw Exception("HTTP CONNECT closed before response")
                val b = oneByte[0].toInt() and 0xFF
                headerBuf.write(b)
                matched = when {
                    matched == 0 && b == '\r'.code -> 1
                    matched == 1 && b == '\n'.code -> 2
                    matched == 2 && b == '\r'.code -> 3
                    matched == 3 && b == '\n'.code -> 4
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (matched == 4) break
                if (headerBuf.size() > 16384) throw Exception("HTTP CONNECT response header too large")
            }

            val statusLine = headerBuf.toString("ISO-8859-1").lineSequence().firstOrNull().orEmpty()
            val code = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            if (code !in 200..299) {
                throw Exception("HTTP CONNECT rejected: $statusLine")
            }

            opened = true
            flushPending(out)
            listener.onOpen()

            Thread({
                val buf = ByteArray(16 * 1024)
                try {
                    while (!closed) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) listener.onData(buf.copyOf(n))
                    }
                    if (!closed) listener.onClosed(null)
                } catch (e: Exception) {
                    if (!closed) listener.onClosed(e)
                } finally {
                    close()
                }
            }, "http-proxy-reader").apply { isDaemon = true }.start()
        } catch (e: Exception) {
            listener.onClosed(e)
            close()
        }
    }

    override fun write(data: ByteArray) {
        if (data.isEmpty() || closed) return
        val out = output
        if (out == null || !opened) {
            synchronized(pending) {
                if (pendingBytes < 1_000_000) {
                    pending.add(data)
                    pendingBytes += data.size
                }
            }
            return
        }
        try {
            out.write(data)
            out.flush()
        } catch (e: Exception) {
            listener?.onClosed(e)
            close()
        }
    }

    private fun flushPending(out: OutputStream) {
        synchronized(pending) {
            for (chunk in pending) out.write(chunk)
            out.flush()
            pending.clear()
            pendingBytes = 0
        }
    }

    override fun close() {
        closed = true
        runCatching { socket?.close() }
        socket = null
        output = null
    }
}
