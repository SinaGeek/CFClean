package com.example.cfclean.engine

import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import kotlin.system.measureTimeMillis

data class IPResult(
    val ip: String,
    val ping: Long = -1,
    val jitter: Long = -1,
    val latency: Long = -1,
    val uploadSpeed: Double = 0.0,
    val downloadSpeed: Double = 0.0,
    val timestamp: Long = System.currentTimeMillis()
)

data class ScanConfig(
    val maxPing: Long = 500,
    val maxJitter: Long = 100,
    val maxLatency: Long = 1000,
    val minDownloadSpeed: Double = 3.0,
    val minUploadSpeed: Double = 0.2,
    val testSize: Int = 1024,
    val enablePing: Boolean = true,
    val enableLatency: Boolean = true,
    val enableUpload: Boolean = true,
    val enableDownload: Boolean = true
)

class IPScanner(
    private val config: ScanConfig,
    private val onProgress: (String, Int, Int) -> Unit = { _, _, _ -> }
) {
    
    private val client = OkHttpClient.Builder()
        .connectTimeout(config.maxLatency / 1000, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(config.maxLatency / 1000, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(config.maxLatency / 1000, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    suspend fun scanIPs(ipList: List<String>): List<IPResult> = withContext(Dispatchers.IO) {
        val validResults = mutableListOf<IPResult>()
        
        // Phase 1: Concurrent Ping and Jitter tests
        val pingResults = ipList.mapIndexed { index, ip ->
            async {
                onProgress("Testing $ip", index + 1, ipList.size)
                
                var result = IPResult(ip)
                
                // Test Ping (concurrent)
                if (config.enablePing) {
                    val ping = testPing(ip)
                    if (ping > config.maxPing) return@async null
                    result = result.copy(ping = ping)
                }
                
                // Test Latency and Jitter (concurrent)
                if (config.enableLatency) {
                    val (latency, jitter) = testLatencyAndJitter(ip)
                    if (jitter > config.maxJitter || latency > config.maxLatency) return@async null
                    result = result.copy(latency = latency, jitter = jitter)
                }
                
                result
            }
        }.awaitAll().filterNotNull()
        
        // Phase 2: Sequential Speed Tests
        for ((index, result) in pingResults.withIndex()) {
            var updatedResult = result
            
            // Upload Test (sequential)
            if (config.enableUpload) {
                onProgress("Upload test ${result.ip}", index + 1, pingResults.size)
                val uploadSpeed = testUploadSpeed(result.ip)
                if (uploadSpeed < config.minUploadSpeed) continue
                updatedResult = updatedResult.copy(uploadSpeed = uploadSpeed)
            }
            
            // Download Test (sequential)
            if (config.enableDownload) {
                onProgress("Download test ${result.ip}", index + 1, pingResults.size)
                val downloadSpeed = testDownloadSpeed(result.ip)
                if (downloadSpeed < config.minDownloadSpeed) continue
                updatedResult = updatedResult.copy(downloadSpeed = downloadSpeed)
            }
            
            validResults.add(updatedResult)
        }
        
        validResults
    }

    private fun testPing(ip: String): Long {
        return try {
            val startTime = System.currentTimeMillis()
            val address = InetAddress.getByName(ip)
            val reachable = address.isReachable((config.maxPing * 1.5).toInt())
            if (reachable) {
                System.currentTimeMillis() - startTime
            } else {
                config.maxPing + 1
            }
        } catch (e: Exception) {
            config.maxPing + 1
        }
    }

    private fun testLatencyAndJitter(ip: String): Pair<Long, Long> {
        val latencies = mutableListOf<Long>()
        val testSize = 1000
        
        try {
            repeat(4) {
                val request = Request.Builder()
                    .url("https://$ip/__down?bytes=$testSize")
                    .header("Host", "speed.cloudflare.com")
                    .build()
                
                val latency = measureTimeMillis {
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) throw IOException("Unexpected code $response")
                        response.body?.bytes()
                    }
                }
                
                latencies.add(latency)
            }
            
            val avgLatency = latencies.average().toLong()
            val jitter = if (latencies.size > 1) {
                var sum = 0L
                for (i in 1 until latencies.size) {
                    sum += kotlin.math.abs(latencies[i] - latencies[i - 1])
                }
                sum / (latencies.size - 1)
            } else {
                0L
            }
            
            return Pair(avgLatency, jitter)
        } catch (e: Exception) {
            return Pair(config.maxLatency + 1, config.maxJitter + 1)
        }
    }

    private fun testDownloadSpeed(ip: String): Double {
        try {
            val downloadSize = config.testSize * 1024L
            val request = Request.Builder()
                .url("https://$ip/__down?bytes=$downloadSize")
                .header("Host", "speed.cloudflare.com")
                .build()
            
            val duration = measureTimeMillis {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("Unexpected code $response")
                    response.body?.bytes()
                }
            }
            
            // Speed in Mbps
            return (downloadSize * 8.0 / duration / 1000.0)
        } catch (e: Exception) {
            return 0.0
        }
    }

    private fun testUploadSpeed(ip: String): Double {
        try {
            val uploadSize = config.testSize * 1024L / 4
            val data = ByteArray(uploadSize.toInt())
            val requestBody = data.toRequestBody("application/octet-stream".toMediaType())
            
            val request = Request.Builder()
                .url("https://$ip/__up")
                .header("Host", "speed.cloudflare.com")
                .post(requestBody)
                .build()
            
            val duration = measureTimeMillis {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("Unexpected code $response")
                    response.body?.string()
                }
            }
            
            // Speed in Mbps
            return (uploadSize * 8.0 / duration / 1000.0)
        } catch (e: Exception) {
            return 0.0
        }
    }
}
