package com.example.cfclean.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.cfclean.data.ProxyNode
import com.example.cfclean.data.ProxyProtocol
import com.example.cfclean.data.ProxySubscriptionManager
import com.example.cfclean.vpn.CleanVpnService
import com.example.cfclean.vpn.client.ProxyConnections
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

@Composable
fun ProxyListTab() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) { ProxyState.load(context) }

    var isTestingAll by remember { mutableStateOf(false) }
    var testProgress by remember { mutableStateOf("") }
    var showAddUriDialog by remember { mutableStateOf(false) }
    var editingNode by remember { mutableStateOf<ProxyNode?>(null) }

    var vpnStatus by remember { mutableStateOf("disconnected") }
    var vpnMessage by remember { mutableStateOf("Not connected") }
    var vpnPing by remember { mutableStateOf(-1L) }
    var exitCity by remember { mutableStateOf("") }
    var connectionBarStep by remember { mutableIntStateOf(0) }

    LaunchedEffect(ProxyState.selectedNodeId) {
        connectionBarStep = 0
        exitCity = ""
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == CleanVpnService.ACTION_STATUS) {
                    vpnStatus = intent.getStringExtra(CleanVpnService.EXTRA_STATUS) ?: "disconnected"
                    vpnMessage = intent.getStringExtra(CleanVpnService.EXTRA_MESSAGE) ?: ""
                    vpnPing = intent.getLongExtra(CleanVpnService.EXTRA_PING, -1L)
                }
            }
        }
        val filter = IntentFilter(CleanVpnService.ACTION_STATUS)
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }

    fun startVpn(node: ProxyNode) {
        val unsupported = ProxyConnections.unsupportedReason(node)
        if (unsupported != null) {
            vpnStatus = "error"
            vpnMessage = unsupported
            Toast.makeText(context, unsupported, Toast.LENGTH_LONG).show()
            return
        }
        val intent = Intent(context, CleanVpnService::class.java).apply {
            action = CleanVpnService.ACTION_START
            putExtra("NODE_ID", node.id)
            putExtra("PROTOCOL", node.protocol.name)
            putExtra("NAME", node.name)
            putExtra("SERVER", node.server)
            putExtra("PORT", node.port)
            putExtra("RAW_URI", node.rawUri)
            putExtra("UUID_OR_PASSWORD", node.uuidOrPassword)
            putExtra("SNI", node.sni)
            putExtra("PATH", node.path)
            putExtra("TRANSPORT", node.transport)
            putExtra("SECURITY", node.security)
            putExtra("HOST_HEADER", node.hostHeader)
            putExtra("FLOW", node.flow)
            putExtra("ALPN", node.alpn)
            putExtra("ALLOW_INSECURE", node.allowInsecure)
        }
        context.startService(intent)
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            ProxyState.visibleNodes().firstOrNull { it.id == ProxyState.selectedNodeId }?.let { startVpn(it) }
        } else {
            Toast.makeText(context, "VPN permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    fun pingOne(node: ProxyNode) {
        scope.launch {
            val ping = ProxySubscriptionManager.pingNode(node)
            ProxyState.updateNode(context, node.copy(pingMs = ping))
        }
    }

    fun urlTestOne(node: ProxyNode) {
        scope.launch {
            val url = ProxySubscriptionManager.urlTestNode(node)
            ProxyState.updateNode(context, node.copy(urlMs = url))
        }
    }

    fun speedTestOne(node: ProxyNode) {
        scope.launch {
            val mbps = ProxySubscriptionManager.speedTestNode(node)
            ProxyState.updateNode(context, node.copy(speedMbps = mbps))
        }
    }

    fun testAll() {
        val snapshot = ProxyState.visibleNodes()
        if (snapshot.isEmpty() || isTestingAll) return
        scope.launch {
            isTestingAll = true
            testProgress = "Testing ping/URL…"
            val fastSemaphore = Semaphore(8)
            snapshot.map { node ->
                async {
                    fastSemaphore.withPermit {
                        val ping = ProxySubscriptionManager.pingNode(node)
                        val url = ProxySubscriptionManager.urlTestNode(node)
                        ProxyState.updateNode(context, node.copy(pingMs = ping, urlMs = url))
                    }
                }
            }.awaitAll()

            testProgress = "Testing speed…"
            val slowSemaphore = Semaphore(3)
            snapshot.map { node ->
                async {
                    slowSemaphore.withPermit {
                        val mbps = ProxySubscriptionManager.speedTestNode(node)
                        ProxyState.updateNode(context, node.copy(speedMbps = mbps))
                    }
                }
            }.awaitAll()

            testProgress = ""
            isTestingAll = false
            Toast.makeText(context, "Test complete for ${snapshot.size} config(s)", Toast.LENGTH_SHORT).show()
        }
    }

    val activeGroupTitle = ProxyState.activeGroupId?.let { id ->
        ProxyState.groups.firstOrNull { it.id == id }?.name
    } ?: "All configs"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Compact v2rayNG / NekoBox-style action bar (subscriptions live in the hamburger drawer).
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = activeGroupTitle,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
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
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text("Clipboard", style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(
                onClick = { showAddUriDialog = true },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("URI", style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(
                onClick = { testAll() },
                enabled = ProxyState.visibleNodes().isNotEmpty() && !isTestingAll,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(if (isTestingAll) "Testing…" else "Test All", style = MaterialTheme.typography.labelMedium)
            }
        }

        if (isTestingAll && testProgress.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(testProgress, style = MaterialTheme.typography.bodySmall)
            }
        }

        val visibleNodes = ProxyState.visibleNodes()

        if (visibleNodes.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "No configs yet.\nOpen the menu (☰) to add a subscription, or add from Clipboard / URI.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(visibleNodes, key = { it.id }) { node ->
                    val isSelected = node.id == ProxyState.selectedNodeId
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { ProxyState.selectNode(context, node.id) },
                        border = if (isSelected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                            }
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.primary,
                                            shape = MaterialTheme.shapes.extraSmall
                                        ) {
                                            Text(
                                                node.protocol.label,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimary,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                        Text(
                                            node.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(Modifier.height(2.dp))
                                    val detail = if (node.protocol == ProxyProtocol.VLESS) {
                                        "${node.server}:${node.port} • ${node.transportLabel}"
                                    } else {
                                        "${node.server}:${node.port}"
                                    }
                                    Text(
                                        detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(onClick = { editingNode = node }) {
                                    Icon(
                                        Icons.Default.Edit,
                                        contentDescription = "Edit",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = { ProxyState.deleteNode(context, node.id) }) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "Delete",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TestValue("Ping", node.pingMs?.let { if (it < 0) "timeout" else "$it ms" } ?: "—")
                                TestValue("URL", node.urlMs?.let { if (it < 0) "fail" else "$it ms" } ?: "—")
                                TestValue(
                                    "Speed",
                                    node.speedMbps?.let { if (it < 0) "fail" else String.format("%.1f Mbps", it) } ?: "—"
                                )
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = { pingOne(node) }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                                    Text("Ping", style = MaterialTheme.typography.labelSmall)
                                }
                                TextButton(onClick = { urlTestOne(node) }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                                    Text("URL", style = MaterialTheme.typography.labelSmall)
                                }
                                TextButton(onClick = { speedTestOne(node) }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                                    Text("Speed", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }

        val selectedNode = ProxyState.nodes.firstOrNull { it.id == ProxyState.selectedNodeId }
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = selectedNode != null && vpnStatus == "connected") {
                    val node = selectedNode ?: return@clickable
                    if (connectionBarStep == 0) {
                        connectionBarStep = 1
                        scope.launch {
                            val pingDeferred = async { ProxySubscriptionManager.pingNode(node) }
                            val urlDeferred = async { ProxySubscriptionManager.urlTestNode(node) }
                            val cityDeferred = async { ProxySubscriptionManager.fetchExitCityViaProxy(node) }
                            val ping = pingDeferred.await()
                            val url = urlDeferred.await()
                            exitCity = cityDeferred.await()
                            ProxyState.updateNode(context, node.copy(pingMs = ping, urlMs = url))
                            vpnPing = ping
                            vpnMessage = "${node.name} • ${exitCity.ifBlank { "Unknown location" }} • URL ${if (url < 0) "fail" else "${url}ms"}"
                            Toast.makeText(context, "Connection ping/URL and proxy location updated", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        connectionBarStep = 0
                        scope.launch {
                            val speed = ProxySubscriptionManager.speedTestNode(node)
                            ProxyState.updateNode(context, node.copy(speedMbps = speed))
                            vpnMessage = "${node.name} • ${exitCity.ifBlank { "Unknown location" }} • Speed ${if (speed < 0) "fail" else String.format("%.2f Mbps", speed)}"
                            Toast.makeText(context, "Proxy speed updated", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
            colors = CardDefaults.cardColors(
                containerColor = when (vpnStatus) {
                    "connected" -> MaterialTheme.colorScheme.primaryContainer
                    "error" -> MaterialTheme.colorScheme.errorContainer
                    else -> MaterialTheme.colorScheme.surfaceVariant
                }
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = selectedNode?.name ?: "No config selected",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val statusLine = when {
                        vpnStatus != "connected" -> vpnMessage
                        exitCity.isNotBlank() -> "$vpnMessage • Exit: $exitCity"
                        vpnPing > 0 -> "$vpnMessage • Ping: $vpnPing ms • Tap for Ping/URL/Location"
                        else -> "$vpnMessage • Tap for Ping/URL/Location"
                    }
                    Text(
                        text = statusLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (vpnStatus == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (vpnStatus == "connected") {
                        Text(
                            if (connectionBarStep == 0) "Tap bar: refresh ping, URL & exit city" else "Tap bar: refresh proxy speed",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                Spacer(Modifier.width(8.dp))
                val isConnectedOrConnecting = vpnStatus == "connected" || vpnStatus == "connecting"
                Button(
                    onClick = {
                        if (isConnectedOrConnecting) {
                            val stopIntent = Intent(context, CleanVpnService::class.java).apply {
                                action = CleanVpnService.ACTION_STOP
                            }
                            context.startService(stopIntent)
                        } else {
                            if (selectedNode == null) {
                                Toast.makeText(context, "Select a config first", Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            val prepareIntent = VpnService.prepare(context)
                            if (prepareIntent != null) {
                                vpnPermissionLauncher.launch(prepareIntent)
                            } else {
                                startVpn(selectedNode)
                            }
                        }
                    },
                    colors = if (isConnectedOrConnecting) {
                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    } else {
                        ButtonDefaults.buttonColors()
                    }
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (isConnectedOrConnecting) "Disconnect" else "Connect")
                }
            }
        }
    }

    if (showAddUriDialog) {
        var uriInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddUriDialog = false },
            title = { Text("Add Proxy URI") },
            text = {
                OutlinedTextField(
                    value = uriInput,
                    onValueChange = { uriInput = it },
                    label = { Text("vless://, ss://, http://, socks5://") },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 6
                )
            },
            confirmButton = {
                Button(onClick = {
                    val added = ProxyState.importText(context, uriInput)
                    if (added == 0) {
                        Toast.makeText(context, "Invalid or unsupported URI", Toast.LENGTH_SHORT).show()
                    } else {
                        showAddUriDialog = false
                    }
                }) { Text("Add") }
            },
            dismissButton = {
                TextButton(onClick = { showAddUriDialog = false }) { Text("Cancel") }
            }
        )
    }

    editingNode?.let { node ->
        EditProxyDialog(
            node = node,
            onDismiss = { editingNode = null },
            onSave = { updated ->
                ProxyState.updateNode(context, updated)
                editingNode = null
            }
        )
    }
}

@Composable
private fun TestValue(label: String, value: String) {
    Column {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            value,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun EditProxyDialog(
    node: ProxyNode,
    onDismiss: () -> Unit,
    onSave: (ProxyNode) -> Unit
) {
    var name by remember { mutableStateOf(node.name) }
    var server by remember { mutableStateOf(node.server) }
    var port by remember { mutableStateOf(node.port.toString()) }
    var secret by remember { mutableStateOf(node.uuidOrPassword) }
    var sni by remember { mutableStateOf(node.sni) }
    var hostHeader by remember { mutableStateOf(node.hostHeader) }
    var path by remember { mutableStateOf(node.path) }
    var transport by remember { mutableStateOf(node.transport) }
    var security by remember { mutableStateOf(node.security) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit ${node.protocol.label} Config") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = server,
                    onValueChange = { server = it },
                    label = { Text("Server / Host") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it },
                    label = { Text("Port") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = {
                        Text(if (node.protocol == ProxyProtocol.VLESS) "UUID" else "User / Password")
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (node.protocol == ProxyProtocol.VLESS) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = transport,
                            onValueChange = { transport = it.lowercase() },
                            label = { Text("Transport (ws/tcp)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = security,
                            onValueChange = { security = it.lowercase() },
                            label = { Text("Security (tls/none)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = sni,
                        onValueChange = { sni = it },
                        label = { Text("SNI") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = hostHeader,
                        onValueChange = { hostHeader = it },
                        label = { Text("Host Header") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = path,
                        onValueChange = { path = it },
                        label = { Text("WebSocket Path") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                val updated = node.copy(
                    name = name.ifBlank { node.name },
                    server = server.trim(),
                    port = port.toIntOrNull() ?: node.port,
                    uuidOrPassword = secret,
                    sni = sni.trim(),
                    hostHeader = hostHeader.trim(),
                    path = path.ifBlank { "/" },
                    transport = transport.trim().ifBlank { "tcp" },
                    security = security.trim().ifBlank { "none" }
                )
                val withUri = updated.copy(rawUri = updated.toUri())
                onSave(withUri)
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
