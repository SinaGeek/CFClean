package com.example.cfclean.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

object CloudflareDataReporter {

    // OkHttp client for sending data to Cloudflare Worker
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private const val JSON_MEDIA = "application/json; charset=utf-8"

    /**
     * POST endpoint for your Cloudflare Worker.
     * Replace this URL with your actual Worker URL after deploying with Wrangler.
     * Example: https://fetchcflcean_bot.your-subdomain.workers.dev/report
     */
    private const val WORKER_URL = "https://fetchcflcean_bot.example.workers.dev/report"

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
        return try {
            // Build JSON payload with scan statistics and individual IP results
            val payload = JSONObject().apply {
                put("agent", userAgent)
                put("timestamp", System.currentTimeMillis())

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

                // Add array of individual IP results with GeoIP data
                put("results", ips.map { ip ->
                    JSONObject().apply {
                        put("ip", ip.ip)
                        put("city", ip.city)
                        put("isp", ip.isp)
                        put("ping", ip.ping)
                        put("jitter", ip.jitter)
                        put("latency", ip.latency)
                        put("upload_speed", ip.uploadSpeed)
                        put("download_speed", ip.downloadSpeed)
                    }
                })
            }

            // Send POST request to Cloudflare Worker
            val request = Request.Builder()
                .url(WORKER_URL)
                .header("Content-Type", JSON_MEDIA)
                .post(payload.toString().toRequestBody(JSON_MEDIA.toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                response.body?.string() ?: "Request sent"
            }
        } catch (e: Exception) {
            "Error reporting to Cloudflare: ${e.message}"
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
        val pings = results.map { it.ping }.filter { it > 0 }
        val uploads = results.map { it.uploadSpeed }.filter { it > 0 }
        val downloads = results.map { it.downloadSpeed }.filter { it > 0 }

        // Helper functions for calculating statistics
        fun avg(list: List<Long>): Double = if (list.isEmpty()) 0.0 else list.sum() / list.size
        fun avgDouble(list: List<Double>): Double = if (list.isEmpty()) 0.0 else list.sum() / list.size
        fun maxOf(list: List<Long>): Long = if (list.isEmpty()) 0L else list.maxOrNull() ?: 0L
        fun maxOfDouble(list: List<Double>): Double = if (list.isEmpty()) 0.0 else list.maxOrNull() ?: 0.0
        fun minOf(list: List<Long>): Long = if (list.isEmpty()) 0L else list.minOrNull() ?: 0L
        fun minOfDouble(list: List<Double>): Double = if (list.isEmpty()) 0.0 else list.minOrNull() ?: 0.0

        return ScanStats(
            maxPing = maxOf(pings),
            minPing = minOf(pings),
            avgPing = avg(pings),
            maxUpload = maxOfDouble(uploads),
            minUpload = minOfDouble(uploads),
            avgUpload = avgDouble(uploads),
            maxDownload = maxOfDouble(downloads),
            minDownload = minOfDouble(downloads),
            avgDownload = avgDouble(downloads)
        )
    }
}
