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
    
    private var isScanning by mutableStateOf(false)
    private var progressText by mutableStateOf("Ready to scan")
    private var results = mutableStateListOf<IPResult>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MainScreen(
                onStartScan = { config, scanIPv6 ->
                    startScanning(config, scanIPv6)
                },
                isScanning = isScanning,
                progressText = progressText,
                results = results
            )
        }
    }

    private fun startScanning(config: ScanConfig, scanIPv6: Boolean) {
        if (isScanning) return
        isScanning = true
        results.clear()
        
        lifecycleScope.launch(Dispatchers.IO) {
            val rawList = if (scanIPv6) {
                IPRepository.loadIPv6(applicationContext)
            } else {
                IPRepository.loadIPv4(applicationContext)
            }
            
            val expandedIPs = IPRepository.expandCIDRList(rawList, maxExpand = 200)
            
            withContext(Dispatchers.Main) {
                progressText = "Expanded ${expandedIPs.size} IPs. Starting tests..."
            }
            
            val scanner = IPScanner(config) { status, current, total ->
                lifecycleScope.launch(Dispatchers.Main) {
                    progressText = "[$current/$total] $status"
                }
            }
            
            val validIPs = scanner.scanIPs(expandedIPs)
            
            withContext(Dispatchers.Main) {
                results.addAll(validIPs)
                isScanning = false
                progressText = "Scan completed! Found ${validIPs.size} valid IPs."
            }
        }
    }
}
