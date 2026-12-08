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
        return try {
            val request = Request.Builder()
                .url("https://api.ip.sb/geoip/$ip")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return Pair("Unknown", "Unknown")

                val json = JSONObject(response.body?.string() ?: "{}")
                val city = json.optString("city", "Unknown")
                val isp = json.optString("isp", "Unknown")
                Pair(city, isp)
            }
        } catch (e: Exception) {
            Pair("Unknown", "Unknown")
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
