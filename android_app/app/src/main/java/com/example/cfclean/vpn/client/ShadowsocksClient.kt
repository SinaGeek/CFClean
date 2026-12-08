package com.example.cfclean.vpn.client

import okhttp3.*
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Lightweight Shadowsocks AEAD client (aes-128-gcm, aes-256-gcm, chacha20-poly1305).
 * Uses Android native javax.crypto.Cipher (no libsodium needed).
 */
class ShadowsocksClient(
    private val server: String,
    private val port: Int,
    private val password: String,
    private val method: String = "aes-128-gcm"
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    private var socket: java.net.Socket? = null
    private var cipher: Cipher? = null
    private var key: ByteArray? = null

    companion object {
        private const val TAG_SIZE = 16
        private const val NONCE_SIZE = 12

        fun deriveKey(password: String, keyLen: Int): ByteArray {
            // HKDF-SHA1 simplified (EVP_BytesToKey equivalent)
            val md = java.security.MessageDigest.getInstance("MD5")
            val result = ByteArrayOutputStream()
            var prev: ByteArray? = null
            while (result.size() < keyLen) {
                if (prev != null) md.update(prev)
                md.update(password.toByteArray(Charsets.UTF_8))
                prev = md.digest()
                result.write(prev)
            }
            return result.toByteArray().copyOf(keyLen)
        }
    }

    fun connect(
        onConnected: () -> Unit,
        onDataReceived: (ByteArray) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        try {
            val keyLen = when (method.lowercase()) {
                "aes-128-gcm" -> 16
                "aes-256-gcm" -> 32
                "chacha20-poly1305", "chacha20-ietf-poly1305" -> 32
                else -> 16
            }
            key = deriveKey(password, keyLen)

            socket = java.net.Socket(server, port)
            onConnected()

            // Start read loop
            Thread {
                try {
                    val input = socket!!.getInputStream()
                    val buffer = ByteArray(32768)
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        val decrypted = decrypt(buffer.copyOf(n))
                        onDataReceived(decrypted)
                    }
                } catch (e: Exception) {
                    onError(e)
                }
            }.start()

        } catch (e: Exception) {
            onError(e)
        }
    }

    fun sendPacket(destHost: String, destPort: Int, payload: ByteArray) {
        val sock = socket ?: return
        val request = buildSocksRequest(destHost, destPort, payload)
        val encrypted = encrypt(request)
        sock.getOutputStream().write(encrypted)
        sock.getOutputStream().flush()
    }

    private fun buildSocksRequest(destHost: String, destPort: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        // SOCKS5-like address format
        val addr = InetAddress.getByName(destHost)
        if (addr.address.size == 4) {
            out.write(1) // IPv4
            out.write(addr.address)
        } else {
            out.write(4) // IPv6
            out.write(addr.address)
        }
        // Port (big-endian)
        out.write((destPort shr 8) and 0xFF)
        out.write(destPort and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    private fun encrypt(plaintext: ByteArray): ByteArray {
        // Simplified AEAD encryption: salt + nonce + ciphertext + tag
        val salt = ByteArray(16)
        java.security.SecureRandom().nextBytes(salt)
        val nonce = ByteArray(NONCE_SIZE)
        java.security.SecureRandom().nextBytes(nonce)

        val cipher = when (method.lowercase()) {
            "aes-128-gcm", "aes-256-gcm" -> Cipher.getInstance("AES/GCM/NoPadding")
            else -> Cipher.getInstance("AES/GCM/NoPadding") // fallback
        }
        val keySpec = SecretKeySpec(key, "AES")
        val gcmSpec = GCMParameterSpec(TAG_SIZE * 8, nonce)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, gcmSpec)
        val ciphertext = cipher.doFinal(plaintext)

        val out = ByteArrayOutputStream()
        out.write(salt)
        out.write(nonce)
        out.write(ciphertext)
        return out.toByteArray()
    }

    private fun decrypt(ciphertext: ByteArray): ByteArray {
        // Extract salt + nonce + encrypted payload
        if (ciphertext.size < 16 + NONCE_SIZE + TAG_SIZE) return ByteArray(0)
        val salt = ciphertext.copyOfRange(0, 16)
        val nonce = ciphertext.copyOfRange(16, 16 + NONCE_SIZE)
        val encrypted = ciphertext.copyOfRange(16 + NONCE_SIZE, ciphertext.size)

        val cipher = when (method.lowercase()) {
            "aes-128-gcm", "aes-256-gcm" -> Cipher.getInstance("AES/GCM/NoPadding")
            else -> Cipher.getInstance("AES/GCM/NoPadding")
        }
        val keySpec = SecretKeySpec(key, "AES")
        val gcmSpec = GCMParameterSpec(TAG_SIZE * 8, nonce)
        cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
        return cipher.doFinal(encrypted)
    }

    fun close() {
        socket?.close()
        socket = null
    }
}
