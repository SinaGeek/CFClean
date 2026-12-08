package com.example.cfclean

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import com.example.cfclean.data.IPRepository
import com.example.cfclean.data.IpScanMode
import com.example.cfclean.data.ScanStrategy
import com.example.cfclean.data.SavedIpsStorage
import com.example.cfclean.engine.CloudflareDataReporter
import com.example.cfclean.engine.CloudflareDataReporter.ScanStats
import com.example.cfclean.engine.CloudflareDataReporter.calculateStats
import com.example.cfclean.engine.CloudflareDnsUpdater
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
        setContent {
            var isScanning by remember { mutableStateOf(false) }
            var progress by remember { mutableStateOf(ScanProgress()) }
            var liveResults by remember { mutableStateOf<List<IPResult>>(emptyList()) }
            var savedResults by remember { mutableStateOf<List<IPResult>>(emptyList()) }
            var statusMessage by remember { mutableStateOf<String?>(null) }
            var scanStats by remember { mutableStateOf<ScanStats?>(null) }

            LaunchedEffect(Unit) {
                savedResults = withContext(Dispatchers.IO) {
                    SavedIpsStorage.loadAll(applicationContext)
                }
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

            MaterialTheme {
                MainScreen(
                    isScanning = isScanning,
                    progress = progress,
                    liveResults = liveResults,
                    savedResults = savedResults,
                    statusMessage = statusMessage,
                    onDismissStatus = { statusMessage = null },
                    scanStats = scanStats,
                    onStartScan = { config ->
                        if (!isScanning) {
                            isScanning = true
                            liveResults = emptyList()
                            savedResults = emptyList()
                            scanStats = null
                            SavedIpsStorage.clear(applicationContext)
                            progress = ScanProgress(
                                targetValidCount = config.maxIp,
                                phase = ScanPhase.PING_AND_JITTER,
                                statusText = "Preparing CIDR ranges..."
                            )
                            scanJob = startScanning(
                                config = config,
                                onProgressUpdate = { p -> progress = p },
                                onValidIp = { valid ->
                                    val updatedLive = liveResults + valid
                                    liveResults = updatedLive
                                    val merged = (listOf(valid) + savedResults)
                                        .distinctBy { it.ip }
                                    savedResults = merged
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        SavedIpsStorage.saveAll(applicationContext, merged)
                                    }
                                },
                                onFinished = { finalCount, cancelled ->
                                    isScanning = false
                                    scanStats = calculateStats(liveResults)

                                    // Report results to Cloudflare D1 via Worker
                                    if (liveResults.isNotEmpty() && !cancelled) {
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            val reportResult = CloudflareDataReporter.reportResults(
                                                ips = liveResults,
                                                stats = scanStats!!
                                            )
                                            withContext(Dispatchers.Main) {
                                                statusMessage = "Reported to Cloudflare: $reportResult"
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
