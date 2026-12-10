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
    val speedMbps: Double? = null,
    // VLESS transport options. Keeping them explicit means a config that works in
    // v2rayNG/NekoBox (Reality, TCP, gRPC, host header, ALPN...) is preserved and
    // can be diagnosed instead of being silently flattened to WS+TLS.
    val transport: String = "tcp",
    val security: String = "none",
    val hostHeader: String = "",
    val flow: String = "",
    val alpn: String = "",
    val allowInsecure: Boolean = false
) {
    /** Human readable transport, e.g. "ws + tls". */
    val transportLabel: String
        get() = buildString {
            append(transport.ifBlank { "tcp" })
            if (security.isNotBlank() && security != "none") {
                append(" + ")
                append(security)
            }
        }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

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
                append("?encryption=none")
                append("&security=").append(security.ifBlank { "none" })
                append("&type=").append(transport.ifBlank { "tcp" })
                if (sni.isNotBlank()) append("&sni=").append(encode(sni))
                if (hostHeader.isNotBlank()) append("&host=").append(encode(hostHeader))
                if (path.isNotBlank() && path != "/") append("&path=").append(encode(path))
                if (flow.isNotBlank()) append("&flow=").append(encode(flow))
                if (alpn.isNotBlank()) append("&alpn=").append(encode(alpn))
                if (allowInsecure) append("&allowInsecure=1")
                append("#")
                append(encode(name))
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
            val parsed = when {
                trimmed.startsWith("vless://", ignoreCase = true) -> parseVless(trimmed, groupId)
                trimmed.startsWith("ss://", ignoreCase = true) -> parseShadowsocks(trimmed, groupId)
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> parseHttpOrSocks(trimmed, ProxyProtocol.HTTP, groupId)
                trimmed.startsWith("socks://", ignoreCase = true) ||
                trimmed.startsWith("socks5://", ignoreCase = true) -> parseHttpOrSocks(trimmed, ProxyProtocol.SOCKS, groupId)
                else -> null
            }
            parsed ?: run {
                // Some share links contain raw spaces in the fragment (config name).
                if (trimmed.contains(" ")) {
                    val sanitized = trimmed.replace(" ", "%20")
                    when {
                        sanitized.startsWith("vless://", ignoreCase = true) -> parseVless(sanitized, groupId)
                        else -> null
                    }
                } else null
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
        if (uuid.isBlank()) return null
        val fragment = uri.fragment?.let { decodeUrl(it) }?.ifBlank { null } ?: "$host:$port"
        val queryMap = parseQuery(uri.rawQuery)
        val transport = (queryMap["type"] ?: queryMap["network"] ?: "tcp").lowercase()
        val security = (queryMap["security"] ?: "none").lowercase()
        val sni = queryMap["sni"] ?: queryMap["peer"] ?: queryMap["host"] ?: host
        val hostHeader = queryMap["host"] ?: queryMap["authority"] ?: ""
        val rawPath = queryMap["path"] ?: queryMap["wspath"] ?: "/"
        // Some share links store the path as "/?ed=2048"; keep only the URL path part.
        val path = rawPath.substringBefore("?ed=").ifBlank { "/" }
        val insecure = (queryMap["allowInsecure"] ?: queryMap["insecure"] ?: "0")
            .let { it == "1" || it.equals("true", ignoreCase = true) }
        return ProxyNode(
            protocol = ProxyProtocol.VLESS,
            name = fragment,
            server = host,
            port = port,
            rawUri = uriStr,
            uuidOrPassword = uuid,
            sni = sni,
            path = path,
            groupId = groupId,
            transport = transport,
            security = security,
            hostHeader = hostHeader,
            flow = queryMap["flow"] ?: "",
            alpn = queryMap["alpn"] ?: "",
            allowInsecure = insecure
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
     * URL test: opens a real proxied connection through the node to verify the
     * protocol handshake and measure end-to-end latency. Returns -1 on failure.
     */
    suspend fun urlTestNode(node: ProxyNode, timeoutMs: Int = 8000): Long = withContext(Dispatchers.IO) {
        com.example.cfclean.vpn.client.ProxyConnections.testConnect(
            node = node,
            targetHost = "1.1.1.1",
            targetPort = 80,
            timeoutMs = timeoutMs
        )
    }

    /** Fetches the proxy egress location by making the request through this proxy config. */
    suspend fun fetchExitCityViaProxy(node: ProxyNode, timeoutMs: Int = 10000): String = withContext(Dispatchers.IO) {
        if (node.protocol == ProxyProtocol.HTTP || node.protocol == ProxyProtocol.SOCKS) {
            return@withContext fetchExitCityWithOkHttp(node)
        }
        val conn = try {
            com.example.cfclean.vpn.client.ProxyConnections.create(node)
        } catch (_: Exception) {
            return@withContext "Unknown"
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        val response = java.io.ByteArrayOutputStream()
        var result = "Unknown"
        conn.start("ip-api.com", 80, object : com.example.cfclean.vpn.client.ProxyConnection.Listener {
            override fun onOpen() {
                conn.write(
                    ("GET /json?fields=status,city,regionName,country HTTP/1.1\r\n" +
                        "Host: ip-api.com\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.ISO_8859_1)
                )
            }

            override fun onData(data: ByteArray) {
                response.write(data)
                val raw = response.toString(Charsets.ISO_8859_1.name())
                val split = raw.indexOf("\r\n\r\n")
                if (split >= 0) {
                    val json = raw.substring(split + 4)
                    runCatching {
                        val obj = org.json.JSONObject(json.trim())
                        if (obj.optString("status") == "success") {
                            val city = obj.optString("city", "").trim()
                            val region = obj.optString("regionName", "").trim()
                            val country = obj.optString("country", "").trim()
                            result = listOf(city, region, country).filter { it.isNotBlank() }.distinct().joinToString(", ")
                                .ifBlank { "Unknown" }
                            latch.countDown()
                        }
                    }
                }
            }

            override fun onClosed(error: Throwable?) { latch.countDown() }
        })
        try {
            latch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            conn.close()
        }
        result
    }

    private fun fetchExitCityWithOkHttp(node: ProxyNode): String {
        return try {
            val type = if (node.protocol == ProxyProtocol.HTTP) java.net.Proxy.Type.HTTP else java.net.Proxy.Type.SOCKS
            val builder = OkHttpClient.Builder()
                .proxy(java.net.Proxy(type, InetSocketAddress(node.server, node.port)))
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
            if (node.protocol == ProxyProtocol.HTTP && node.uuidOrPassword.contains(":")) {
                val user = node.uuidOrPassword.substringBefore(":")
                val pass = node.uuidOrPassword.substringAfter(":", "")
                builder.proxyAuthenticator { _, response ->
                    response.request.newBuilder().header("Proxy-Authorization", Credentials.basic(user, pass)).build()
                }
            }
            val request = Request.Builder().url("http://ip-api.com/json?fields=status,city,regionName,country").build()
            builder.build().newCall(request).execute().use { response ->
                if (!response.isSuccessful) return "Unknown"
                val obj = org.json.JSONObject(response.body?.string() ?: "{}")
                if (obj.optString("status") != "success") return "Unknown"
                listOf("city", "regionName", "country")
                    .map { obj.optString(it, "").trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString(", ")
                    .ifBlank { "Unknown" }
            }
        } catch (_: Exception) {
            "Unknown"
        }
    }

    /**
     * Speed test: downloads a test payload through the proxy node itself and reports Mbps.
     * Returns -1.0 on failure.
     */
    suspend fun speedTestNode(
        node: ProxyNode,
        bytes: Int = 1_000_000,
        timeoutMs: Int = 20000
    ): Double = withContext(Dispatchers.IO) {
        if (node.protocol == ProxyProtocol.HTTP || node.protocol == ProxyProtocol.SOCKS) {
            return@withContext speedTestHttpOrSocks(node, bytes, timeoutMs)
        }
        // VLESS / Shadowsocks: download over HTTP through a real ProxyConnection.
        val size = bytes.coerceIn(100_000, 3_000_000)
        val conn = try {
            com.example.cfclean.vpn.client.ProxyConnections.create(node)
        } catch (_: Exception) {
            return@withContext -1.0
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        var total = 0L
        var headerStripped = false
        val headerBuf = java.io.ByteArrayOutputStream()
        var startedAt = 0L
        var resultMbps = -1.0

        conn.start("speed.cloudflare.com", 80, object : com.example.cfclean.vpn.client.ProxyConnection.Listener {
            override fun onOpen() {
                startedAt = System.currentTimeMillis()
                val req = "GET /__down?bytes=$size HTTP/1.1\r\n" +
                    "Host: speed.cloudflare.com\r\n" +
                    "Connection: close\r\n\r\n"
                conn.write(req.toByteArray(Charsets.ISO_8859_1))
            }

            override fun onData(data: ByteArray) {
                if (!headerStripped) {
                    headerBuf.write(data)
                    val all = headerBuf.toByteArray()
                    val marker = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
                    val idx = indexOfBytes(all, marker)
                    if (idx >= 0) {
                        headerStripped = true
                        total += (all.size - (idx + 4)).coerceAtLeast(0)
                    }
                } else {
                    total += data.size
                }
                if (total >= size) {
                    val elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    resultMbps = ((total * 8.0) / 1_000_000.0) / (elapsedMs / 1000.0)
                    latch.countDown()
                }
            }

            override fun onClosed(error: Throwable?) {
                if (total > 0 && startedAt > 0 && resultMbps <= 0) {
                    val elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    resultMbps = ((total * 8.0) / 1_000_000.0) / (elapsedMs / 1000.0)
                }
                latch.countDown()
            }
        })

        try {
            latch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            conn.close()
        }
        if (resultMbps.isFinite() && resultMbps > 0) resultMbps else -1.0
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun speedTestHttpOrSocks(
        node: ProxyNode,
        bytes: Int,
        timeoutMs: Int
    ): Double {
        return try {
            val builder = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)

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

            val testClient = builder.build()
            val url = "https://speed.cloudflare.com/__down?bytes=${bytes.coerceIn(100_000, 5_000_000)}"
            val request = Request.Builder().url(url).get().build()

            val start = System.currentTimeMillis()
            testClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return -1.0
                val body = response.body ?: return -1.0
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
