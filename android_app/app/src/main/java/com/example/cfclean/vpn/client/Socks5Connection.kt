package com.example.cfclean.vpn.client

import com.example.cfclean.data.ProxyNode
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Per-stream SOCKS5 TCP CONNECT client implementing [ProxyConnection].
 */
class Socks5Connection(private val node: ProxyNode) : ProxyConnection {

    private val username: String
    private val password: String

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
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(node.server, node.port), 12000)
            socket = s
            val input = s.getInputStream()
            val out = s.getOutputStream()
            output = out

            val hasAuth = username.isNotBlank() || password.isNotBlank()
            out.write(if (hasAuth) byteArrayOf(0x05, 0x01, 0x02) else byteArrayOf(0x05, 0x01, 0x00))
            out.flush()

            val greeting = readExact(input, 2) ?: throw Exception("SOCKS5 greeting closed")
            if (greeting[0] != 0x05.toByte()) throw Exception("Not a SOCKS5 server")
            val chosen = greeting[1].toInt() and 0xFF
            if (chosen == 0xFF) throw Exception("SOCKS5 authentication rejected")
            if (chosen == 0x02) {
                val u = username.toByteArray(Charsets.UTF_8)
                val p = password.toByteArray(Charsets.UTF_8)
                val auth = ByteArrayOutputStream().apply {
                    write(0x01)
                    write(u.size and 0xFF); write(u)
                    write(p.size and 0xFF); write(p)
                }.toByteArray()
                out.write(auth)
                out.flush()
                val authResp = readExact(input, 2) ?: throw Exception("SOCKS5 auth failed")
                if (authResp[1] != 0x00.toByte()) throw Exception("Invalid SOCKS5 credentials")
            }

            val req = ByteArrayOutputStream()
            req.write(0x05)
            req.write(0x01) // CONNECT
            req.write(0x00)
            val isIpv4 = destHost.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))
            val literal = if (isIpv4 || destHost.contains(":")) {
                runCatching { InetAddress.getByName(destHost) }.getOrNull()
            } else null
            when {
                isIpv4 && literal != null && literal.address.size == 4 -> {
                    req.write(0x01); req.write(literal.address)
                }
                destHost.contains(":") && literal != null && literal.address.size == 16 -> {
                    req.write(0x04); req.write(literal.address)
                }
                else -> {
                    val hostBytes = destHost.toByteArray(Charsets.UTF_8)
                    req.write(0x03); req.write(hostBytes.size and 0xFF); req.write(hostBytes)
                }
            }
            req.write((destPort ushr 8) and 0xFF)
            req.write(destPort and 0xFF)
            out.write(req.toByteArray())
            out.flush()

            val replyHead = readExact(input, 4) ?: throw Exception("SOCKS5 CONNECT failed")
            if (replyHead[1] != 0x00.toByte()) {
                throw Exception("SOCKS5 CONNECT error code: ${replyHead[1].toInt() and 0xFF}")
            }
            when (replyHead[3].toInt() and 0xFF) {
                0x01 -> readExact(input, 6)
                0x04 -> readExact(input, 18)
                0x03 -> {
                    val len = input.read()
                    if (len > 0) readExact(input, len + 2)
                }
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
            }, "socks5-reader").apply { isDaemon = true }.start()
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

    private fun readExact(input: InputStream, size: Int): ByteArray? {
        val buf = ByteArray(size)
        var read = 0
        while (read < size) {
            val n = input.read(buf, read, size - read)
            if (n < 0) return null
            read += n
        }
        return buf
    }

    override fun close() {
        closed = true
        runCatching { socket?.close() }
        socket = null
        output = null
    }
}
