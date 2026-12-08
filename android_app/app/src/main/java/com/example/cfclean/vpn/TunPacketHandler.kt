package com.example.cfclean.vpn

import android.util.Log
import com.example.cfclean.data.ProxyNode
import com.example.cfclean.data.ProxyProtocol
import com.example.cfclean.vpn.client.*
import java.nio.ByteBuffer

/**
 * TUN packet handler: parses IP packets from Android VPN TUN interface,
 * extracts TCP/UDP streams, and multiplexes them through the active proxy client.
 */
class TunPacketHandler(private val node: ProxyNode) {
    private val tag = "TunPacketHandler"
    private var activeClient: Any? = null

    fun start(
        onConnected: () -> Unit,
        onDataReceived: (ByteArray) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        when (node.protocol) {
            ProxyProtocol.VLESS -> {
                val client = VlessClient(
                    uuid = node.uuidOrPassword,
                    serverHost = node.server,
                    serverPort = node.port,
                    cleanIp = node.server, // Use server as clean IP for now (can be overridden)
                    path = node.path,
                    sni = node.sni.ifBlank { node.server }
                )
                activeClient = client
                client.connect(onConnected, onDataReceived, onError)
            }
            ProxyProtocol.SHADOWSOCKS -> {
                val parts = node.uuidOrPassword.split(":")
                val method = parts.getOrNull(0) ?: "aes-128-gcm"
                val password = parts.getOrNull(1) ?: node.uuidOrPassword
                val client = ShadowsocksClient(node.server, node.port, password, method)
                activeClient = client
                client.connect(onConnected, onDataReceived, onError)
            }
            ProxyProtocol.HTTP -> {
                val parts = node.uuidOrPassword.split(":")
                val username = parts.getOrNull(0) ?: ""
                val password = parts.getOrNull(1) ?: ""
                val client = HttpProxyClient(node.server, node.port, username, password)
                activeClient = client
                // HTTP proxy doesn't have persistent connection; tested on-demand
                onConnected()
            }
            ProxyProtocol.SOCKS -> {
                val parts = node.uuidOrPassword.split(":")
                val username = parts.getOrNull(0) ?: ""
                val password = parts.getOrNull(1) ?: ""
                val client = Socks5Client(node.server, node.port, username, password)
                activeClient = client
                // SOCKS5 connects per destination; signal ready
                onConnected()
            }
        }
    }

    /**
     * Processes one IP packet from the TUN interface.
     * Extracts destination and forwards via the active proxy.
     */
    fun processPacket(packetData: ByteArray): ByteArray? {
        if (packetData.isEmpty()) return null

        val buffer = ByteBuffer.wrap(packetData)
        val versionAndHeaderLength = buffer.get().toInt() and 0xFF
        val version = versionAndHeaderLength shr 4

        if (version == 4) {
            return processIpv4Packet(packetData)
        } else if (version == 6) {
            return processIpv6Packet(packetData)
        }

        return null
    }

    private fun processIpv4Packet(packetData: ByteArray): ByteArray? {
        if (packetData.size < 20) return null

        val buffer = ByteBuffer.wrap(packetData)
        val versionAndHeaderLength = buffer.get().toInt() and 0xFF
        val headerLength = (versionAndHeaderLength and 0x0F) * 4

        if (packetData.size < headerLength) return null

        // Skip to protocol field (byte 9)
        buffer.position(9)
        val protocol = buffer.get().toInt() and 0xFF

        // Extract source and dest IP (bytes 12-19)
        buffer.position(12)
        val srcIp = ByteArray(4)
        buffer.get(srcIp)
        val destIp = ByteArray(4)
        buffer.get(destIp)

        // Extract payload
        buffer.position(headerLength)
        val payload = ByteArray(packetData.size - headerLength)
        buffer.get(payload)

        val destHost = formatIpv4(destIp)
        val destPort = extractPort(payload, protocol)

        if (destPort <= 0) return null

        // Forward via active proxy
        forwardToProxy(destHost, destPort, payload, protocol == 6)

        return null
    }

    private fun processIpv6Packet(packetData: ByteArray): ByteArray? {
        if (packetData.size < 40) return null

        val buffer = ByteBuffer.wrap(packetData)
        // Skip version/class/label (4 bytes)
        buffer.position(4)
        val payloadLength = buffer.short.toInt() and 0xFFFF
        val nextHeader = buffer.get().toInt() and 0xFF

        // Extract source and dest IPv6 (16 bytes each)
        buffer.position(8)
        val srcIp = ByteArray(16)
        buffer.get(srcIp)
        val destIp = ByteArray(16)
        buffer.get(destIp)

        // Extract payload
        buffer.position(40)
        val payload = ByteArray(minOf(payloadLength, packetData.size - 40))
        buffer.get(payload)

        val destHost = formatIpv6(destIp)
        val destPort = extractPort(payload, nextHeader)

        if (destPort <= 0) return null

        forwardToProxy(destHost, destPort, payload, nextHeader == 6)

        return null
    }

    private fun extractPort(transportHeader: ByteArray, protocol: Int): Int {
        // TCP (6) and UDP (17): port is at bytes 2-3 of transport header
        if (transportHeader.size < 4) return -1
        if (protocol != 6 && protocol != 17) return -1

        val buffer = ByteBuffer.wrap(transportHeader)
        buffer.position(2) // Destination port offset
        return buffer.short.toInt() and 0xFFFF
    }

    private fun forwardToProxy(destHost: String, destPort: Int, payload: ByteArray, isTcp: Boolean) {
        when (val client = activeClient) {
            is VlessClient -> {
                client.sendPacket(destHost, destPort, payload, isTcp)
            }
            is ShadowsocksClient -> {
                client.sendPacket(destHost, destPort, payload)
            }
            is Socks5Client -> {
                // SOCKS5 requires per-destination connect; simplified here
                Log.d(tag, "SOCKS5 forward to $destHost:$destPort")
            }
            is HttpProxyClient -> {
                // HTTP CONNECT tunnel; requires explicit connection per dest
                Log.d(tag, "HTTP proxy forward to $destHost:$destPort")
            }
        }
    }

    private fun formatIpv4(bytes: ByteArray): String {
        return bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }
    }

    private fun formatIpv6(bytes: ByteArray): String {
        val parts = mutableListOf<String>()
        for (i in bytes.indices step 2) {
            val value = ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
            parts.add(value.toString(16))
        }
        return parts.joinToString(":")
    }

    fun stop() {
        when (val client = activeClient) {
            is VlessClient -> client.close()
            is ShadowsocksClient -> client.close()
            is Socks5Client -> client.close()
        }
        activeClient = null
    }
}
