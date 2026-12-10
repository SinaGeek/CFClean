package com.example.cfclean.ui

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.cfclean.data.IpScanMode
import com.example.cfclean.data.ScanStrategy
import com.example.cfclean.engine.IPResult
import com.example.cfclean.engine.ScanConfig
import com.example.cfclean.engine.ScanPhase
import com.example.cfclean.engine.ScanProgress
import com.example.cfclean.engine.CloudflareDataReporter.ScanStats
import com.example.cfclean.engine.CloudflareDataReporter.calculateStats
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MainScreen(
    isScanning: Boolean,
    progress: ScanProgress,
    liveResults: List<IPResult>,
    savedResults: List<IPResult>,
    statusMessage: String?,
    onDismissStatus: () -> Unit,
    scanStats: ScanStats?,
    suggestedCities: List<String>,
    suggestedOrganizations: List<String>,
    defaultCity: String,
    defaultOrganization: String,
    serverResults: List<IPResult>,
    serverAverages: com.example.cfclean.engine.CloudflareDataReporter.ServerAverages?,
    latestServerEntries: List<com.example.cfclean.engine.CloudflareDataReporter.ServerIpEntry>,
    serverResultsError: String?,
    isLoadingServerResults: Boolean,
    searchMaxPing: String,
    searchMaxJitter: String,
    searchMaxLatency: String,
    searchMinUpload: String,
    searchMinDownload: String,
    searchDefaultsVersion: Int,
    onUpdateSearchDefaults: (String, String, String, String, String, String) -> Unit,
    onRefreshSuggestions: () -> Unit,
    onRefreshServerResults: (String, String, com.example.cfclean.engine.CloudflareDataReporter.StatPeriod) -> Unit,
    isFastTesting: Boolean,
    onStartScan: (ScanConfig) -> Unit,
    onStopScan: () -> Unit,
    onCopyIp: (String) -> Unit,
    onCopyAllSaved: () -> Unit,
    onExportTxt: () -> Unit,
    onExportCsv: () -> Unit,
    onShareSaved: () -> Unit,
    onClearSaved: () -> Unit,
    onFastTest: () -> Unit,
    onUploadCloudflare: (email: String, apiKey: String, zoneId: String, subdomain: String, deleteExisting: Boolean) -> Unit
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { ProxyState.load(context) }

    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 4 })
    val pagerScope = rememberCoroutineScope()
    val selectedTab = pagerState.currentPage

    // Refresh category suggestions whenever the GeoIP tab becomes active.
    LaunchedEffect(selectedTab) {
        if (selectedTab == 3) onRefreshSuggestions()
    }

    var showProxyDialog by remember { mutableStateOf(false) }

    // Scanner settings state
    var ipMode by remember { mutableStateOf(IpScanMode.IPV4) }
    var scanStrategy by remember { mutableStateOf(ScanStrategy.BALANCED_SAMPLE) }
    var enablePing by remember { mutableStateOf(true) }
    var enableJitter by remember { mutableStateOf(true) }
    var enableUpload by remember { mutableStateOf(true) }
    var enableDownload by remember { mutableStateOf(true) }

    var maxIpText by remember { mutableStateOf("20") }
    var maxPingText by remember { mutableStateOf("200") }
    var maxJitterText by remember { mutableStateOf("100") }
    var maxLatencyText by remember { mutableStateOf("500") }
    var minUploadText by remember { mutableStateOf("0.2") }
    var minDownloadText by remember { mutableStateOf("2.0") }

    // Sync scan thresholds whenever average values are applied from Scan, Saved, or GeoIP tabs.
    LaunchedEffect(searchDefaultsVersion) {
        if (searchDefaultsVersion > 0) {
            maxPingText = searchMaxPing
            maxJitterText = searchMaxJitter
            maxLatencyText = searchMaxLatency
            minUploadText = searchMinUpload
            minDownloadText = searchMinDownload
        }
    }
    var testSizeKbText by remember { mutableStateOf("1024") }
    var portText by remember { mutableStateOf("443") }
    var concurrency by remember { mutableStateOf(24f) }
    var ipInclude by remember { mutableStateOf("") }
    var ipExclude by remember { mutableStateOf("") }
    var showAdvanced by remember { mutableStateOf(false) }

    var showCfDialog by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    var showHelp by remember { mutableStateOf(false) }

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(statusMessage) {
        if (statusMessage != null) {
            snackbarHostState.showSnackbar(statusMessage)
            onDismissStatus()
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            AppDrawerContent(
                onClose = { drawerScope.launch { drawerState.close() } },
                onOpenAbout = { showAbout = true },
                onOpenHelp = { showHelp = true }
            )
        }
    ) {
    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { drawerScope.launch { drawerState.open() } }) {
                        Icon(Icons.Default.Menu, contentDescription = "Open menu")
                    }
                },
                title = { Text("CFClean") },
                actions = {
                    if (selectedTab == 0) {
                        IconButton(
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val text = clipboard.primaryClip
                                    ?.getItemAt(0)
                                    ?.coerceToText(context)
                                    ?.toString()
                                    .orEmpty()
                                if (text.isBlank()) {
                                    Toast.makeText(context, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                                } else {
                                    val added = ProxyState.importText(context, text)
                                    Toast.makeText(
                                        context,
                                        if (added > 0) "Added $added config(s) from clipboard" else "No supported config in clipboard",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        ) {
                            Icon(Icons.Default.Add, contentDescription = "Add from clipboard")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            TabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { pagerScope.launch { pagerState.animateScrollToPage(0) } },
                    text = { Text("Proxy", maxLines = 1) }
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { pagerScope.launch { pagerState.animateScrollToPage(1) } },
                    text = { Text("Scan (${liveResults.size})", maxLines = 1) }
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { pagerScope.launch { pagerState.animateScrollToPage(2) } },
                    text = { Text("Saved (${savedResults.size})", maxLines = 1) }
                )
                Tab(
                    selected = selectedTab == 3,
                    onClick = { pagerScope.launch { pagerState.animateScrollToPage(3) } },
                    text = { Text("GeoIP", maxLines = 1) }
                )
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) { page ->
                when (page) {
                    0 -> ProxyListTab()
                    1 -> ScannerTab(
                        isScanning = isScanning,
                        progress = progress,
                        scanStats = scanStats,
                        liveResults = liveResults,
                        ipMode = ipMode,
                        onIpModeChange = { ipMode = it },
                        scanStrategy = scanStrategy,
                        onScanStrategyChange = { scanStrategy = it },
                        enablePing = enablePing,
                        onEnablePingChange = { enablePing = it },
                        enableJitter = enableJitter,
                        onEnableJitterChange = { enableJitter = it },
                        enableUpload = enableUpload,
                        onEnableUploadChange = { enableUpload = it },
                        enableDownload = enableDownload,
                        onEnableDownloadChange = { enableDownload = it },
                        maxIpText = maxIpText,
                        onMaxIpChange = { maxIpText = it },
                        maxPingText = maxPingText,
                        onMaxPingChange = { maxPingText = it },
                        maxJitterText = maxJitterText,
                        onMaxJitterChange = { maxJitterText = it },
                        maxLatencyText = maxLatencyText,
                        onMaxLatencyChange = { maxLatencyText = it },
                        minUploadText = minUploadText,
                        onMinUploadChange = { minUploadText = it },
                        minDownloadText = minDownloadText,
                        onMinDownloadChange = { minDownloadText = it },
                        testSizeKbText = testSizeKbText,
                        onTestSizeKbChange = { testSizeKbText = it },
                        portText = portText,
                        onPortChange = { portText = it },
                        concurrency = concurrency,
                        onConcurrencyChange = { concurrency = it },
                        ipInclude = ipInclude,
                        onIpIncludeChange = { ipInclude = it },
                        ipExclude = ipExclude,
                        onIpExcludeChange = { ipExclude = it },
                        showAdvanced = showAdvanced,
                        onToggleAdvanced = { showAdvanced = !showAdvanced },
                        onApplyAverages = { ping, jitter, latency, upload, download ->
                            onUpdateSearchDefaults(ping, jitter, latency, upload, download, "scan")
                        },
                        onStartScan = {
                            val config = ScanConfig(
                                maxIp = (maxIpText.toIntOrNull() ?: 20).coerceIn(1, 500),
                                concurrency = concurrency.roundToInt().coerceIn(1, 128),
                                port = (portText.toIntOrNull() ?: 443).coerceIn(1, 65535),
                                maxPing = (maxPingText.toLongOrNull() ?: 200L).coerceAtLeast(50L),
                                maxJitter = (maxJitterText.toLongOrNull() ?: 100L).coerceAtLeast(10L),
                                maxLatency = (maxLatencyText.toLongOrNull() ?: 500L).coerceAtLeast(100L),
                                minUploadSpeed = (minUploadText.toDoubleOrNull() ?: 0.2).coerceAtLeast(0.0),
                                minDownloadSpeed = (minDownloadText.toDoubleOrNull() ?: 2.0).coerceAtLeast(0.0),
                                testSizeKb = (testSizeKbText.toIntOrNull() ?: 1024).coerceIn(64, 20480),
                                enablePing = enablePing,
                                enableJitter = enableJitter,
                                enableUpload = enableUpload,
                                enableDownload = enableDownload,
                                ipMode = ipMode,
                                scanStrategy = scanStrategy,
                                ipInclude = ipInclude,
                                ipExclude = ipExclude
                            )
                            onStartScan(config)
                        },
                        onStopScan = onStopScan,
                        onCopyIp = onCopyIp
                    )
                    2 -> SavedIpsTab(
                        savedResults = savedResults,
                        isFastTesting = isFastTesting,
                        onFastTest = onFastTest,
                        onApplyAverages = { ping, jitter, latency, upload, download ->
                            onUpdateSearchDefaults(ping, jitter, latency, upload, download, "saved")
                        },
                        onCopyIp = onCopyIp,
                        onCopyAll = onCopyAllSaved,
                        onExportTxt = onExportTxt,
                        onExportCsv = onExportCsv,
                        onShare = onShareSaved,
                        onOpenCfDialog = { showCfDialog = true },
                        onClear = onClearSaved
                    )
                    else -> GeoIPDetectionTab(
                        isActive = selectedTab == 3,
                        serverResults = serverResults,
                        serverAverages = serverAverages,
                        latestServerEntries = latestServerEntries,
                        serverResultsError = serverResultsError,
                        isLoadingServerResults = isLoadingServerResults,
                        suggestedCities = suggestedCities,
                        suggestedOrganizations = suggestedOrganizations,
                        defaultCity = defaultCity,
                        defaultOrganization = defaultOrganization,
                        searchMaxPing = searchMaxPing,
                        searchMaxJitter = searchMaxJitter,
                        searchMaxLatency = searchMaxLatency,
                        searchMinUpload = searchMinUpload,
                        searchMinDownload = searchMinDownload,
                        onRefreshServerResults = onRefreshServerResults,
                        onApplyServerAverages = { ping, jitter, latency, upload, download ->
                            onUpdateSearchDefaults(ping, jitter, latency, upload, download, "server")
                        },
                        onCopyIp = onCopyIp,
                        onOpenProxyDialog = { showProxyDialog = true }
                    )
                }
            }
        }
    }
    }

    if (showProxyDialog) {
        ProxyDeploymentDialog(
            bestIp = serverResults.firstOrNull() ?: savedResults.firstOrNull(),
            onDismiss = { showProxyDialog = false }
        )
    }

    if (showAbout) {
        AboutDialog(onDismiss = { showAbout = false })
    }
    if (showHelp) {
        HelpDialog(onDismiss = { showHelp = false })
    }

    if (showCfDialog) {
        CloudflareUploadDialog(
            ipCount = savedResults.size,
            onDismiss = { showCfDialog = false },
            onConfirm = { email, apiKey, zoneId, subdomain, deleteExisting ->
                showCfDialog = false
                onUploadCloudflare(email, apiKey, zoneId, subdomain, deleteExisting)
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScannerTab(
    isScanning: Boolean,
    progress: ScanProgress,
    scanStats: ScanStats?,
    liveResults: List<IPResult>,
    ipMode: IpScanMode,
    onIpModeChange: (IpScanMode) -> Unit,
    scanStrategy: ScanStrategy,
    onScanStrategyChange: (ScanStrategy) -> Unit,
    enablePing: Boolean,
    onEnablePingChange: (Boolean) -> Unit,
    enableJitter: Boolean,
    onEnableJitterChange: (Boolean) -> Unit,
    enableUpload: Boolean,
    onEnableUploadChange: (Boolean) -> Unit,
    enableDownload: Boolean,
    onEnableDownloadChange: (Boolean) -> Unit,
    maxIpText: String,
    onMaxIpChange: (String) -> Unit,
    maxPingText: String,
    onMaxPingChange: (String) -> Unit,
    maxJitterText: String,
    onMaxJitterChange: (String) -> Unit,
    maxLatencyText: String,
    onMaxLatencyChange: (String) -> Unit,
    minUploadText: String,
    onMinUploadChange: (String) -> Unit,
    minDownloadText: String,
    onMinDownloadChange: (String) -> Unit,
    testSizeKbText: String,
    onTestSizeKbChange: (String) -> Unit,
    portText: String,
    onPortChange: (String) -> Unit,
    concurrency: Float,
    onConcurrencyChange: (Float) -> Unit,
    ipInclude: String,
    onIpIncludeChange: (String) -> Unit,
    ipExclude: String,
    onIpExcludeChange: (String) -> Unit,
    showAdvanced: Boolean,
    onToggleAdvanced: () -> Unit,
    onApplyAverages: (String, String, String, String, String) -> Unit,
    onStartScan: () -> Unit,
    onStopScan: () -> Unit,
    onCopyIp: (String) -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("IP Version", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IpScanMode.values().forEach { mode ->
                            FilterChip(
                                selected = ipMode == mode,
                                onClick = { if (!isScanning) onIpModeChange(mode) },
                                label = { Text(mode.label, maxLines = 1, softWrap = false) },
                                enabled = !isScanning,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    Divider()

                    Text(
                        "Scan Strategy",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ScanStrategy.values().forEach { mode ->
                            FilterChip(
                                selected = scanStrategy == mode,
                                onClick = { if (!isScanning) onScanStrategyChange(mode) },
                                label = { Text(mode.shortLabel, maxLines = 1, softWrap = false) },
                                enabled = !isScanning,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    TextButton(
                        onClick = onToggleAdvanced,
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (showAdvanced) "Hide Thresholds & Advanced" else "Thresholds & Advanced")
                    }

                    AnimatedVisibility(visible = showAdvanced) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Divider()

                            Text(
                                "Scan Pipeline Steps (Choose Features)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )

                            FeatureToggleRow(
                                title = "1. Ping (Concurrent)",
                                subtitle = "TCP handshake RTT on port ${portText.ifBlank { "443" }}",
                                checked = enablePing,
                                enabled = !isScanning,
                                onCheckedChange = onEnablePingChange
                            )
                            FeatureToggleRow(
                                title = "2. Jitter & Latency (Concurrent)",
                                subtitle = "4x HTTPS probes to speed.cloudflare.com",
                                checked = enableJitter,
                                enabled = !isScanning,
                                onCheckedChange = onEnableJitterChange
                            )
                            FeatureToggleRow(
                                title = "3. Upload Speed (Sequential)",
                                subtitle = "Single-connection upload test (no concurrency)",
                                checked = enableUpload,
                                enabled = !isScanning,
                                onCheckedChange = onEnableUploadChange
                            )
                            FeatureToggleRow(
                                title = "4. Download Speed (Sequential)",
                                subtitle = "Single-connection download test (no concurrency)",
                                checked = enableDownload,
                                enabled = !isScanning,
                                onCheckedChange = onEnableDownloadChange
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = maxIpText,
                                    onValueChange = onMaxIpChange,
                                    label = { Text("Valid IPs Target") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    enabled = !isScanning
                                )
                                OutlinedTextField(
                                    value = maxPingText,
                                    onValueChange = onMaxPingChange,
                                    label = { Text("Max Ping (ms)") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    enabled = !isScanning && enablePing
                                )
                            }

                            Text(
                                "Ping/Jitter Concurrency: ${concurrency.roundToInt()} workers",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Slider(
                                value = concurrency,
                                onValueChange = onConcurrencyChange,
                                valueRange = 4f..64f,
                                steps = 14,
                                enabled = !isScanning
                            )

                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = maxJitterText,
                                    onValueChange = onMaxJitterChange,
                                    label = { Text("Max Jitter (ms)") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    enabled = !isScanning && enableJitter
                                )
                                OutlinedTextField(
                                    value = maxLatencyText,
                                    onValueChange = onMaxLatencyChange,
                                    label = { Text("Max Latency (ms)") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    enabled = !isScanning && enableJitter
                                )
                            }

                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = minUploadText,
                                    onValueChange = onMinUploadChange,
                                    label = { Text("Min Upload (Mbps)") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    enabled = !isScanning && enableUpload
                                )
                                OutlinedTextField(
                                    value = minDownloadText,
                                    onValueChange = onMinDownloadChange,
                                    label = { Text("Min Download (Mbps)") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    enabled = !isScanning && enableDownload
                                )
                            }

                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = testSizeKbText,
                                    onValueChange = onTestSizeKbChange,
                                    label = { Text("Test Size (KB)") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    enabled = !isScanning
                                )
                                OutlinedTextField(
                                    value = portText,
                                    onValueChange = onPortChange,
                                    label = { Text("Port") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    enabled = !isScanning
                                )
                            }

                            OutlinedTextField(
                                value = ipInclude,
                                onValueChange = onIpIncludeChange,
                                label = { Text("Include Prefixes (e.g. 104.16, 172.67)") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                enabled = !isScanning
                            )
                            OutlinedTextField(
                                value = ipExclude,
                                onValueChange = onIpExcludeChange,
                                label = { Text("Exclude Prefixes (e.g. 198.41)") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                enabled = !isScanning
                            )
                        }
                    }
                }
            }
        }

        item {
            val anyEnabled = enablePing || enableJitter || enableUpload || enableDownload
            Button(
                onClick = { if (isScanning) onStopScan() else onStartScan() },
                modifier = Modifier.fillMaxWidth(),
                enabled = isScanning || anyEnabled,
                colors = if (isScanning) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                }
            ) {
                Icon(
                    imageVector = if (isScanning) Icons.Default.Delete else Icons.Default.PlayArrow,
                    contentDescription = null
                )
                Spacer(Modifier.width(8.dp))
                Text(if (isScanning) "Stop Scan" else "Start Scan")
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = when (progress.phase) {
                                ScanPhase.IDLE -> "Idle"
                                ScanPhase.PING_AND_JITTER -> "Phase: Ping & Jitter (Concurrent)"
                                ScanPhase.UPLOAD_SPEED -> "Phase: Upload Speed (Sequential)"
                                ScanPhase.DOWNLOAD_SPEED -> "Phase: Download Speed (Sequential)"
                                ScanPhase.DONE -> "Completed"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "Valid: ${progress.validCount}/${progress.targetValidCount}",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                    if (isScanning) {
                        val fraction = if (progress.targetValidCount > 0) {
                            (progress.validCount.toFloat() / progress.targetValidCount.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        if (fraction > 0f) {
                            LinearProgressIndicator(progress = fraction, modifier = Modifier.fillMaxWidth())
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                    Text(
                        text = "${progress.statusText} (Tested ${progress.testedCount}/${progress.totalCandidates})",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        // Statistics Report
        if (scanStats != null && liveResults.isNotEmpty()) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            val jitters = liveResults.map { it.jitter.toDouble() }.filter { it > 0 }
                            val latencies = liveResults.map { it.latency.toDouble() }.filter { it > 0 }
                            val avgJitter = if (jitters.isNotEmpty()) jitters.average().toLong() else 100L
                            val avgLatency = if (latencies.isNotEmpty()) latencies.average().toLong() else 500L
                            onApplyAverages(
                                scanStats.avgPing.toInt().coerceAtLeast(1).toString(),
                                avgJitter.coerceAtLeast(1L).toString(),
                                avgLatency.coerceAtLeast(1L).toString(),
                                String.format(Locale.US, "%.2f", scanStats.avgUpload),
                                String.format(Locale.US, "%.2f", scanStats.avgDownload)
                            )
                        }
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Scan Statistics Report", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                "Tap to apply avg",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatBox(title = "Avg Ping", value = "${scanStats.avgPing.toInt()} ms")
                            StatBox(title = "Max Ping", value = "${scanStats.maxPing} ms")
                            StatBox(title = "Min Ping", value = "${scanStats.minPing} ms")
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatBox(title = "Avg Upload", value = "${String.format(Locale.US, "%.2f", scanStats.avgUpload)} Mbps")
                            StatBox(title = "Max Upload", value = "${String.format(Locale.US, "%.2f", scanStats.maxUpload)} Mbps")
                            StatBox(title = "Min Upload", value = "${String.format(Locale.US, "%.2f", scanStats.minUpload)} Mbps")
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatBox(title = "Avg Download", value = "${String.format(Locale.US, "%.2f", scanStats.avgDownload)} Mbps")
                            StatBox(title = "Max Download", value = "${String.format(Locale.US, "%.2f", scanStats.maxDownload)} Mbps")
                            StatBox(title = "Min Download", value = "${String.format(Locale.US, "%.2f", scanStats.minDownload)} Mbps")
                        }
                    }
                }
            }
        }

        items(liveResults, key = { it.ip }) { res ->
            IpResultCard(res = res, onCopy = { onCopyIp(res.ip) })
        }
    }
}

@Composable
private fun RowScope.StatBox(title: String, value: String) {
    Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun FeatureToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
private fun SavedIpsTab(
    savedResults: List<IPResult>,
    isFastTesting: Boolean,
    onFastTest: () -> Unit,
    onApplyAverages: (String, String, String, String, String) -> Unit,
    onCopyIp: (String) -> Unit,
    onCopyAll: () -> Unit,
    onExportTxt: () -> Unit,
    onExportCsv: () -> Unit,
    onShare: () -> Unit,
    onOpenCfDialog: () -> Unit,
    onClear: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        val savedStats = remember(savedResults) {
            if (savedResults.isNotEmpty()) calculateStats(savedResults) else null
        }

        if (savedStats != null) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        val jitters = savedResults.map { it.jitter.toDouble() }.filter { it > 0 }
                        val latencies = savedResults.map { it.latency.toDouble() }.filter { it > 0 }
                        val avgJitter = if (jitters.isNotEmpty()) jitters.average().toLong() else 100L
                        val avgLatency = if (latencies.isNotEmpty()) latencies.average().toLong() else 500L
                        onApplyAverages(
                            savedStats.avgPing.toInt().coerceAtLeast(1).toString(),
                            avgJitter.coerceAtLeast(1L).toString(),
                            avgLatency.coerceAtLeast(1L).toString(),
                            String.format(Locale.US, "%.2f", savedStats.avgUpload),
                            String.format(Locale.US, "%.2f", savedStats.avgDownload)
                        )
                    }
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("All-Time Statistics", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "Tap to apply avg to scan & search",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatBox(title = "Avg Ping", value = "${savedStats.avgPing.toInt()} ms")
                        StatBox(title = "Max Ping", value = "${savedStats.maxPing} ms")
                        StatBox(title = "Avg Upload", value = "${String.format(Locale.US, "%.2f", savedStats.avgUpload)} Mbps")
                        StatBox(title = "Max Upload", value = "${String.format(Locale.US, "%.2f", savedStats.maxUpload)} Mbps")
                        StatBox(title = "Avg Download", value = "${String.format(Locale.US, "%.2f", savedStats.avgDownload)} Mbps")
                        StatBox(title = "Max Download", value = "${String.format(Locale.US, "%.2f", savedStats.maxDownload)} Mbps")
                    }
                }
            }
        }

        FilledTonalButton(
            onClick = onFastTest,
            enabled = savedResults.isNotEmpty() && !isFastTesting,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (isFastTesting) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("Fast Testing Saved IPs...")
            } else {
                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Fast Test Saved IPs (refresh last results)")
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onCopyAll,
                enabled = savedResults.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Copy All")
            }
            OutlinedButton(
                onClick = onShare,
                enabled = savedResults.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Share")
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onExportTxt,
                enabled = savedResults.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) {
                Text("Save TXT")
            }
            OutlinedButton(
                onClick = onExportCsv,
                enabled = savedResults.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) {
                Text("Save CSV")
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
                onClick = onOpenCfDialog,
                enabled = savedResults.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) {
                Text("Upload to Cloudflare DNS")
            }
            TextButton(
                onClick = onClear,
                enabled = savedResults.isNotEmpty()
            ) {
                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("Clear")
            }
        }

        if (savedResults.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "No valid IPs saved yet. Run a scan to automatically save clean Cloudflare IPs.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(savedResults, key = { it.ip }) { res ->
                    IpResultCard(res = res, onCopy = { onCopyIp(res.ip) })
                }
            }
        }
    }
}

// Fourth Tab - pre-aggregated GeoIP Best Results
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GeoIPDetectionTab(
    isActive: Boolean,
    serverResults: List<IPResult>,
    serverAverages: com.example.cfclean.engine.CloudflareDataReporter.ServerAverages?,
    latestServerEntries: List<com.example.cfclean.engine.CloudflareDataReporter.ServerIpEntry>,
    serverResultsError: String?,
    isLoadingServerResults: Boolean,
    suggestedCities: List<String>,
    suggestedOrganizations: List<String>,
    defaultCity: String,
    defaultOrganization: String,
    searchMaxPing: String,
    searchMaxJitter: String,
    searchMaxLatency: String,
    searchMinUpload: String,
    searchMinDownload: String,
    onRefreshServerResults: (String, String, com.example.cfclean.engine.CloudflareDataReporter.StatPeriod) -> Unit,
    onApplyServerAverages: (String, String, String, String, String) -> Unit,
    onCopyIp: (String) -> Unit,
    onOpenProxyDialog: () -> Unit
) {
    var selectedRegion by remember { mutableStateOf(defaultCity) }
    var selectedOrganization by remember { mutableStateOf(defaultOrganization) }
    var selectedPeriod by remember { mutableStateOf(com.example.cfclean.engine.CloudflareDataReporter.StatPeriod.TOTAL) }
    var periodMenuExpanded by remember { mutableStateOf(false) }
    var maxPingFilterText by remember(searchMaxPing) { mutableStateOf(searchMaxPing) }
    var maxJitterFilterText by remember(searchMaxJitter) { mutableStateOf(searchMaxJitter) }
    var maxLatencyFilterText by remember(searchMaxLatency) { mutableStateOf(searchMaxLatency) }
    var minUploadFilterText by remember(searchMinUpload) { mutableStateOf(searchMinUpload) }
    var minDownloadFilterText by remember(searchMinDownload) { mutableStateOf(searchMinDownload) }
    var sortByPing by remember { mutableStateOf(true) }

    LaunchedEffect(isActive, defaultCity, defaultOrganization) {
        if (isActive) {
            selectedRegion = defaultCity
            selectedOrganization = defaultOrganization
            onRefreshServerResults(defaultCity, defaultOrganization, selectedPeriod)
        }
    }

    // Suggestions from the Worker (top 5 by usage, then alphabetic) plus any
    // values present in the server results so the list is never empty.
    val localCities = serverResults
        .map { it.city }
        .filter { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
        .distinct()
        .sorted()
    val localOrganizations = serverResults
        .map { it.isp }
        .filter { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
        .distinct()
        .sorted()

    val regionOptions = (suggestedCities + localCities + listOf(defaultCity))
        .filter { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
        .distinct()
    val organizationOptions = (suggestedOrganizations + localOrganizations + listOf(defaultOrganization))
        .filter { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
        .distinct()

    val entriesByIp = latestServerEntries.associateBy { it.result.ip }
    // The Worker already filters and ranks the chosen period/city/org in Fetch DB.
    // UI thresholds remain a final view filter on those pre-aggregated values.
    val pingLimit = maxPingFilterText.toLongOrNull()
    val jitterLimit = maxJitterFilterText.toLongOrNull()
    val latencyLimit = maxLatencyFilterText.toLongOrNull()
    val uploadLimit = minUploadFilterText.toDoubleOrNull()
    val downloadLimit = minDownloadFilterText.toDoubleOrNull()
    val filteredResults = serverResults.filter { ip ->
        val pingMatch = pingLimit == null || ip.ping <= 0 || ip.ping <= pingLimit
        val jitterMatch = jitterLimit == null || ip.jitter <= 0 || ip.jitter <= jitterLimit
        val latencyMatch = latencyLimit == null || ip.latency <= 0 || ip.latency <= latencyLimit
        val uploadMatch = uploadLimit == null || ip.uploadSpeed <= 0 || ip.uploadSpeed >= uploadLimit
        val downloadMatch = downloadLimit == null || ip.downloadSpeed <= 0 || ip.downloadSpeed >= downloadLimit
        pingMatch && jitterMatch && latencyMatch && uploadMatch && downloadMatch
    }.sortedBy {
        if (sortByPing) it.ping.toDouble() else -it.downloadSpeed
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("GeoIP Best Results Analysis", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }

        item {
            Text(
                text = "Filter by region, organization, and performance thresholds to find the best IPs from server reports.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ExposedDropdownMenuBox(
                        expanded = periodMenuExpanded,
                        onExpandedChange = { periodMenuExpanded = !periodMenuExpanded }
                    ) {
                        OutlinedTextField(
                            value = selectedPeriod.label,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Averages period") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = periodMenuExpanded) },
                            modifier = Modifier.menuAnchor().fillMaxWidth()
                        )
                        ExposedDropdownMenu(
                            expanded = periodMenuExpanded,
                            onDismissRequest = { periodMenuExpanded = false }
                        ) {
                            com.example.cfclean.engine.CloudflareDataReporter.StatPeriod.values().forEach { period ->
                                DropdownMenuItem(
                                    text = { Text(period.label) },
                                    onClick = {
                                        selectedPeriod = period
                                        periodMenuExpanded = false
                                        onRefreshServerResults(selectedRegion, selectedOrganization, period)
                                    }
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SuggestionDropdown(
                            label = "Region / City",
                            value = selectedRegion.ifBlank { "Any" },
                            options = regionOptions,
                            modifier = Modifier.weight(1f),
                            onValueChange = {
                                selectedRegion = it
                                onRefreshServerResults(it, selectedOrganization, selectedPeriod)
                            }
                        )
                        SuggestionDropdown(
                            label = "Organization / ISP",
                            value = selectedOrganization.ifBlank { "Any" },
                            options = organizationOptions,
                            modifier = Modifier.weight(1f),
                            onValueChange = {
                                selectedOrganization = it
                                onRefreshServerResults(selectedRegion, it, selectedPeriod)
                            }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = maxPingFilterText,
                            onValueChange = { maxPingFilterText = it },
                            label = { Text("Max Ping") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = maxJitterFilterText,
                            onValueChange = { maxJitterFilterText = it },
                            label = { Text("Max Jitter") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = maxLatencyFilterText,
                            onValueChange = { maxLatencyFilterText = it },
                            label = { Text("Max Latency") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = minUploadFilterText,
                            onValueChange = { minUploadFilterText = it },
                            label = { Text("Min Upload") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = minDownloadFilterText,
                            onValueChange = { minDownloadFilterText = it },
                            label = { Text("Min Download") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clickable { sortByPing = true },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = sortByPing,
                                onClick = { sortByPing = true }
                            )
                            Text("Sort by Ping", style = MaterialTheme.typography.bodySmall)
                        }
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clickable { sortByPing = false },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = !sortByPing,
                                onClick = { sortByPing = false }
                            )
                            Text("Sort by Download", style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    Button(
                        onClick = onOpenProxyDialog,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("⚡ Deploy BPB Proxy & Create VLESS Config")
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = { onRefreshServerResults(selectedRegion, selectedOrganization, selectedPeriod) },
                            enabled = !isLoadingServerResults
                        ) {
                            Text(if (isLoadingServerResults) "Fetching..." else "Refresh Server")
                        }
                        if (serverAverages != null && serverAverages.avgPing > 0) {
                            TextButton(
                                onClick = {
                                    onApplyServerAverages(
                                        serverAverages.avgPing.coerceAtLeast(1L).toString(),
                                        serverAverages.avgJitter.coerceAtLeast(1L).toString(),
                                        serverAverages.avgLatency.coerceAtLeast(1L).toString(),
                                        String.format(Locale.US, "%.2f", serverAverages.avgUpload),
                                        String.format(Locale.US, "%.2f", serverAverages.avgDownload)
                                    )
                                }
                            ) {
                                Text("Load Server Avg")
                            }
                        }
                        TextButton(onClick = {
                            selectedRegion = defaultCity
                            selectedOrganization = defaultOrganization
                            maxPingFilterText = searchMaxPing
                            maxJitterFilterText = searchMaxJitter
                            maxLatencyFilterText = searchMaxLatency
                            minUploadFilterText = searchMinUpload
                            minDownloadFilterText = searchMinDownload
                            onRefreshServerResults(defaultCity, defaultOrganization, selectedPeriod)
                        }) {
                            Text("Reset Filters")
                        }
                    }
                }
            }
        }

        if (serverResultsError != null) {
            item {
                Text(
                    text = "Server fetch warning: $serverResultsError",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (isLoadingServerResults) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                }
                Text(
                    text = "Showing ${filteredResults.size} of ${serverResults.size} server IP(s)",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        if (filteredResults.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val emptyMsg = when {
                        isLoadingServerResults -> "Loading results from Cloudflare server..."
                        serverResults.isEmpty() -> "No server results yet. Complete a scan or tap Refresh Server."
                        else -> "No IPs match your current filter thresholds. Try Reset Filters or widen limits."
                    }
                    Text(
                        emptyMsg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(filteredResults.size) { idx ->
                val res = filteredResults[idx]
                val entryByIp = entriesByIp[res.ip]
                GeoIPResultCard(
                    res = res,
                    cityStats = entryByIp?.cityStats,
                    orgStats = entryByIp?.orgStats,
                    onCopy = { onCopyIp(res.ip) }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SuggestionDropdown(
    label: String,
    value: String,
    options: List<String>,
    modifier: Modifier = Modifier,
    onValueChange: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded },
        modifier = modifier
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            readOnly = true,
            singleLine = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .menuAnchor()
                .fillMaxWidth()
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                text = { Text("Any") },
                onClick = {
                    onValueChange("")
                    expanded = false
                }
            )
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option) },
                    onClick = {
                        onValueChange(option)
                        expanded = false
                    }
                )
            }
            if (options.isEmpty()) {
                DropdownMenuItem(
                    text = {
                        Text(
                            "No options available yet",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    onClick = {},
                    enabled = false
                )
            }
        }
    }
}

@Composable
private fun GeoIPResultCard(
    res: IPResult,
    cityStats: com.example.cfclean.engine.CloudflareDataReporter.CategoryStat?,
    orgStats: com.example.cfclean.engine.CloudflareDataReporter.CategoryStat?,
    onCopy: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(res.ip, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                cityStats?.let { stat ->
                    Text("By City • ${stat.key} (n=${stat.recordCount})", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelMedium)
                    Text(
                        "Ping ${stat.ping}ms • Jitter ${stat.jitter}ms • Lat ${stat.latency}ms • Up ${stat.uploadSpeed} • Down ${stat.downloadSpeed} Mbps",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                orgStats?.let { stat ->
                    Text("By Organization • ${stat.key} (n=${stat.recordCount})", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelMedium)
                    Text(
                        "Ping ${stat.ping}ms • Jitter ${stat.jitter}ms • Lat ${stat.latency}ms • Up ${stat.uploadSpeed} • Down ${stat.downloadSpeed} Mbps",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (cityStats == null && orgStats == null) {
                    Text("No category-specific averages for the selected filters.", style = MaterialTheme.typography.bodySmall)
                }
            }
            TextButton(onClick = onCopy) {
                Text("Copy")
            }
        }
    }
}

@Composable
private fun IpResultCard(res: IPResult, onCopy: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(res.ip, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    "Ping: ${if (res.ping >= 0) "${res.ping}ms" else "-"} | " +
                        "Jitter: ${if (res.jitter >= 0) "${res.jitter}ms" else "-"} | " +
                        "Lat: ${if (res.latency >= 0) "${res.latency}ms" else "-"}",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "Upload: ${res.uploadSpeed} Mbps | Download: ${res.downloadSpeed} Mbps",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            TextButton(onClick = onCopy) {
                Text("Copy")
            }
        }
    }
}

@Composable
private fun CloudflareUploadDialog(
    ipCount: Int,
    onDismiss: () -> Unit,
    onConfirm: (email: String, apiKey: String, zoneId: String, subdomain: String, deleteExisting: Boolean) -> Unit
) {
    var email by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var zoneId by remember { mutableStateOf("") }
    var subdomain by remember { mutableStateOf("") }
    var deleteExisting by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Upload $ipCount Clean IP(s) to Cloudflare") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("Cloudflare Email") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("Global API Key") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = zoneId,
                    onValueChange = { zoneId = it },
                    label = { Text("Zone ID") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = subdomain,
                    onValueChange = { subdomain = it },
                    label = { Text("Subdomain (e.g. cf.example.com)") },
                    singleLine = true
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = deleteExisting, onCheckedChange = { deleteExisting = it })
                    Text("Delete existing A/AAAA records first", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(email, apiKey, zoneId, subdomain, deleteExisting) },
                enabled = email.isNotBlank() && apiKey.isNotBlank() && zoneId.isNotBlank() && subdomain.isNotBlank()
            ) {
                Text("Upload")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
