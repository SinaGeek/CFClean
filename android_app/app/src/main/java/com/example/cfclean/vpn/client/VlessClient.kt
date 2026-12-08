package com.example.cfclean.vpn.client

import okhttp3.*
import okhttp3.internal.closeQuietly
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Lightweight VLESS over WebSocket/TLS client.
 * Implements VLESS protocol spec without native libraries.
 * Routes via Clean Cloudflare IP with custom SNI header.
 */
class VlessClient(
    private val uuid: String,
    private val serverHost: String,
    private val serverPort: Int,
    private val cleanIp: String,
    private val path: String = "/",
    private val sni: String = serverHost
) {
    private val client = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                // Force DNS resolution: serverHost -> cleanIp (bypass DNS, use Clean IP directly)
                return if (hostname.equals(serverHost, ignoreCase = true)) {
                    listOf(InetAddress.getByName(cleanIp))
                } else {
                    Dns.SYSTEM.lookup(hostname)
                }
            }
        })
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(0, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var onReceive: ((ByteArray) -> Unit)? = null

    fun connect(
        onConnected: () -> Unit,
        onDataReceived: (ByteArray) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        this.onReceive = onDataReceived
        val wsUrl = "wss://$serverHost:$serverPort$path"

        val request = Request.Builder()
            .url(wsUrl)
            .header("Host", sni)
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onConnected()
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                onDataReceived(bytes.toByteArray())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onError(t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                // Connection closed
            }
        })
    }

    /**
     * Sends a TCP/UDP packet over VLESS WebSocket.
     * VLESS request format:
     * [version: 1][uuid: 16][addons length: 1][addons][command: 1][port: 2][addr type: 1][addr][payload]
     */
    fun sendPacket(
        destHost: String,
        destPort: Int,
        payload: ByteArray,
        isTcp: Boolean = true
    ) {
        val ws = webSocket ?: return
        val vlessPacket = buildVlessRequest(destHost, destPort, payload, isTcp)
        ws.send(okio.ByteString.of(*vlessPacket))
    }

    private fun buildVlessRequest(
        destHost: String,
        destPort: Int,
        payload: ByteArray,
        isTcp: Boolean
    ): ByteArray {
        val out = ByteArrayOutputStream()
        // Version
        out.write(0)
        // UUID (16 bytes)
        val uuidBytes = uuidToBytes(uuid)
        out.write(uuidBytes)
        // Addons length (0 = no addons)
        out.write(0)
        // Command: 1 = TCP, 2 = UDP
        out.write(if (isTcp) 1 else 2)
        // Port (big-endian 2 bytes)
        out.write((destPort shr 8) and 0xFF)
        out.write(destPort and 0xFF)
        // Address type + address
        val addr = InetAddress.getByName(destHost)
        if (addr.address.size == 4) {
            // IPv4: type = 1
            out.write(1)
            out.write(addr.address)
        } else {
            // IPv6: type = 3
            out.write(3)
            out.write(addr.address)
        }
        // Payload
        out.write(payload)
        return out.toByteArray()
    }

    private fun uuidToBytes(uuid: String): ByteArray {
        val u = UUID.fromString(uuid)
        val buffer = ByteBuffer.allocate(16)
        buffer.putLong(u.mostSignificantBits)
        buffer.putLong(u.leastSignificantBits)
        return buffer.array()
    }

    fun close() {
        webSocket?.close(1000, "Client closing")
        webSocket = null
    }
}
