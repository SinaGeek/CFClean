package com.example.cfclean.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object CloudflareDataReporter {

    // OkHttp client for sending data to Cloudflare Worker
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private const val JSON_MEDIA = "application/json; charset=utf-8"

    /**
     * Live Cloudflare Worker endpoints backed by D1 (fetchcfclean_db).
     * Primary uses the custom domain on hima-safety.ir; secondary uses the
     * workers.dev route in case one hostname is blocked on the local network.
     */
    private val WORKER_BASES = listOf(
        "https://clean.hima-safety.ir",
        "https://fetchcfclean.hima-safety.workers.dev"
    )

    private fun executeWithFallback(buildRequest: (String) -> Request): okhttp3.Response? {
        var lastError: Exception? = null
        for (base in WORKER_BASES) {
            try {
                val resp = client.newCall(buildRequest(base)).execute()
                if (resp.isSuccessful || resp.code in 400..499) {
                    return resp
                }
                resp.close()
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (lastError != null) throw lastError
        return null
    }

    /**
     * Sends scan results and statistics to your Cloudflare Worker.
     * The Worker stores the data in Cloudflare D1 Database for future analysis.
     *
     * @param ips List of valid IP results to report
     * @param stats Aggregated scan statistics (max, min, average)
     * @param userAgent Identifier for the app client
     * @return Response string from the Worker
     */
    suspend fun reportResults(
        ips: List<IPResult>,
        stats: ScanStats,
        userAgent: String = "CleanCF-Android-Scanner"
    ): String = withContext(Dispatchers.IO) {
        try {
            // One timestamp + nonce for the whole report. Every result signature
            // and the batch signature are bound to them (replay protection).
            val timestamp = System.currentTimeMillis()
            val nonce = ResultSigner.newNonce()
            val resultSignatures = ips.map { ResultSigner.signatureForResult(it, timestamp) }
            val batchSignature = ResultSigner.signatureForBatch(
                agent = userAgent,
                timestamp = timestamp,
                nonce = nonce,
                resultSignatures = resultSignatures
            )

            // Build JSON payload with scan statistics and individual IP results
            val payload = JSONObject().apply {
                put("agent", userAgent)
                put("timestamp", timestamp)
                put("nonce", nonce)
                put("signature", batchSignature)

                // Add aggregate statistics object
                put("stats", JSONObject().apply {
                    put("max_ping", stats.maxPing)
                    put("min_ping", stats.minPing)
                    put("avg_ping", stats.avgPing)
                    put("max_upload", stats.maxUpload)
                    put("min_upload", stats.minUpload)
                    put("avg_upload", stats.avgUpload)
                    put("max_download", stats.maxDownload)
                    put("min_download", stats.minDownload)
                    put("avg_download", stats.avgDownload)
                })

                // Add array of individual IP results with GeoIP data and a
                // per-result HMAC signature. Must be a JSONArray (not a Kotlin List),
                // otherwise org.json.JSONObject serializes it as a plain string.
                val resultsArray = org.json.JSONArray()
                ips.forEachIndexed { index, ip ->
                    resultsArray.put(
                        JSONObject().apply {
                            put("ip", ip.ip)
                            put("city", ip.city)
                            put("isp", ip.isp)
                            put("ping", ip.ping)
                            put("jitter", ip.jitter)
                            put("latency", ip.latency)
                            put("upload_speed", ip.uploadSpeed)
                            put("download_speed", ip.downloadSpeed)
                            put("timestamp", ip.timestamp)
                            put("signature", resultSignatures[index])
                        }
                    )
                }
                put("results", resultsArray)
            }

            val requestBody = payload.toString().toRequestBody(JSON_MEDIA.toMediaType())
            val response = executeWithFallback { base ->
                Request.Builder()
                    .url("$base/report")
                    .header("Content-Type", JSON_MEDIA)
                    .post(requestBody)
                    .build()
            } ?: return@withContext "No response from Worker"

            response.use { resp ->
                val text = resp.body?.string() ?: ""
                if (resp.isSuccessful) {
                    JSONObject(text).optString("message", "Reported ${ips.size} result(s)")
                } else {
                    "HTTP ${resp.code}: $text"
                }
            }
        } catch (e: Exception) {
            "Error reporting to Cloudflare: ${e.message}"
        }
    }

    data class ServerAverages(
        val avgPing: Long = 0L,
        val avgJitter: Long = 0L,
        val avgLatency: Long = 0L,
        val avgUpload: Double = 0.0,
        val avgDownload: Double = 0.0
    )

    data class ServerResultsResponse(
        val results: List<IPResult> = emptyList(),
        val averages: ServerAverages? = null,
        val error: String? = null
    )

    /**
     * Fetches community-reported IP results and their averages from the Worker.
     * Always queries the server directly.
     */
    suspend fun fetchServerResults(
        city: String = "",
        isp: String = "",
        limit: Int = 100
    ): ServerResultsResponse = withContext(Dispatchers.IO) {
        try {
            val queryBuilder = StringBuilder("/results?limit=${limit.coerceIn(1, 200)}")
            if (city.isNotBlank()) {
                queryBuilder.append("&city=").append(java.net.URLEncoder.encode(city, "UTF-8"))
            }
            if (isp.isNotBlank()) {
                queryBuilder.append("&isp=").append(java.net.URLEncoder.encode(isp, "UTF-8"))
            }
            val pathAndQuery = queryBuilder.toString()

            val response = executeWithFallback { base ->
                Request.Builder()
                    .url("$base$pathAndQuery")
                    .get()
                    .build()
            } ?: return@withContext ServerResultsResponse(error = "Worker unreachable")

            response.use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext ServerResultsResponse(error = "Server returned HTTP ${resp.code}")
                }
                val body = JSONObject(resp.body?.string() ?: "{}")
                val arr = body.optJSONArray("results") ?: org.json.JSONArray()
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val ip = obj.optString("ip", "").trim()
                        if (ip.isEmpty()) continue
                        add(
                            IPResult(
                                ip = ip,
                                city = obj.optString("city", "Unknown"),
                                isp = obj.optString("isp", "Unknown"),
                                ping = obj.optLong("ping", 0L),
                                jitter = obj.optLong("jitter", 0L),
                                latency = obj.optLong("latency", 0L),
                                uploadSpeed = obj.optDouble("upload_speed", 0.0),
                                downloadSpeed = obj.optDouble("download_speed", 0.0)
                            )
                        )
                    }
                }
                val avgObj = body.optJSONObject("averages")
                val averages = if (avgObj != null) {
                    ServerAverages(
                        avgPing = avgObj.optLong("avg_ping", 0L),
                        avgJitter = avgObj.optLong("avg_jitter", 0L),
                        avgLatency = avgObj.optLong("avg_latency", 0L),
                        avgUpload = avgObj.optDouble("avg_upload", 0.0),
                        avgDownload = avgObj.optDouble("avg_download", 0.0)
                    )
                } else null

                ServerResultsResponse(results = list, averages = averages)
            }
        } catch (e: Exception) {
            ServerResultsResponse(error = e.message ?: "Failed to load server results")
        }
    }

    /**
     * Fetches the most used cities from the Worker (sorted by usage, then alphabetically).
     * Returns an empty list when the Worker is unreachable or not deployed yet.
     */
    suspend fun fetchTopCities(limit: Int = 5): List<String> =
        fetchTopValues("cities", limit)

    /**
     * Fetches the most used organizations / ISPs from the Worker
     * (sorted by usage, then alphabetically).
     */
    suspend fun fetchTopOrganizations(limit: Int = 5): List<String> =
        fetchTopValues("organizations", limit)

    private suspend fun fetchTopValues(kind: String, limit: Int): List<String> =
        withContext(Dispatchers.IO) {
            try {
                val response = executeWithFallback { base ->
                    Request.Builder()
                        .url("$base/$kind?limit=${limit.coerceIn(1, 50)}")
                        .get()
                        .build()
                } ?: return@withContext emptyList()

                response.use { resp ->
                    if (!resp.isSuccessful) return@withContext emptyList()
                    val body = JSONObject(resp.body?.string() ?: "{}")
                    val data = body.optJSONArray("data") ?: return@withContext emptyList()
                    buildList {
                        for (i in 0 until data.length()) {
                            val value = data.optString(i, "").trim()
                            if (value.isNotEmpty()) add(value)
                        }
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

    /**
     * Data class holding aggregated scan statistics.
     * Calculated from all valid IP results after scanning completes.
     */
    data class ScanStats(
        val maxPing: Long = 0,
        val minPing: Long = Long.MAX_VALUE,
        val avgPing: Double = 0.0,
        val maxUpload: Double = 0.0,
        val minUpload: Double = Double.MAX_VALUE,
        val avgUpload: Double = 0.0,
        val maxDownload: Double = 0.0,
        val minDownload: Double = Double.MAX_VALUE,
        val avgDownload: Double = 0.0
    )

    /**
     * Calculates scan statistics from a list of IP results.
     * Computes max, min, and average for ping, upload speed, and download speed.
     */
    fun calculateStats(results: List<IPResult>): ScanStats {
        // Filter out invalid (zero or negative) values
        val pings = results.map { it.ping.toDouble() }.filter { it > 0 }
        val uploads = results.map { it.uploadSpeed }.filter { it > 0 }
        val downloads = results.map { it.downloadSpeed }.filter { it > 0 }

        // Helper functions for calculating statistics
        fun avg(list: List<Double>): Double = if (list.isEmpty()) 0.0 else list.sum() / list.size
        fun maxOf(list: List<Double>): Double = if (list.isEmpty()) 0.0 else list.maxOrNull() ?: 0.0
        fun minOf(list: List<Double>): Double = if (list.isEmpty()) 0.0 else list.minOrNull() ?: 0.0

        return ScanStats(
            maxPing = maxOf(pings).toLong(),
            minPing = minOf(pings).toLong(),
            avgPing = avg(pings),
            maxUpload = maxOf(uploads),
            minUpload = minOf(uploads),
            avgUpload = avg(uploads),
            maxDownload = maxOf(downloads),
            minDownload = minOf(downloads),
            avgDownload = avg(downloads)
        )
    }
}
