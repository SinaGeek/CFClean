package com.example.cfclean.vpn

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import com.example.cfclean.data.ProxyNode
import com.example.cfclean.data.ProxyProtocol
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer

class CleanVpnService : VpnService() {
    private var vpnInterface: ParcelFileDescriptor? = null
    @Volatile
    private var isRunning = false
    private var packetHandler: TunPacketHandler? = null
    private var tunOutput: FileOutputStream? = null
    private val tunWriteLock = Any()

    companion object {
        const val ACTION_START = "com.example.cfclean.START_VPN"
        const val ACTION_STOP = "com.example.cfclean.STOP_VPN"
        const val ACTION_STATUS = "com.example.cfclean.VPN_STATUS"
        const val EXTRA_STATUS = "status" // "connecting", "connected", "disconnected", "error"
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_PING = "ping"
        private const val TAG = "CleanVpnService"
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopVpn()
            return START_NOT_STICKY
        }

        val id = intent?.getStringExtra("NODE_ID") ?: ""
        val protocolName = intent?.getStringExtra("PROTOCOL") ?: "VLESS"
        val name = intent?.getStringExtra("NAME") ?: "Proxy"
        val server = intent?.getStringExtra("SERVER") ?: ""
        val port = intent?.getIntExtra("PORT", 443) ?: 443
        val rawUri = intent?.getStringExtra("RAW_URI") ?: ""
        val uuidOrPassword = intent?.getStringExtra("UUID_OR_PASSWORD") ?: ""
        val sni = intent?.getStringExtra("SNI") ?: server
        val path = intent?.getStringExtra("PATH") ?: "/"
        val transport = intent?.getStringExtra("TRANSPORT") ?: "tcp"
        val security = intent?.getStringExtra("SECURITY") ?: "none"
        val hostHeader = intent?.getStringExtra("HOST_HEADER") ?: ""
        val flow = intent?.getStringExtra("FLOW") ?: ""
        val alpn = intent?.getStringExtra("ALPN") ?: ""
        val allowInsecure = intent?.getBooleanExtra("ALLOW_INSECURE", false) ?: false

        if (server.isBlank()) {
            broadcastStatus("error", "Invalid server address", -1L)
            stopSelf()
            return START_NOT_STICKY
        }

        val protocol = try {
            ProxyProtocol.valueOf(protocolName)
        } catch (_: Exception) {
            ProxyProtocol.VLESS
        }

        val node = ProxyNode(
            id = id,
            protocol = protocol,
            name = name,
            server = server,
            port = port,
            rawUri = rawUri,
            uuidOrPassword = uuidOrPassword,
            sni = sni,
            path = path,
            transport = transport,
            security = security,
            hostHeader = hostHeader,
            flow = flow,
            alpn = alpn,
            allowInsecure = allowInsecure
        )

        startVpn(node)
        return START_STICKY
    }

    private fun startVpn(node: ProxyNode) {
        if (isRunning) stopVpn()

        broadcastStatus("connecting", "Connecting to ${node.name}...", -1L)

        try {
            val builder = Builder()
                .setSession("CleanCF: ${node.name}")
                .setMtu(1500)
                .addAddress("10.0.0.2", 24)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
                .addRoute("0.0.0.0", 0)

            // Prevent our own proxy sockets from looping back into the TUN interface
            try {
                builder.addDisallowedApplication(packageName)
            } catch (e: Exception) {
                Log.w(TAG, "Could not disallow self package: ${e.message}")
            }

            vpnInterface = builder.establish()
            if (vpnInterface == null) {
                broadcastStatus("error", "Failed to establish VPN interface", -1L)
                stopVpn()
                return
            }

            tunOutput = FileOutputStream(vpnInterface!!.fileDescriptor)
            isRunning = true
            packetHandler = TunPacketHandler(node) { packet ->
                if (!isRunning) return@TunPacketHandler
                try {
                    synchronized(tunWriteLock) {
                        tunOutput?.write(packet)
                    }
                } catch (e: Exception) {
                    if (isRunning) Log.e(TAG, "Write to TUN error", e)
                }
            }

            packetHandler?.verifyAndStart(
                onConnected = { ping ->
                    Log.i(TAG, "Connected to ${node.name} (${node.protocol}/${node.transportLabel}) in ${ping}ms")
                    broadcastStatus("connected", "Connected to ${node.name}", ping)
                    Thread({ runVpnProxyLoop() }, "tun-read-loop").start()
                },
                onError = { err ->
                    Log.e(TAG, "Proxy connection error", err)
                    broadcastStatus("error", err.message ?: "Connection failed", -1L)
                    stopVpn()
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start VPN service", e)
            broadcastStatus("error", e.message ?: "Failed to start VPN", -1L)
            stopVpn()
        }
    }

    private fun runVpnProxyLoop() {
        val vpn = vpnInterface ?: return
        val inputStream = FileInputStream(vpn.fileDescriptor)
        val packet = ByteBuffer.allocate(32767)

        while (isRunning) {
            try {
                val length = inputStream.read(packet.array())
                if (length > 0) {
                    val data = packet.array().copyOf(length)
                    packetHandler?.processPacket(data)
                    packet.clear()
                } else {
                    Thread.sleep(5)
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
            packetHandler?.stop()
        } catch (_: Exception) {}
        packetHandler = null
        tunOutput = null

        try {
            vpnInterface?.close()
        } catch (_: Exception) {}
        vpnInterface = null

        broadcastStatus("disconnected", "Disconnected", -1L)
        stopSelf()
        Log.i(TAG, "VPN stopped")
    }

    private fun broadcastStatus(status: String, message: String, ping: Long) {
        val intent = Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS, status)
            putExtra(EXTRA_MESSAGE, message)
            putExtra(EXTRA_PING, ping)
        }
        sendBroadcast(intent)
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }
}
