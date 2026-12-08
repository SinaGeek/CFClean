package com.example.cfclean.data

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class ProxyProtocol(val label: String) {
    VLESS("VLESS"),
    SHADOWSOCKS("SS"),
    HTTP("HTTP"),
    SOCKS("SOCKS")
}

/** A saved subscription group: a name plus the subscription URL it was fetched from. */
data class ProxyGroup(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String
)

data class ProxyNode(
    val id: String = UUID.randomUUID().toString(),
    val protocol: ProxyProtocol,
    val name: String,
    val server: String,
    val port: Int,
    val rawUri: String,
    val uuidOrPassword: String = "",
    val sni: String = "",
    val path: String = "/",
    val groupId: String = "",
    val pingMs: Long? = null,
    val urlMs: Long? = null,
    val speedMbps: Double? = null
) {
    /** Rebuilds a shareable URI from the editable fields. */
    fun toUri(): String {
        return when (protocol) {
            ProxyProtocol.VLESS -> buildString {
                append("vless://")
                append(uuidOrPassword)
                append("@")
                append(server)
                append(":")
                append(port)
                append("?encryption=none&security=tls&type=ws")
                if (sni.isNotBlank()) append("&sni=").append(sni)
                if (path.isNotBlank()) append("&path=").append(path)
                append("#")
                append(name)
            }
            ProxyProtocol.SHADOWSOCKS -> {
                val userInfo = Base64.encodeToString(
                    uuidOrPassword.toByteArray(Charsets.UTF_8),
                    Base64.NO_WRAP or Base64.URL_SAFE
                )
                "ss://$userInfo@$server:$port#$name"
            }
            ProxyProtocol.HTTP -> buildString {
                append(if (port == 443) "https://" else "http://")
                if (uuidOrPassword.isNotBlank()) {
                    append(uuidOrPassword)
                    append("@")
                }
                append(server)
                append(":")
                append(port)
                append("#")
                append(name)
            }
            ProxyProtocol.SOCKS -> buildString {
                append("socks5://")
                if (uuidOrPassword.isNotBlank()) {
                    append(uuidOrPassword)
                    append("@")
                }
                append(server)
                append(":")
                append(port)
                append("#")
                append(name)
            }
        }
    }
}

object ProxySubscriptionManager {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /**
     * Fetches a subscription URL (supports Base64-encoded or plain-text URI lists)
     * and parses all supported nodes: vless://, ss://, http://, https://, socks://, socks5://.
     */
    suspend fun fetchSubscription(url: String, groupId: String = ""): Result<List<ProxyNode>> =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(url.trim())
                    .header("User-Agent", "v2rayNG/1.8.5")
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(Exception("HTTP ${response.code}"))
                    }
                    val rawBody = response.body?.string()?.trim() ?: ""
                    if (rawBody.isEmpty()) {
                        return@withContext Result.failure(Exception("Empty subscription response"))
                    }

                    val decoded = tryDecodeBase64(rawBody)
                    val nodes = parseUriList(decoded, groupId)
                    if (nodes.isEmpty()) {
                        Result.failure(Exception("No supported configs (VLESS/SS/HTTP/SOCKS) found"))
                    } else {
                        Result.success(nodes)
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun tryDecodeBase64(text: String): String {
        if (text.contains("://")) return text
        return try {
            val normalized = text.replace("-", "+").replace("_", "/")
            String(Base64.decode(normalized, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            text
        }
    }

    fun parseUriList(text: String, groupId: String = ""): List<ProxyNode> {
        return text.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { parseSingleUri(it, groupId) }
    }

    fun parseSingleUri(uriStr: String, groupId: String = ""): ProxyNode? {
        return try {
            val trimmed = uriStr.trim()
            when {
                trimmed.startsWith("vless://", ignoreCase = true) -> parseVless(trimmed, groupId)
                trimmed.startsWith("ss://", ignoreCase = true) -> parseShadowsocks(trimmed, groupId)
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> parseHttpOrSocks(trimmed, ProxyProtocol.HTTP, groupId)
                trimmed.startsWith("socks://", ignoreCase = true) ||
                trimmed.startsWith("socks5://", ignoreCase = true) -> parseHttpOrSocks(trimmed, ProxyProtocol.SOCKS, groupId)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseVless(uriStr: String, groupId: String): ProxyNode? {
        val uri = URI(uriStr)
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 443
        val uuid = uri.userInfo ?: ""
        val fragment = uri.fragment?.let { decodeUrl(it) }?.ifBlank { null } ?: "$host:$port"
        val queryMap = parseQuery(uri.rawQuery)
        val sni = queryMap["sni"] ?: queryMap["host"] ?: host
        val path = queryMap["path"] ?: "/"
        return ProxyNode(
            protocol = ProxyProtocol.VLESS,
            name = fragment,
            server = host,
            port = port,
            rawUri = uriStr,
            uuidOrPassword = uuid,
            sni = sni,
            path = path,
            groupId = groupId
        )
    }

    private fun parseShadowsocks(uriStr: String, groupId: String): ProxyNode? {
        val withoutScheme = uriStr.removePrefix("ss://").removePrefix("SS://")
        val hashIdx = withoutScheme.indexOf('#')
        val mainPart = if (hashIdx >= 0) withoutScheme.substring(0, hashIdx) else withoutScheme
        val name = if (hashIdx >= 0) decodeUrl(withoutScheme.substring(hashIdx + 1)) else "Shadowsocks"

        val atIdx = mainPart.indexOf('@')
        if (atIdx >= 0) {
            val rawUserInfo = mainPart.substring(0, atIdx)
            val hostPort = mainPart.substring(atIdx + 1).substringBefore('?')
            val colonIdx = hostPort.lastIndexOf(':')
            if (colonIdx <= 0) return null
            val host = hostPort.substring(0, colonIdx).trim('[', ']')
            val port = hostPort.substring(colonIdx + 1).toIntOrNull() ?: 443
            return ProxyNode(
                protocol = ProxyProtocol.SHADOWSOCKS,
                name = name.ifBlank { "$host:$port" },
                server = host,
                port = port,
                rawUri = uriStr,
                uuidOrPassword = normalizeSsUserInfo(rawUserInfo),
                groupId = groupId
            )
        } else {
            // SIP002 full base64 (no @ separator)
            val decoded = String(Base64.decode(mainPart.substringBefore('?'), Base64.DEFAULT), Charsets.UTF_8)
            val dAt = decoded.indexOf('@')
            if (dAt < 0) return null
            val rawUserInfo = decoded.substring(0, dAt)
            val hostPort = decoded.substring(dAt + 1)
            val colonIdx = hostPort.lastIndexOf(':')
            if (colonIdx <= 0) return null
            val host = hostPort.substring(0, colonIdx).trim('[', ']')
            val port = hostPort.substring(colonIdx + 1).toIntOrNull() ?: 443
            return ProxyNode(
                protocol = ProxyProtocol.SHADOWSOCKS,
                name = name.ifBlank { "$host:$port" },
                server = host,
                port = port,
                rawUri = uriStr,
                uuidOrPassword = normalizeSsUserInfo(rawUserInfo),
                groupId = groupId
            )
        }
    }

    /** Converts SIP002 base64 userinfo into the raw "method:password" form used internally. */
    private fun normalizeSsUserInfo(userInfo: String): String {
        if (userInfo.contains(":")) return userInfo
        return try {
            val decoded = String(Base64.decode(userInfo, Base64.DEFAULT), Charsets.UTF_8)
            if (decoded.contains(":")) decoded else userInfo
        } catch (_: Exception) {
            userInfo
        }
    }

    private fun parseHttpOrSocks(uriStr: String, protocol: ProxyProtocol, groupId: String): ProxyNode? {
        val uri = URI(uriStr)
        val host = uri.host ?: return null
        val defaultPort = if (protocol == ProxyProtocol.HTTP) {
            if (uriStr.startsWith("https://", ignoreCase = true)) 443 else 8080
        } else 1080
        val port = if (uri.port > 0) uri.port else defaultPort
        val fragment = uri.fragment?.let { decodeUrl(it) }?.ifBlank { null } ?: "$host:$port"
        return ProxyNode(
            protocol = protocol,
            name = fragment,
            server = host,
            port = port,
            rawUri = uriStr,
            uuidOrPassword = uri.userInfo ?: "",
            sni = host,
            groupId = groupId
        )
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                decodeUrl(pair.substring(0, idx)) to decodeUrl(pair.substring(idx + 1))
            } else null
        }.toMap()
    }

    private fun decodeUrl(value: String): String {
        return try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Exception) {
            value
        }
    }

    /**
     * Measures real TCP connect latency (ms) to the proxy node's server:port.
     * Returns -1 if unreachable or timed out.
     */
    suspend fun pingNode(node: ProxyNode, timeoutMs: Int = 3000): Long = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(node.server, node.port), timeoutMs)
            }
            (System.currentTimeMillis() - start).coerceAtLeast(1L)
        } catch (_: Exception) {
            -1L
        }
    }

    /**
     * URL test: TLS handshake latency to the node (SNI aware), which reflects a real
     * request path better than a raw TCP ping. Returns -1 on failure.
     */
    suspend fun urlTestNode(node: ProxyNode, timeoutMs: Int = 6000): Long = withContext(Dispatchers.IO) {
        val host = node.sni.ifBlank { node.server }
        val start = System.currentTimeMillis()
        try {
            val rawSocket = Socket()
            rawSocket.connect(InetSocketAddress(node.server, node.port), timeoutMs)
            val sslSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(rawSocket, host, node.port, true) as SSLSocket
            sslSocket.soTimeout = timeoutMs
            try {
                val params = sslSocket.sslParameters
                params.serverNames = listOf(SNIHostName(host))
                sslSocket.sslParameters = params
            } catch (_: Exception) {
                // Some servers/IPs do not accept SNI; handshake still proceeds.
            }
            sslSocket.startHandshake()
            val elapsed = System.currentTimeMillis() - start
            sslSocket.close()
            elapsed.coerceAtLeast(1L)
        } catch (_: Exception) {
            -1L
        }
    }

    /**
     * Speed test: downloads a small payload and reports Mbps.
     * - HTTP/SOCKS nodes: goes through the proxy (real throughput).
     * - VLESS/SS nodes: fetches over HTTPS from the node host (connectivity throughput),
     *   because the full tunnelling core is only active inside the VPN service.
     * Returns -1.0 on failure.
     */
    suspend fun speedTestNode(
        node: ProxyNode,
        bytes: Int = 1_500_000,
        timeoutMs: Int = 20000
    ): Double = withContext(Dispatchers.IO) {
        try {
            val builder = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)

            if (node.protocol == ProxyProtocol.HTTP || node.protocol == ProxyProtocol.SOCKS) {
                val type = if (node.protocol == ProxyProtocol.HTTP) {
                    java.net.Proxy.Type.HTTP
                } else {
                    java.net.Proxy.Type.SOCKS
                }
                builder.proxy(java.net.Proxy(type, InetSocketAddress(node.server, node.port)))
                if (node.protocol == ProxyProtocol.HTTP && node.uuidOrPassword.contains(":")) {
                    val user = node.uuidOrPassword.substringBefore(":")
                    val pass = node.uuidOrPassword.substringAfter(":", "")
                    builder.proxyAuthenticator { _, response ->
                        response.request.newBuilder()
                            .header("Proxy-Authorization", Credentials.basic(user, pass))
                            .build()
                    }
                }
            }

            val testClient = builder.build()
            // HTTP/SOCKS: download through the proxy itself (real throughput).
            // VLESS/SS: fetch from the node host so the measurement relates to the node path.
            val url = if (node.protocol == ProxyProtocol.HTTP || node.protocol == ProxyProtocol.SOCKS) {
                "https://speed.cloudflare.com/__down?bytes=${bytes.coerceIn(100_000, 5_000_000)}"
            } else {
                "https://${node.sni.ifBlank { node.server }}/"
            }
            val request = Request.Builder().url(url).get().build()

            val start = System.currentTimeMillis()
            testClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext -1.0
                val body = response.body ?: return@withContext -1.0
                var total = 0L
                body.byteStream().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (System.currentTimeMillis() - start > timeoutMs) break
                    }
                }
                val elapsedMs = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                val bits = total * 8.0
                val mbps = (bits / 1_000_000.0) / (elapsedMs / 1000.0)
                if (mbps.isFinite() && mbps > 0) mbps else -1.0
            }
        } catch (_: Exception) {
            -1.0
        }
    }
}
