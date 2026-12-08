package com.example.cfclean.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

object BpbProxyManager {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private const val CLOUDFLARE_API_BASE = "https://api.cloudflare.com/client/v4"

    data class ProxyConfig(
        val workerDomain: String,
        val cleanIp: String,
        val port: Int = 443,
        val uuid: String,
        val sni: String
    ) {
        fun toVlessUri(): String {
            return "vless://$uuid@$cleanIp:$port?encryption=none&security=tls&sni=$workerDomain&type=ws&path=%2F#CleanCF-$cleanIp"
        }

        fun toShadowsocksUri(): String {
            // Base64 or standard ss format compatible with v2rayNG / NekoBox
            return "ss://aes-128-gcm:$uuid@$cleanIp:$port#CleanCF-SS-$cleanIp"
        }
    }

    /**
     * Deploys or updates the BPB proxy worker script on the user's Cloudflare account.
     */
    suspend fun deployWorker(
        accountId: String,
        apiToken: String,
        workerName: String,
        scriptContent: String
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val url = "$CLOUDFLARE_API_BASE/accounts/$accountId/workers/scripts/$workerName"
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiToken")
                .header("Content-Type", "application/javascript")
                .put(scriptContent.toRequestBody("application/javascript; charset=utf-8".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("Cloudflare API error (${response.code}): $bodyStr"))
                }
                val json = JSONObject(bodyStr)
                if (json.optBoolean("success", false)) {
                    Result.success("https://$workerName.workers.dev")
                } else {
                    val errors = json.optJSONArray("errors")
                    val msg = if (errors != null && errors.length() > 0) errors.getJSONObject(0).optString("message") else bodyStr
                    Result.failure(Exception("Deployment failed: $msg"))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Generates a ready-to-use proxy configuration linking the BPB worker domain and a clean scanned IP.
     */
    fun createConfig(workerDomain: String, cleanIp: String, uuid: String = UUID.randomUUID().toString()): ProxyConfig {
        val cleanDomain = workerDomain.removePrefix("https://").removePrefix("http://").removeSuffix("/")
        return ProxyConfig(
            workerDomain = cleanDomain,
            cleanIp = cleanIp,
            uuid = uuid,
            sni = cleanDomain
        )
    }
}
