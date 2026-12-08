package com.example.cfclean.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object GeoIpService {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cachedOwnInfo: Pair<String, String>? = null

    fun getIpInfo(ip: String): Pair<String, String> {
        fetchIpSb(ip)?.let { return it }
        fetchIpInfoIo(ip)?.let { return it }
        return Pair("Unknown", "Unknown")
    }

    private fun fetchIpSb(ip: String): Pair<String, String>? {
        return try {
            val request = Request.Builder()
                .url("https://api.ip.sb/geoip/$ip")
                .header("User-Agent", "CleanCF/1.2")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val json = JSONObject(response.body?.string() ?: "{}")
                val city = sequenceOf("city", "region", "country")
                    .map { json.optString(it, "").trim() }
                    .firstOrNull { it.isNotEmpty() } ?: "Unknown"
                val isp = sequenceOf("isp", "organization", "asn_organization")
                    .map { json.optString(it, "").trim() }
                    .firstOrNull { it.isNotEmpty() } ?: "Unknown"
                Pair(city, isp)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchIpInfoIo(ip: String): Pair<String, String>? {
        return try {
            val request = Request.Builder()
                .url("https://ipinfo.io/$ip/json")
                .header("User-Agent", "CleanCF/1.2")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val json = JSONObject(response.body?.string() ?: "{}")
                val city = sequenceOf("city", "region", "country")
                    .map { json.optString(it, "").trim() }
                    .firstOrNull { it.isNotEmpty() } ?: "Unknown"
                val isp = json.optString("org", "").trim().ifEmpty { "Unknown" }
                Pair(city, isp)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Resolves the device's own city / ISP (no IP argument -> caller's public IP).
     * Used to pre-fill the "Region / City" and "Organization / ISP" filters.
     * Returns empty strings when it cannot be resolved.
     */
    suspend fun getOwnInfo(): Pair<String, String> = withContext(Dispatchers.IO) {
        cachedOwnInfo?.let { return@withContext it }

        try {
            val request = Request.Builder()
                .url("https://api.ip.sb/geoip")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext Pair("", "")

                val json = JSONObject(response.body?.string() ?: "{}")
                val city = json.optString("city", "").trim()
                val isp = json.optString("isp", "").trim()
                val info = Pair(city, isp)
                cachedOwnInfo = info
                info
            }
        } catch (e: Exception) {
            Pair("", "")
        }
    }
}
