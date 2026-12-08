package com.example.cfclean.vpn.client

import com.example.cfclean.data.ProxyNode
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Shadowsocks AEAD (SIP004 / SIP007) client for aes-128-gcm, aes-256-gcm, and
 * chacha20-poly1305 using Android's built-in javax.crypto ciphers.
 */
class ShadowsocksConnection(private val node: ProxyNode) : ProxyConnection {

    private val method: String
    private val password: String

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var output: OutputStream? = null

    @Volatile
    private var closed = false

    @Volatile
    private var opened = false

    private var listener: ProxyConnection.Listener? = null
    private val pending = ArrayDeque<ByteArray>()
    private var pendingBytes = 0

    private val keyLength: Int
    private val cipherName: String
    private val masterKey: ByteArray

    @Volatile
    private var sendSubkey: ByteArray? = null
    private var sendNonce = ByteArray(NONCE_SIZE)

    init {
        val parts = node.uuidOrPassword.split(":", limit = 2)
        method = parts.getOrNull(0)?.lowercase()?.trim() ?: "aes-128-gcm"
        password = parts.getOrNull(1) ?: ""
        cipherName = when (method) {
            "aes-128-gcm", "aes-256-gcm" -> "AES/GCM/NoPadding"
            "chacha20-poly1305", "chacha20-ietf-poly1305" -> "ChaCha20-Poly1305"
            else -> throw UnsupportedConfigException(
                "Shadowsocks method \"$method\" is not supported. Supported: " +
                    "aes-128-gcm, aes-256-gcm, chacha20-poly1305."
            )
        }
        keyLength = when (method) {
            "aes-128-gcm" -> 16
            else -> 32
        }
        masterKey = evpBytesToKey(password.toByteArray(Charsets.UTF_8), keyLength)
    }

    override fun start(destHost: String, destPort: Int, listener: ProxyConnection.Listener) {
        this.listener = listener
        try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(node.server, node.port), 12000)
            socket = s
            val out = s.getOutputStream()
            output = out

            val salt = ByteArray(keyLength).also { SecureRandom().nextBytes(it) }
            val subkey = hkdfSha1(masterKey, salt, SUBKEY_INFO, keyLength)
            sendSubkey = subkey

            // Send client salt + target address chunk.
            out.write(salt)
            val addrHeader = buildTargetAddress(destHost, destPort)
            writeChunks(out, subkey, addrHeader)

            opened = true
            flushPending(out, subkey)
            listener.onOpen()
            startReader(s)
        } catch (e: Exception) {
            listener.onClosed(e)
            close()
        }
    }

    private fun buildTargetAddress(destHost: String, destPort: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val isIpv4 = destHost.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))
        val literal = if (isIpv4 || destHost.contains(":")) {
            runCatching { InetAddress.getByName(destHost) }.getOrNull()
        } else null
        when {
            isIpv4 && literal != null && literal.address.size == 4 -> {
                out.write(0x01)
                out.write(literal.address)
            }
            destHost.contains(":") && literal != null && literal.address.size == 16 -> {
                out.write(0x04)
                out.write(literal.address)
            }
            else -> {
                val bytes = destHost.toByteArray(Charsets.UTF_8)
                out.write(0x03)
                out.write(bytes.size and 0xFF)
                out.write(bytes)
            }
        }
        out.write((destPort ushr 8) and 0xFF)
        out.write(destPort and 0xFF)
        return out.toByteArray()
    }

    private fun startReader(s: Socket) {
        Thread({
            try {
                val input = s.getInputStream()
                val serverSalt = readFully(input, keyLength) ?: run {
                    if (!closed) listener?.onClosed(null)
                    return@Thread
                }
                val subkey = hkdfSha1(masterKey, serverSalt, SUBKEY_INFO, keyLength)
                var nonce = ByteArray(NONCE_SIZE)
                while (!closed) {
                    val encLength = readFully(input, 2 + TAG_SIZE) ?: break
                    val plainLength = decrypt(subkey, nonce, encLength)
                    nonce = increment(nonce)
                    if (plainLength.size != 2) break
                    val length = ((plainLength[0].toInt() and 0xFF) shl 8) or (plainLength[1].toInt() and 0xFF)
                    if (length <= 0 || length > 0x3FFF) break
                    val encPayload = readFully(input, length + TAG_SIZE) ?: break
                    val payload = decrypt(subkey, nonce, encPayload)
                    nonce = increment(nonce)
                    if (payload.isNotEmpty()) listener?.onData(payload)
                }
                if (!closed) listener?.onClosed(null)
            } catch (e: Exception) {
                if (!closed) listener?.onClosed(e)
            } finally {
                close()
            }
        }, "ss-reader").apply { isDaemon = true }.start()
    }

    override fun write(data: ByteArray) {
        if (data.isEmpty() || closed) return
        val out = output
        val subkey = sendSubkey
        if (out == null || subkey == null || !opened) {
            synchronized(pending) {
                if (pendingBytes < 1_000_000) {
                    pending.add(data)
                    pendingBytes += data.size
                }
            }
            return
        }
        try {
            synchronized(this) {
                writeChunks(out, subkey, data)
            }
        } catch (e: Exception) {
            listener?.onClosed(e)
            close()
        }
    }

    private fun writeChunks(out: OutputStream, subkey: ByteArray, data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            val size = minOf(0x3FFF, data.size - offset)
            val header = byteArrayOf(((size ushr 8) and 0xFF).toByte(), (size and 0xFF).toByte())
            out.write(encrypt(subkey, sendNonce, header))
            sendNonce = increment(sendNonce)
            out.write(encrypt(subkey, sendNonce, data.copyOfRange(offset, offset + size)))
            sendNonce = increment(sendNonce)
            offset += size
        }
        out.flush()
    }

    private fun flushPending(out: OutputStream, subkey: ByteArray) {
        synchronized(pending) {
            if (pending.isEmpty()) return
            for (chunk in pending) writeChunks(out, subkey, chunk)
            pending.clear()
            pendingBytes = 0
        }
    }

    private fun encrypt(key: ByteArray, nonce: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(cipherName)
        initCipher(cipher, Cipher.ENCRYPT_MODE, key, nonce)
        return cipher.doFinal(data)
    }

    private fun decrypt(key: ByteArray, nonce: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(cipherName)
        initCipher(cipher, Cipher.DECRYPT_MODE, key, nonce)
        return cipher.doFinal(data)
    }

    private fun initCipher(cipher: Cipher, mode: Int, key: ByteArray, nonce: ByteArray) {
        val spec = SecretKeySpec(key, if (cipherName.startsWith("AES")) "AES" else "ChaCha20")
        if (cipherName.startsWith("AES")) {
            cipher.init(mode, spec, GCMParameterSpec(128, nonce))
        } else {
            cipher.init(mode, spec, IvParameterSpec(nonce))
        }
    }

    private fun readFully(input: InputStream, size: Int): ByteArray? {
        val buffer = ByteArray(size)
        var read = 0
        while (read < size) {
            val n = input.read(buffer, read, size - read)
            if (n < 0) return null
            read += n
        }
        return buffer
    }

    override fun close() {
        closed = true
        runCatching { socket?.close() }
        socket = null
        output = null
    }

    private fun increment(nonce: ByteArray): ByteArray {
        val next = nonce.copyOf()
        for (i in next.indices) {
            next[i] = (next[i].toInt() + 1).toByte()
            if (next[i].toInt() != 0) break
        }
        return next
    }

    private fun evpBytesToKey(password: ByteArray, length: Int): ByteArray {
        val md5 = MessageDigest.getInstance("MD5")
        var result = ByteArray(0)
        var previous = ByteArray(0)
        while (result.size < length) {
            md5.reset()
            md5.update(previous)
            md5.update(password)
            previous = md5.digest()
            result += previous
        }
        return result.copyOf(length)
    }

    private fun hkdfSha1(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(20) else salt, "HmacSHA1"))
        val prk = mac.doFinal(ikm)
        var out = ByteArray(0)
        var t = ByteArray(0)
        var counter = 1
        while (out.size < length) {
            mac.init(SecretKeySpec(prk, "HmacSHA1"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            out += t
            counter++
        }
        return out.copyOf(length)
    }

    companion object {
        private const val TAG_SIZE = 16
        private const val NONCE_SIZE = 12
        private val SUBKEY_INFO = "ss-subkey".toByteArray(Charsets.US_ASCII)
    }
}
