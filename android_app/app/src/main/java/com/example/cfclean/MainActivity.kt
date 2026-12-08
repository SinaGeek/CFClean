package com.example.cfclean

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import com.example.cfclean.data.IPRepository
import com.example.cfclean.engine.IPScanner
import com.example.cfclean.engine.IPResult
import com.example.cfclean.engine.ScanConfig
import com.example.cfclean.ui.MainScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            var isScanning by remember { mutableStateOf(false) }
            var progressText by remember { mutableStateOf("Ready to scan") }
            var results by remember { mutableStateOf<List<IPResult>>(emptyList()) }
            
            MainScreen(
                onStartScan = { config, scanIPv6 ->
                    startScanning(
                        config = config,
                        scanIPv6 = scanIPv6,
                        onStatusChange = { scanning, progress, resultList ->
                            isScanning = scanning
                            progressText = progress
                            results = resultList
                        }
                    )
                },
                isScanning = isScanning,
                progressText = progressText,
                results = results
            )
        }
    }

    private fun startScanning(
        config: ScanConfig,
        scanIPv6: Boolean,
        onStatusChange: (Boolean, String, List<IPResult>) -> Unit
    ) {
        lifecycleScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) {
                onStatusChange(true, "Loading IP ranges...", emptyList())
            }
            
            val rawList = if (scanIPv6) {
                IPRepository.loadIPv6(applicationContext)
            } else {
                IPRepository.loadIPv4(applicationContext)
            }
            
            val expandedIPs = IPRepository.expandCIDRList(rawList, maxExpand = 200)
            
            withContext(Dispatchers.Main) {
                onStatusChange(true, "Expanded ${expandedIPs.size} IPs. Starting tests...", emptyList())
            }
            
            val scanner = IPScanner(config) { status, current, total ->
                lifecycleScope.launch(Dispatchers.Main) {
                    onStatusChange(true, "[$current/$total] $status", emptyList())
                }
            }
            
            val validIPs = scanner.scanIPs(expandedIPs)
            
            withContext(Dispatchers.Main) {
                onStatusChange(false, "Scan completed! Found ${validIPs.size} valid IPs.", validIPs)
            }
        }
    }
}
