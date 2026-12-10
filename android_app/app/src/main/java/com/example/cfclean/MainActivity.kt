package com.example.cfclean

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import com.example.cfclean.data.AppSettings
import com.example.cfclean.data.IPRepository
import com.example.cfclean.data.IpRanking
import com.example.cfclean.data.IpScanMode
import com.example.cfclean.data.ScanStrategy
import com.example.cfclean.data.SavedIpsStorage
import com.example.cfclean.engine.CloudflareDataReporter
import com.example.cfclean.engine.CloudflareDataReporter.ScanStats
import com.example.cfclean.engine.CloudflareDataReporter.calculateStats
import com.example.cfclean.engine.CloudflareDnsUpdater
import com.example.cfclean.engine.GeoIpService
import com.example.cfclean.engine.IPResult
import com.example.cfclean.engine.IPScanner
import com.example.cfclean.engine.ScanConfig
import com.example.cfclean.engine.ScanPhase
import com.example.cfclean.engine.ScanProgress
import com.example.cfclean.ui.MainScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var scanJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppSettings.load(applicationContext)
        setContent {
            var isScanning by remember { mutableStateOf(false) }
            var progress by remember { mutableStateOf(ScanProgress()) }
            var liveResults by remember { mutableStateOf<List<IPResult>>(emptyList()) }
            var savedResults by remember { mutableStateOf<List<IPResult>>(emptyList()) }
            var statusMessage by remember { mutableStateOf<String?>(null) }
            var scanStats by remember { mutableStateOf<ScanStats?>(null) }
            var suggestedCities by remember { mutableStateOf<List<String>>(emptyList()) }
            var suggestedOrganizations by remember { mutableStateOf<List<String>>(emptyList()) }
            var myCity by remember { mutableStateOf("") }
            var myOrganization by remember { mutableStateOf("") }
            var serverResults by remember { mutableStateOf<List<IPResult>>(emptyList()) }
            var latestServerEntries by remember { mutableStateOf<List<CloudflareDataReporter.ServerIpEntry>>(emptyList()) }
            var serverAverages by remember { mutableStateOf<CloudflareDataReporter.ServerAverages?>(null) }
            var serverResultsError by remember { mutableStateOf<String?>(null) }
            var isLoadingServerResults by remember { mutableStateOf(false) }
            var searchMaxPing by remember { mutableStateOf("200") }
            var searchMaxJitter by remember { mutableStateOf("100") }
            var searchMaxLatency by remember { mutableStateOf("500") }
            var searchMinUpload by remember { mutableStateOf("0.2") }
            var searchMinDownload by remember { mutableStateOf("2.0") }
            var searchDefaultsVersion by remember { mutableStateOf(0) }
            var isFastTesting by remember { mutableStateOf(false) }

            fun refreshSuggestions() {
                lifecycleScope.launch {
                    val cities = CloudflareDataReporter.fetchTopCities(5)
                    val organizations = CloudflareDataReporter.fetchTopOrganizations(5)
                    suggestedCities = cities
                    suggestedOrganizations = organizations
                }
            }

            fun refreshServerResults(
                city: String = myCity,
                isp: String = myOrganization,
                period: CloudflareDataReporter.StatPeriod = CloudflareDataReporter.StatPeriod.TOTAL
            ) {
                lifecycleScope.launch {
                    isLoadingServerResults = true
                    val response = CloudflareDataReporter.fetchServerResults(
                        city = city,
                        isp = isp,
                        period = period,
                        limit = 100
                    )
                    serverResults = response.results
                    latestServerEntries = response.entries
                    serverAverages = response.averages
                    serverResultsError = response.error
                    isLoadingServerResults = false
                }
            }

            LaunchedEffect(Unit) {
                savedResults = withContext(Dispatchers.IO) {
                    SavedIpsStorage.loadAll(applicationContext)
                }
                refreshSuggestions()
                val ownInfo = GeoIpService.getOwnInfo()
                myCity = ownInfo.first
                myOrganization = ownInfo.second
            }

            val exportTxtLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("text/plain")
            ) { uri ->
                if (uri != null) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        runCatching {
                            contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(SavedIpsStorage.toTxt(savedResults).toByteArray())
                            }
                        }.onSuccess {
                            statusMessage = "Exported ${savedResults.size} IP(s) to TXT"
                        }.onFailure { e ->
                            statusMessage = "Export failed: ${e.message}"
                        }
                    }
                }
            }

            val exportCsvLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("text/csv")
            ) { uri ->
                if (uri != null) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        runCatching {
                            contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(SavedIpsStorage.toCsv(savedResults).toByteArray())
                            }
                        }.onSuccess {
                            statusMessage = "Exported ${savedResults.size} IP(s) to CSV"
                        }.onFailure { e ->
                            statusMessage = "Export failed: ${e.message}"
                        }
                    }
                }
            }

            val useDark = when (AppSettings.themeMode) {
                AppSettings.THEME_DARK -> true
                AppSettings.THEME_LIGHT -> false
                else -> isSystemInDarkTheme()
            }
            MaterialTheme(
                colorScheme = if (useDark) darkColorScheme() else lightColorScheme()
            ) {
                MainScreen(
                    isScanning = isScanning,
                    progress = progress,
                    liveResults = liveResults,
                    savedResults = savedResults,
                    statusMessage = statusMessage,
                    onDismissStatus = { statusMessage = null },
                    scanStats = scanStats,
                    suggestedCities = suggestedCities,
                    suggestedOrganizations = suggestedOrganizations,
                    defaultCity = myCity,
                    defaultOrganization = myOrganization,
                    serverResults = serverResults,
                    serverAverages = serverAverages,
                    latestServerEntries = latestServerEntries,
                    serverResultsError = serverResultsError,
                    isLoadingServerResults = isLoadingServerResults,
                    searchMaxPing = searchMaxPing,
                    searchMaxJitter = searchMaxJitter,
                    searchMaxLatency = searchMaxLatency,
                    searchMinUpload = searchMinUpload,
                    searchMinDownload = searchMinDownload,
                    searchDefaultsVersion = searchDefaultsVersion,
                    onUpdateSearchDefaults = { ping, jitter, latency, upload, download, sourceLabel ->
                        searchMaxPing = ping
                        searchMaxJitter = jitter
                        searchMaxLatency = latency
                        searchMinUpload = upload
                        searchMinDownload = download
                        searchDefaultsVersion++
                        Toast.makeText(
                            applicationContext,
                            "Applied $sourceLabel averages to scan & search thresholds (Ping ≤ $ping, Jitter ≤ $jitter, Latency ≤ $latency, Up ≥ $upload, Down ≥ $download)",
                            Toast.LENGTH_LONG
                        ).show()
                    },
                    onRefreshSuggestions = { refreshSuggestions() },
                    onRefreshServerResults = { city, isp, period -> refreshServerResults(city, isp, period) },
                    isFastTesting = isFastTesting,
                    onStartScan = { config ->
                        if (!isScanning) {
                            isScanning = true
                            liveResults = emptyList()
                            scanStats = null
                            progress = ScanProgress(
                                targetValidCount = config.maxIp,
                                phase = ScanPhase.PING_AND_JITTER,
                                statusText = "Preparing CIDR ranges..."
                            )
                            scanJob = startScanning(
                                config = config,
                                onProgressUpdate = { p -> progress = p },
                                onValidIp = { valid ->
                                    val updatedLive = (liveResults + valid).distinctBy { it.ip }
                                    liveResults = updatedLive
                                    // Update in place when the IP already exists, otherwise append.
                                    // This keeps the user's saved order stable.
                                    val merged = savedResults.toMutableList()
                                    val existingIndex = merged.indexOfFirst { it.ip == valid.ip }
                                    if (existingIndex >= 0) {
                                        merged[existingIndex] = valid
                                    } else {
                                        merged.add(valid)
                                    }
                                    savedResults = merged
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        SavedIpsStorage.saveAll(applicationContext, merged)
                                    }
                                },
                                onFinished = { finalCount, cancelled ->
                                    isScanning = false
                                    scanStats = calculateStats(liveResults)

                                    // Report results to Cloudflare D1 via Worker whenever valid IPs were found
                                    if (liveResults.isNotEmpty()) {
                                        val resultsToReport = liveResults.map {
                                            it.copy(city = myCity.ifBlank { "Unknown" }, isp = myOrganization.ifBlank { "Unknown" })
                                        }
                                        val statsToReport = scanStats!!
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            val reportResult = CloudflareDataReporter.reportResults(
                                                ips = resultsToReport,
                                                stats = statsToReport
                                            )
                                            withContext(Dispatchers.Main) {
                                                statusMessage = "Reported to Cloudflare: $reportResult"
                                                refreshSuggestions()
                                                refreshServerResults()
                                            }
                                        }
                                    }

                                    if (cancelled) {
                                        progress = progress.copy(
                                            phase = ScanPhase.IDLE,
                                            statusText = "Scan stopped ($finalCount valid found)."
                                        )
                                    } else {
                                        statusMessage = "Scan complete: $finalCount valid IP(s) saved"
                                    }
                                    refreshSuggestions()
                                }
                            )
                        }
                    },
                    onStopScan = {
                        scanJob?.cancel()
                        isScanning = false
                        progress = progress.copy(
                            phase = ScanPhase.IDLE,
                            statusText = "Scan stopped by user."
                        )
                    },
                    onCopyIp = { ip ->
                        copyToClipboard("Cloudflare IP", ip)
                        statusMessage = "Copied $ip"
                    },
                    onCopyAllSaved = {
                        val txt = SavedIpsStorage.toTxt(savedResults).trim()
                        if (txt.isNotEmpty()) {
                            copyToClipboard("Cloudflare IPs", txt)
                            statusMessage = "Copied ${savedResults.size} IP(s)"
                        }
                    },
                    onExportTxt = { exportTxtLauncher.launch("selected-ips.txt") },
                    onExportCsv = { exportCsvLauncher.launch("selected-ips.csv") },
                    onShareSaved = {
                        val txt = SavedIpsStorage.toTxt(savedResults).trim()
                        if (txt.isNotEmpty()) {
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "Clean Cloudflare IPs")
                                putExtra(Intent.EXTRA_TEXT, txt)
                            }
                            startActivity(Intent.createChooser(shareIntent, "Share Clean IPs"))
                        }
                    },
                    onClearSaved = {
                        savedResults = emptyList()
                        lifecycleScope.launch(Dispatchers.IO) {
                            SavedIpsStorage.clear(applicationContext)
                        }
                        statusMessage = "Cleared saved IPs"
                    },
                    onFastTest = {
                        if (!isFastTesting && savedResults.isNotEmpty()) {
                            isFastTesting = true
                            val snapshot = savedResults
                            statusMessage = "Fast testing ${snapshot.size} saved IP(s)..."
                            lifecycleScope.launch(Dispatchers.IO) {
                                val config = ScanConfig(
                                    maxIp = snapshot.size,
                                    concurrency = 8,
                                    port = 443,
                                    maxPing = 1000,
                                    maxJitter = 1000,
                                    maxLatency = 3000,
                                    minUploadSpeed = 1.0,
                                    minDownloadSpeed = 2.0,
                                    testSizeKb = 512,
                                    enablePing = true,
                                    enableJitter = true,
                                    enableUpload = true,
                                    enableDownload = true
                                )
                                val scanner = IPScanner(config)
                                val refreshed = snapshot.map { previous ->
                                    val measured = scanner.fastTestIp(
                                        ip = previous.ip,
                                        city = previous.city,
                                        isp = previous.isp
                                    )
                                    previous.copy(
                                        ping = if (measured.ping > 0) measured.ping else previous.ping,
                                        jitter = if (measured.jitter > 0) measured.jitter else previous.jitter,
                                        latency = if (measured.latency > 0) measured.latency else previous.latency,
                                        uploadSpeed = if (measured.uploadSpeed > 0) measured.uploadSpeed else previous.uploadSpeed,
                                        downloadSpeed = if (measured.downloadSpeed > 0) measured.downloadSpeed else previous.downloadSpeed,
                                        timestamp = measured.timestamp
                                    )
                                }
                                // Order the best 20 by composite rank (sum of per-metric ranks),
                                // keeping the rest in the user's original order.
                                val ordered = IpRanking.orderForDisplay(refreshed, topN = 20)
                                SavedIpsStorage.saveAll(applicationContext, ordered)

                                val top = ordered.take(20).map {
                                    it.copy(city = myCity.ifBlank { "Unknown" }, isp = myOrganization.ifBlank { "Unknown" })
                                }
                                val reportMessage = if (top.isNotEmpty()) {
                                    CloudflareDataReporter.reportResults(top, calculateStats(top))
                                } else {
                                    "Nothing to report"
                                }

                                withContext(Dispatchers.Main) {
                                    savedResults = ordered
                                    scanStats = calculateStats(ordered)
                                    isFastTesting = false
                                    statusMessage = "Fast test done for ${ordered.size} IP(s). $reportMessage"
                                    refreshSuggestions()
                                    refreshServerResults()
                                }
                            }
                        }
                    },
                    onUploadCloudflare = { email, apiKey, zoneId, subdomain, deleteExisting ->
                        lifecycleScope.launch {
                            val ips = savedResults.map { it.ip }
                            val result = CloudflareDnsUpdater.uploadCleanIps(
                                email = email,
                                apiKey = apiKey,
                                zoneId = zoneId,
                                subdomain = subdomain,
                                ips = ips,
                                deleteExisting = deleteExisting
                            )
                            statusMessage = result.getOrElse { "Cloudflare error: ${it.message}" }
                        }
                    }
                )
            }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun startScanning(
        config: ScanConfig,
        onProgressUpdate: (ScanProgress) -> Unit,
        onValidIp: (IPResult) -> Unit,
        onFinished: (Int, Boolean) -> Unit
    ): Job {
        return lifecycleScope.launch(Dispatchers.IO) {
            var foundCount = 0
            try {
                val rawCidrs = buildList {
                    if (config.ipMode == IpScanMode.IPV4 || config.ipMode == IpScanMode.BOTH) {
                        addAll(IPRepository.loadIPv4Cidrs(applicationContext))
                    }
                    if (config.ipMode == IpScanMode.IPV6 || config.ipMode == IpScanMode.BOTH) {
                        addAll(IPRepository.loadIPv6Cidrs(applicationContext))
                    }
                }

                val filtered = IPRepository.filterCidrs(rawCidrs, config.ipInclude, config.ipExclude)

                // Generate candidates based on strategy - supports millions of IPs
                val candidates = when (config.scanStrategy) {
                    ScanStrategy.FULL_IPV4_ENUM -> IPRepository.generateCandidateIps(
                        cidrs = filtered,
                        strategy = ScanStrategy.FULL_IPV4_ENUM,
                        maxCandidates = 1000000,
                        ipsPerCidr = 1
                    )
                    ScanStrategy.BALANCED_SAMPLE -> IPRepository.generateCandidateIps(
                        cidrs = filtered,
                        strategy = ScanStrategy.BALANCED_SAMPLE,
                        maxCandidates = 50000,
                        ipsPerCidr = 10
                    )
                    ScanStrategy.RANDOM_SAMPLE -> IPRepository.generateCandidateIps(
                        cidrs = filtered,
                        strategy = ScanStrategy.RANDOM_SAMPLE,
                        maxCandidates = 50000
                    )
                }

                if (candidates.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        onProgressUpdate(
                            ScanProgress(
                                phase = ScanPhase.DONE,
                                statusText = "No matching IPs found for the selected filters."
                            )
                        )
                        onFinished(0, false)
                    }
                    return@launch
                }

                val scanner = IPScanner(
                    config = config,
                    onProgress = { progress ->
                        lifecycleScope.launch(Dispatchers.Main) {
                            onProgressUpdate(progress)
                        }
                    },
                    onValidIpFound = { valid ->
                        foundCount++
                        lifecycleScope.launch(Dispatchers.Main) {
                            onValidIp(valid)
                        }
                    }
                )

                scanner.scanIPs(candidates)
                withContext(Dispatchers.Main) {
                    onFinished(foundCount, false)
                }
            } catch (_: CancellationException) {
                withContext(Dispatchers.Main) {
                    onFinished(foundCount, true)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onProgressUpdate(
                        ScanProgress(
                            phase = ScanPhase.DONE,
                            statusText = "Scan error: ${e.message}"
                        )
                    )
                    onFinished(foundCount, false)
                }
            }
        }
    }
}
