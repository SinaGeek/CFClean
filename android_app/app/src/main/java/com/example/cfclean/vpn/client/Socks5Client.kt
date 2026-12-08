package com.example.cfclean.vpn.client

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Lightweight SOCKS5 proxy client.
 * Implements SOCKS5 handshake and CONNECT command.
 */
class Socks5Client(
    private val proxyHost: String,
    private val proxyPort: Int,
    private val username: String = "",
    private val password: String = ""
) {
    private var socket: Socket? = null

    fun connect(
        destHost: String,
        destPort: Int,
        onConnected: () -> Unit,
        onDataReceived: (ByteArray) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        try {
            socket = Socket()
            socket!!.connect(java.net.InetSocketAddress(proxyHost, proxyPort), 15000)
            val input = socket!!.getInputStream()
            val output = socket!!.getOutputStream()

            // SOCKS5 greeting
            val authMethod = if (username.isNotBlank()) 0x02.toByte() else 0x00.toByte()
            output.write(byteArrayOf(0x05, 0x01, authMethod))
            output.flush()

            val greetingResponse = ByteArray(2)
            input.read(greetingResponse)
            if (greetingResponse[0] != 0x05.toByte()) {
                throw Exception("Invalid SOCKS5 version")
            }

            // Authentication if required
            if (greetingResponse[1] == 0x02.toByte()) {
                val authRequest = ByteArrayOutputStream()
                authRequest.write(0x01) // version
                authRequest.write(username.length)
                authRequest.write(username.toByteArray())
                authRequest.write(password.length)
                authRequest.write(password.toByteArray())
                output.write(authRequest.toByteArray())
                output.flush()

                val authResponse = ByteArray(2)
                input.read(authResponse)
                if (authResponse[1] != 0x00.toByte()) {
                    throw Exception("SOCKS5 authentication failed")
                }
            }

            // CONNECT request
            val connectRequest = buildConnectRequest(destHost, destPort)
            output.write(connectRequest)
            output.flush()

            // Read CONNECT response
            val connectResponse = ByteArray(10)
            input.read(connectResponse)
            if (connectResponse[1] != 0x00.toByte()) {
                throw Exception("SOCKS5 CONNECT failed: ${connectResponse[1]}")
            }

            onConnected()

            // Start read loop
            Thread {
                try {
                    val buffer = ByteArray(32768)
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        onDataReceived(buffer.copyOf(n))
                    }
                } catch (e: Exception) {
                    onError(e)
                }
            }.start()

        } catch (e: Exception) {
            onError(e)
        }
    }

    private fun buildConnectRequest(destHost: String, destPort: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x05) // SOCKS version
        out.write(0x01) // CONNECT command
        out.write(0x00) // reserved

        // Address type + address
        val addr = try {
            InetAddress.getByName(destHost)
        } catch (_: Exception) {
            null
        }

        if (addr != null && addr.address.size == 4) {
            // IPv4
            out.write(0x01)
            out.write(addr.address)
        } else if (addr != null && addr.address.size == 16) {
            // IPv6
            out.write(0x04)
            out.write(addr.address)
        } else {
            // Domain name
            out.write(0x03)
            out.write(destHost.length)
            out.write(destHost.toByteArray())
        }

        // Port (big-endian)
        out.write((destPort shr 8) and 0xFF)
        out.write(destPort and 0xFF)

        return out.toByteArray()
    }

    fun sendData(data: ByteArray) {
        socket?.getOutputStream()?.write(data)
        socket?.getOutputStream()?.flush()
    }

    fun close() {
        socket?.close()
        socket = null
    }
}
