package com.example.cfclean.engine

import com.example.cfclean.data.IpScanMode
import com.example.cfclean.data.ScanStrategy
import com.example.cfclean.data.IPRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

data class IPResult(
    val ip: String,
    val ping: Long = -1,
    val jitter: Long = -1,
    val latency: Long = -1,
    val uploadSpeed: Double = 0.0,
    val downloadSpeed: Double = 0.0,
    val timestamp: Long = System.currentTimeMillis(),
    val city: String = "Unknown",
    val isp: String = "Unknown"
)

data class ScanConfig(
    val maxIp: Int = 20,
    val concurrency: Int = 24,
    val port: Int = 443,
    val maxPing: Long = 200,
    val maxJitter: Long = 100,
    val maxLatency: Long = 500,
    val minUploadSpeed: Double = 0.2,
    val minDownloadSpeed: Double = 2.0,
    val testSizeKb: Int = 1024,
    val enablePing: Boolean = true,
    val enableJitter: Boolean = true,
    val enableUpload: Boolean = true,
    val enableDownload: Boolean = true,
    val ipMode: IpScanMode = IpScanMode.IPV4,
    val scanStrategy: ScanStrategy = ScanStrategy.BALANCED_SAMPLE,
    val ipInclude: String = "",
    val ipExclude: String = ""
)

enum class ScanPhase {
    IDLE,
    PING_AND_JITTER,
    UPLOAD_SPEED,
    DOWNLOAD_SPEED,
    DONE
}

data class ScanProgress(
    val testedCount: Int = 0,
    val totalCandidates: Int = 0,
    val validCount: Int = 0,
    val targetValidCount: Int = 20,
    val phase: ScanPhase = ScanPhase.IDLE,
    val statusText: String = "Ready to scan"
)

class IPScanner(
    private val config: ScanConfig,
    private val onProgress: (ScanProgress) -> Unit = {},
    private val onValidIpFound: (IPResult) -> Unit = {}
) {
    companion object {
        private const val SPEED_HOST = "speed.cloudflare.com"
    }

    private val baseClient = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    /**
     * Step-by-step pipeline:
     * 1. Ping (concurrent)
     * 2. Jitter & HTTP Latency (concurrent)
     * 3. Upload Speed (strictly sequential, 1 IP at a time with zero concurrent Ping/Jitter active)
     * 4. Download Speed (strictly sequential, 1 IP at a time right after Upload)
     */
    suspend fun scanIPs(ipList: List<String>): List<IPResult> = withContext(Dispatchers.IO) {
        val validResults = mutableListOf<IPResult>()
        val targetMax = config.maxIp.coerceAtLeast(1)
        val concurrency = config.concurrency.coerceIn(1, 128)
        val totalCandidates = ipList.size
        val testedCounter = AtomicInteger(0)

        var cursor = 0
        while (cursor < ipList.size && validResults.size < targetMax) {
            currentCoroutineContext().ensureActive()

            val remainingNeeded = targetMax - validResults.size
            val batchSize = (remainingNeeded * 4).coerceAtLeast(concurrency).coerceAtMost(120)
            val batchEnd = (cursor + batchSize).coerceAtMost(ipList.size)
            val batch = ipList.subList(cursor, batchEnd)
            cursor = batchEnd

            // PHASE A: Concurrent Ping -> Jitter & Latency
            val semaphore = Semaphore(concurrency)
            val passedPingAndJitter: List<IPResult> = coroutineScope {
                batch.map { ip ->
                    async {
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            val currentTested = testedCounter.incrementAndGet()
                            onProgress(
                                ScanProgress(
                                    testedCount = currentTested,
                                    totalCandidates = totalCandidates,
                                    validCount = validResults.size,
                                    targetValidCount = targetMax,
                                    phase = ScanPhase.PING_AND_JITTER,
                                    statusText = "Ping & Jitter (concurrent): $ip"
                                )
                            )

                            var pingMs = -1L
                            if (config.enablePing) {
                                pingMs = testTcpPing(ip, config.port, config.maxPing)
                                if (pingMs < 0 || pingMs > config.maxPing) {
                                    return@withPermit null
                                }
                            }

                            var latencyMs = -1L
                            var jitterMs = -1L
                            if (config.enableJitter) {
                                val (lat, jit) = testLatencyAndJitter(ip, config.maxLatency)
                                if (lat < 0 || jit < 0 || jit > config.maxJitter || lat > config.maxLatency) {
                                    return@withPermit null
                                }
                                latencyMs = lat
                                jitterMs = jit
                            }

                            IPResult(
                                ip = ip,
                                ping = pingMs,
                                jitter = jitterMs,
                                latency = latencyMs
                            )
                        }
                    }
                }.awaitAll().filterNotNull()
            }

            // PHASE B: Strictly Sequential Speed Tests (Upload -> Download)
            // No concurrent ping/jitter requests are in flight here, so bandwidth measurements remain uncontended.
            for (candidate in passedPingAndJitter) {
                currentCoroutineContext().ensureActive()
                if (validResults.size >= targetMax) break

                // City and organization describe the tester's location/network,
                // not the Cloudflare Anycast IP's GeoIP Point of Presence. They are
                // attached by MainActivity immediately before signing/reporting.
                var updated = candidate

                if (config.enableUpload) {
                    onProgress(
                        ScanProgress(
                            testedCount = testedCounter.get(),
                            totalCandidates = totalCandidates,
                            validCount = validResults.size,
                            targetValidCount = targetMax,
                            phase = ScanPhase.UPLOAD_SPEED,
                            statusText = "Upload speed (sequential): ${candidate.ip}"
                        )
                    )
                    val uploadMbps = testUploadSpeed(candidate.ip, config.testSizeKb, config.minUploadSpeed)
                    if (uploadMbps < config.minUploadSpeed) continue
                    updated = updated.copy(uploadSpeed = uploadMbps)
                }

                if (config.enableDownload) {
                    onProgress(
                        ScanProgress(
                            testedCount = testedCounter.get(),
                            totalCandidates = totalCandidates,
                            validCount = validResults.size,
                            targetValidCount = targetMax,
                            phase = ScanPhase.DOWNLOAD_SPEED,
                            statusText = "Download speed (sequential): ${candidate.ip}"
                        )
                    )
                    val downloadMbps = testDownloadSpeed(candidate.ip, config.testSizeKb, config.minDownloadSpeed)
                    if (downloadMbps < config.minDownloadSpeed) continue
                    updated = updated.copy(downloadSpeed = downloadMbps)
                }

                validResults.add(updated)
                onValidIpFound(updated)
            }
        }

        onProgress(
            ScanProgress(
                testedCount = testedCounter.get(),
                totalCandidates = totalCandidates,
                validCount = validResults.size,
                targetValidCount = targetMax,
                phase = ScanPhase.DONE,
                statusText = "Done! Found ${validResults.size} valid IP(s) after testing ${testedCounter.get()} candidate(s)."
            )
        )

        validResults
    }

    /**
     * Re-tests a single saved IP and returns an updated result.
     * Used by the "Fast Test" action on the Saved IPs tab. Unlike [scanIPs]
     * this never rejects an IP, it just refreshes its last measurements.
     */
    suspend fun fastTestIp(
        ip: String,
        city: String = "Unknown",
        isp: String = "Unknown"
    ): IPResult = withContext(Dispatchers.IO) {
        val ping = if (config.enablePing) {
            testTcpPing(ip, config.port, config.maxPing)
        } else {
            -1L
        }
        val (latency, jitter) = if (config.enableJitter) {
            testLatencyAndJitter(ip, config.maxLatency)
        } else {
            Pair(-1L, -1L)
        }
        val upload = if (config.enableUpload) {
            testUploadSpeed(ip, config.testSizeKb, config.minUploadSpeed)
        } else {
            0.0
        }
        val download = if (config.enableDownload) {
            testDownloadSpeed(ip, config.testSizeKb, config.minDownloadSpeed)
        } else {
            0.0
        }

        IPResult(
            ip = ip,
            ping = ping,
            jitter = jitter,
            latency = latency,
            uploadSpeed = upload,
            downloadSpeed = download,
            timestamp = System.currentTimeMillis(),
            city = city,
            isp = isp
        )
    }

    private fun createPinnedClient(ip: String, timeoutMs: Long): OkHttpClient {
        val resolvedBytes = InetAddress.getByName(ip).address
        val pinnedDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return listOf(InetAddress.getByAddress(hostname, resolvedBytes))
            }
        }
        val safeTimeout = timeoutMs.coerceAtLeast(1500L)
        return baseClient.newBuilder()
            .dns(pinnedDns)
            .connectionPool(ConnectionPool(2, 15, TimeUnit.SECONDS))
            .connectTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .readTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .writeTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .callTimeout((safeTimeout * 2).coerceAtLeast(3000L), TimeUnit.MILLISECONDS)
            .build()
    }

    private fun testTcpPing(ip: String, port: Int, maxPingMs: Long): Long {
        return try {
            val address = InetAddress.getByName(ip)
            val timeoutMs = maxPingMs.toInt().coerceIn(200, 5000)
            Socket().use { socket ->
                val startNs = System.nanoTime()
                socket.connect(InetSocketAddress(address, port), timeoutMs)
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                elapsedMs
            }
        } catch (_: Exception) {
            -1L
        }
    }

    private fun testLatencyAndJitter(ip: String, maxLatencyMs: Long): Pair<Long, Long> {
        val latencies = mutableListOf<Long>()
        val client = try {
            createPinnedClient(ip, (maxLatencyMs * 1.5).toLong())
        } catch (_: Exception) {
            return Pair(-1L, -1L)
        }

        try {
            repeat(4) {
                val request = Request.Builder()
                    .url("https://$SPEED_HOST/__down?bytes=1000")
                    .header("Host", SPEED_HOST)
                    .build()

                val startNs = System.nanoTime()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return Pair(-1L, -1L)
                    response.body?.bytes()
                }
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                latencies.add(elapsedMs)
            }

            val avgLatency = latencies.average().toLong()
            var jitterSum = 0L
            for (i in 1 until latencies.size) {
                jitterSum += abs(latencies[i] - latencies[i - 1])
            }
            val jitter = jitterSum / (latencies.size - 1)
            return Pair(avgLatency, jitter)
        } catch (_: Exception) {
            return Pair(-1L, -1L)
        } finally {
            client.connectionPool.evictAll()
        }
    }

    private fun testUploadSpeed(ip: String, sizeKb: Int, minSpeedMbps: Double): Double {
        val uploadBytes = ((sizeKb.coerceAtLeast(64) * 1024L) / 4L).coerceAtLeast(16384L)
        val minBytesPerSec = (minSpeedMbps.coerceAtLeast(0.05) * 125_000.0)
        val timeoutMs = ((uploadBytes / minBytesPerSec) * 1000.0 * 1.5).toLong().coerceIn(3000L, 30000L)

        val client = try {
            createPinnedClient(ip, timeoutMs)
        } catch (_: Exception) {
            return 0.0
        }

        return try {
            val payload = ByteArray(uploadBytes.toInt())
            val body = payload.toRequestBody("application/octet-stream".toMediaType())
            val request = Request.Builder()
                .url("https://$SPEED_HOST/__up")
                .header("Host", SPEED_HOST)
                .post(body)
                .build()

            val startNs = System.nanoTime()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return 0.0
                response.body?.close()
            }
            val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
            val mbps = (uploadBytes * 8.0) / elapsedSec / 1_000_000.0
            (mbps * 100.0).roundToInt() / 100.0
        } catch (_: Exception) {
            0.0
        } finally {
            client.connectionPool.evictAll()
        }
    }

    private fun testDownloadSpeed(ip: String, sizeKb: Int, minSpeedMbps: Double): Double {
        val downloadBytes = sizeKb.coerceAtLeast(64) * 1024L
        val minBytesPerSec = (minSpeedMbps.coerceAtLeast(0.05) * 125_000.0)
        val timeoutMs = ((downloadBytes / minBytesPerSec) * 1000.0 * 1.5).toLong().coerceIn(3000L, 45000L)

        val client = try {
            createPinnedClient(ip, timeoutMs)
        } catch (_: Exception) {
            return 0.0
        }

        return try {
            val request = Request.Builder()
                .url("https://$SPEED_HOST/__down?bytes=$downloadBytes")
                .header("Host", SPEED_HOST)
                .build()

            var bytesReadTotal = 0L
            val startNs = System.nanoTime()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return 0.0
                val stream = response.body?.byteStream() ?: return 0.0
                val buffer = ByteArray(16384)
                stream.use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        bytesReadTotal += read
                    }
                }
            }
            if (bytesReadTotal <= 0L) return 0.0
            val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
            val mbps = (bytesReadTotal * 8.0) / elapsedSec / 1_000_000.0
            (mbps * 100.0).roundToInt() / 100.0
        } catch (_: Exception) {
            0.0
        } finally {
            client.connectionPool.evictAll()
        }
    }
}
