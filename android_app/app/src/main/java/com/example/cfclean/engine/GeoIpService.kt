package com.example.cfclean.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object GeoIpService {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()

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
}
