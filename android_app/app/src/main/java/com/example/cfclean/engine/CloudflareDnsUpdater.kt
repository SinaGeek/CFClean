package com.example.cfclean.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object CloudflareDnsUpdater {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    suspend fun uploadCleanIps(
        email: String,
        apiKey: String,
        zoneId: String,
        subdomain: String,
        ips: List<String>,
        deleteExisting: Boolean
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (email.isBlank() || apiKey.isBlank() || zoneId.isBlank() || subdomain.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("All Cloudflare fields are required."))
            }
            if (ips.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("No valid IPs to upload."))
            }

            if (deleteExisting) {
                val existingIds = fetchExistingRecordIds(email.trim(), apiKey.trim(), zoneId.trim(), subdomain.trim())
                for (id in existingIds) {
                    deleteRecord(email.trim(), apiKey.trim(), zoneId.trim(), id)
                }
            }

            var added = 0
            for (ip in ips) {
                val recordType = if (ip.contains(":")) "AAAA" else "A"
                addRecord(email.trim(), apiKey.trim(), zoneId.trim(), subdomain.trim(), ip, recordType)
                added++
            }
            Result.success("Uploaded $added DNS record(s) to $subdomain")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun fetchExistingRecordIds(
        email: String,
        apiKey: String,
        zoneId: String,
        subdomain: String
    ): List<String> {
        val ids = mutableListOf<String>()
        for (type in listOf("A", "AAAA")) {
            val req = Request.Builder()
                .url("https://api.cloudflare.com/client/v4/zones/$zoneId/dns_records?type=$type&name=$subdomain")
                .header("X-Auth-Email", email)
                .header("X-Auth-Key", apiKey)
                .header("Content-Type", "application/json")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Cloudflare API error (${resp.code})")
                }
                val json = JSONObject(resp.body?.string() ?: "{}")
                val result = json.optJSONArray("result") ?: return@use
                for (i in 0 until result.length()) {
                    ids.add(result.getJSONObject(i).getString("id"))
                }
            }
        }
        return ids
    }

    private fun deleteRecord(email: String, apiKey: String, zoneId: String, recordId: String) {
        val req = Request.Builder()
            .url("https://api.cloudflare.com/client/v4/zones/$zoneId/dns_records/$recordId")
            .header("X-Auth-Email", email)
            .header("X-Auth-Key", apiKey)
            .header("Content-Type", "application/json")
            .delete()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Failed to delete record $recordId (${resp.code})")
            }
        }
    }

    private fun addRecord(
        email: String,
        apiKey: String,
        zoneId: String,
        subdomain: String,
        ip: String,
        recordType: String
    ) {
        val bodyJson = JSONObject().apply {
            put("type", recordType)
            put("name", subdomain)
            put("content", ip)
            put("ttl", 3600)
            put("proxied", false)
        }
        val req = Request.Builder()
            .url("https://api.cloudflare.com/client/v4/zones/$zoneId/dns_records")
            .header("X-Auth-Email", email)
            .header("X-Auth-Key", apiKey)
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Failed to add $ip (${resp.code})")
            }
        }
    }
}
