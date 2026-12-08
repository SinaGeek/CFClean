package com.example.cfclean.data

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class ProxyProtocol(val label: String) {
    VLESS("VLESS"),
    SHADOWSOCKS("SS"),
    HTTP("HTTP"),
    SOCKS("SOCKS")
}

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
    val pingMs: Long? = null
)

object ProxySubscriptionManager {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /**
     * Fetches a subscription URL (supports Base64-encoded or plain-text URI lists)
     * and parses all supported nodes: vless://, ss://, http://, https://, socks://, socks5://.
     */
    suspend fun fetchSubscription(url: String): Result<List<ProxyNode>> = withContext(Dispatchers.IO) {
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
                val nodes = parseUriList(decoded)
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
        // If it already contains "://", it's likely plain text
        if (text.contains("://")) return text
        return try {
            val normalized = text.replace("-", "+").replace("_", "/")
            String(Base64.decode(normalized, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            text
        }
    }

    fun parseUriList(text: String): List<ProxyNode> {
        return text.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { parseSingleUri(it) }
    }

    fun parseSingleUri(uriStr: String): ProxyNode? {
        return try {
            val trimmed = uriStr.trim()
            when {
                trimmed.startsWith("vless://", ignoreCase = true) -> parseVless(trimmed)
                trimmed.startsWith("ss://", ignoreCase = true) -> parseShadowsocks(trimmed)
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> parseHttpOrSocks(trimmed, ProxyProtocol.HTTP)
                trimmed.startsWith("socks://", ignoreCase = true) ||
                trimmed.startsWith("socks5://", ignoreCase = true) -> parseHttpOrSocks(trimmed, ProxyProtocol.SOCKS)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseVless(uriStr: String): ProxyNode? {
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
            path = path
        )
    }

    private fun parseShadowsocks(uriStr: String): ProxyNode? {
        val withoutScheme = uriStr.removePrefix("ss://").removePrefix("SS://")
        val hashIdx = withoutScheme.indexOf('#')
        val mainPart = if (hashIdx >= 0) withoutScheme.substring(0, hashIdx) else withoutScheme
        val name = if (hashIdx >= 0) decodeUrl(withoutScheme.substring(hashIdx + 1)) else "Shadowsocks"

        val atIdx = mainPart.indexOf('@')
        if (atIdx >= 0) {
            val userInfo = mainPart.substring(0, atIdx)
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
                uuidOrPassword = userInfo
            )
        } else {
            // SIP002 full base64
            val decoded = String(Base64.decode(mainPart.substringBefore('?'), Base64.DEFAULT), Charsets.UTF_8)
            val dAt = decoded.indexOf('@')
            if (dAt < 0) return null
            val userInfo = decoded.substring(0, dAt)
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
                uuidOrPassword = userInfo
            )
        }
    }

    private fun parseHttpOrSocks(uriStr: String, protocol: ProxyProtocol): ProxyNode? {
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
            uuidOrPassword = uri.userInfo ?: ""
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
}
