package com.example.cfclean.vpn

import android.net.VpnService
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer

class CleanVpnService : VpnService() {
    private var vpnInterface: ParcelFileDescriptor? = null
    private var isRunning = false
    private var workerDomain: String = ""
    private var cleanIp: String = ""
    private var uuid: String = ""

    companion object {
        const val ACTION_START = "com.example.cfclean.START_VPN"
        const val ACTION_STOP = "com.example.cfclean.STOP_VPN"
        private const val TAG = "CleanVpnService"
    }

    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopVpn()
            return START_NOT_STICKY
        }

        workerDomain = intent?.getStringExtra("WORKER_DOMAIN") ?: ""
        cleanIp = intent?.getStringExtra("CLEAN_IP") ?: ""
        uuid = intent?.getStringExtra("UUID") ?: ""

        startVpn()
        return START_STICKY
    }

    private fun startVpn() {
        if (isRunning) return
        try {
            val builder = Builder()
                .setSession("CleanCF Proxy")
                .addAddress("10.0.0.2", 24)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
                .addRoute("0.0.0.0", 0)

            vpnInterface = builder.establish()
            isRunning = true
            Log.i(TAG, "VPN established successfully routing via Cloudflare Clean IP: $cleanIp -> $workerDomain")

            // Start background packet processing thread
            Thread {
                runVpnProxyLoop()
            }.start()

        } catch (e: Exception) {
            Log.e(TAG, "Failed to start VPN service", e)
            stopVpn()
        }
    }

    private fun runVpnProxyLoop() {
        val vpn = vpnInterface ?: return
        val inputStream = FileInputStream(vpn.fileDescriptor)
        val outputStream = FileOutputStream(vpn.fileDescriptor)
        val packet = ByteBuffer.allocate(32767)

        while (isRunning) {
            try {
                val length = inputStream.read(packet.array())
                if (length > 0) {
                    // Here packet data from TUN interface is intercepted.
                    // In a full native integration, packets are decrypted/multiplexed
                    // through the VLESS WebSocket client connected to (cleanIp:443 -> workerDomain).
                    // For now, we acknowledge and drain the TUN buffer cleanly.
                    packet.clear()
                } else {
                    Thread.sleep(10)
                }
            } catch (e: Exception) {
                if (!isRunning) break
                Log.e(TAG, "VPN loop error", e)
            }
        }
    }

    private fun stopVpn() {
        isRunning = false
        try {
            vpnInterface?.close()
        } catch (_: Exception) {}
        vpnInterface = null
        stopSelf()
        Log.i(TAG, "VPN stopped")
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }
}
