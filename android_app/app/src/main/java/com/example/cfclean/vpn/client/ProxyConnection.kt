package com.example.cfclean.vpn.client

import com.example.cfclean.data.ProxyNode
import com.example.cfclean.data.ProxyProtocol
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A single proxied TCP stream. One instance is created per destination the
 * device connects to, so every stream can carry its own request header.
 */
interface ProxyConnection {
    interface Listener {
        fun onOpen()
        fun onData(data: ByteArray)
        fun onClosed(error: Throwable?)
    }

    /** Starts connecting and authenticating towards [destHost]:[destPort]. */
    fun start(destHost: String, destPort: Int, listener: Listener)

    /** Queues application bytes for the remote destination. */
    fun write(data: ByteArray)

    fun close()
}

class UnsupportedConfigException(message: String) : IOException(message)

object ProxyConnections {

    /** Returns null when the config can be tunnelled, otherwise a readable reason. */
    fun unsupportedReason(node: ProxyNode): String? {
        if (node.protocol != ProxyProtocol.VLESS) return null
        val transport = node.transport.lowercase().ifBlank { "tcp" }
        val security = node.security.lowercase().ifBlank { "none" }
        if (security == "reality") {
            return "Reality security needs X25519/uTLS, which this build does not implement. " +
                "Use a TLS or plain (security=none) config."
        }
        if (transport !in setOf("ws", "tcp", "raw")) {
            return "Transport \"$transport\" is not supported yet. " +
                "Supported: ws (WebSocket) and tcp/raw."
        }
        if (node.flow.isNotBlank() && transport != "ws") {
            return "Flow \"${node.flow}\" (XTLS Vision) is not supported. " +
                "Use a WebSocket config instead."
        }
        if (node.uuidOrPassword.isBlank()) {
            return "The VLESS config has no UUID."
        }
        return null
    }

    @Throws(UnsupportedConfigException::class)
    fun create(node: ProxyNode): ProxyConnection {
        unsupportedReason(node)?.let { throw UnsupportedConfigException(it) }
        return when (node.protocol) {
            ProxyProtocol.VLESS -> VlessConnection(node)
            ProxyProtocol.SHADOWSOCKS -> ShadowsocksConnection(node)
            ProxyProtocol.SOCKS -> Socks5Connection(node)
            ProxyProtocol.HTTP -> HttpProxyConnection(node)
        }
    }

    /**
     * Opens a real proxied connection to [targetHost]:[targetPort] and returns
     * the time to first byte once the tunnel is ready, or -1 on failure.
     * This validates the complete config instead of only a TCP handshake.
     */
    fun testConnect(
        node: ProxyNode,
        targetHost: String = "speed.cloudflare.com",
        targetPort: Int = 80,
        timeoutMs: Int = 12000
    ): Long {
        unsupportedReason(node)?.let { return -1L }
        val started = System.currentTimeMillis()
        val latch = CountDownLatch(1)
        var elapsed = -1L
        var opened = false
        val connection = try {
            create(node)
        } catch (_: Exception) {
            return -1L
        }
        connection.start(targetHost, targetPort, object : ProxyConnection.Listener {
            override fun onOpen() {
                opened = true
                elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
                latch.countDown()
            }

            override fun onData(data: ByteArray) = Unit

            override fun onClosed(error: Throwable?) {
                latch.countDown()
            }
        })
        try {
            latch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            connection.close()
        }
        return if (opened) elapsed else -1L
    }
}
