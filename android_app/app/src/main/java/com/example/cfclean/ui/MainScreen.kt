package com.example.cfclean.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.cfclean.engine.IPResult
import com.example.cfclean.engine.ScanConfig

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    onStartScan: (ScanConfig, Boolean) -> Unit,
    isScanning: Boolean,
    progressText: String,
    results: List<IPResult>
) {
    var maxIp by remember { mutableStateOf("50") }
    var maxPing by remember { mutableStateOf("500") }
    var maxJitter by remember { mutableStateOf("100") }
    var minDownload by remember { mutableStateOf("3.0") }
    var minUpload by remember { mutableStateOf("0.2") }
    
    var enablePing by remember { mutableStateOf(true) }
    var enableLatency by remember { mutableStateOf(true) }
    var enableUpload by remember { mutableStateOf(true) }
    var enableDownload by remember { mutableStateOf(true) }
    var scanIPv6 by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Cloudflare Clean IP Scanner") })
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Configuration parameters
            Text("Scan Features Selection", style = MaterialTheme.typography.titleMedium)
            
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = enablePing, onCheckedChange = { enablePing = it })
                    Text("Ping")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = enableLatency, onCheckedChange = { enableLatency = it })
                    Text("Latency/Jitter")
                }
            }
            
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = enableUpload, onCheckedChange = { enableUpload = it })
                    Text("Upload Test")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = enableDownload, onCheckedChange = { enableDownload = it })
                    Text("Download Test")
                }
            }
            
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = scanIPv6, onCheckedChange = { scanIPv6 = it })
                Text("Scan IPv6 (instead of IPv4)")
            }

            Divider()
            
            Text(progressText, style = MaterialTheme.typography.bodyMedium)
            
            Button(
                onClick = {
                    val config = ScanConfig(
                        maxPing = maxPing.toLongOrNull() ?: 500L,
                        maxJitter = maxJitter.toLongOrNull() ?: 100L,
                        minDownloadSpeed = minDownload.toDoubleOrNull() ?: 3.0,
                        minUploadSpeed = minUpload.toDoubleOrNull() ?: 0.2,
                        enablePing = enablePing,
                        enableLatency = enableLatency,
                        enableUpload = enableUpload,
                        enableDownload = enableDownload
                    )
                    onStartScan(config, scanIPv6)
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = !isScanning
            ) {
                Text(if (isScanning) "Scanning..." else "Start Scan")
            }
            
            Spacer(modifier = Modifier.height(8.dp))
            Text("Valid IPs Found (${results.size}):", style = MaterialTheme.typography.titleMedium)
            
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(results) { res ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        elevation = CardDefaults.cardElevation(2.dp)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("IP: ${res.ip}", style = MaterialTheme.typography.bodyLarge)
                            Text("Ping: ${res.ping}ms | Jitter: ${res.jitter}ms | Latency: ${res.latency}ms")
                            Text("Upload: ${res.uploadSpeed} Mbps | Download: ${res.downloadSpeed} Mbps")
                        }
                    }
                }
            }
        }
    }
}
