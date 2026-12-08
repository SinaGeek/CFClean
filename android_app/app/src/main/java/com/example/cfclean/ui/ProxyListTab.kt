package com.example.cfclean.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.cfclean.data.ProxyNode
import com.example.cfclean.data.ProxyStorage
import com.example.cfclean.data.ProxySubscriptionManager
import com.example.cfclean.vpn.CleanVpnService
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch

@Composable
fun ProxyListTab() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var subscriptionUrl by remember { mutableStateOf(ProxyStorage.loadSubscriptionUrl(context)) }
    var nodes by remember { mutableStateOf(ProxyStorage.loadNodes(context)) }
    var selectedNodeId by remember { mutableStateOf(ProxyStorage.loadSelectedId(context)) }

    var isFetching by remember { mutableStateOf(false) }
    var isPinging by remember { mutableStateOf(false) }
    var showAddUriDialog by remember { mutableStateOf(false) }

    var vpnStatus by remember { mutableStateOf("disconnected") } // disconnected, connecting, connected, error
    var vpnMessage by remember { mutableStateOf("Not connected") }
    var vpnPing by remember { mutableStateOf(-1L) }

    // Listen for VPN status broadcasts from CleanVpnService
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        onDispose {
            context.unregisterReceiver(receiver)
        }
    }

    fun startSelectedVpn(node: ProxyNode) {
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
        }
        context.startService(intent)
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val node = nodes.firstOrNull { it.id == selectedNodeId }
            if (node != null) {
                startSelectedVpn(node)
            }
        } else {
            Toast.makeText(context, "VPN permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Subscription & Import bar
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Subscription / Configs",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                OutlinedTextField(
                    value = subscriptionUrl,
                    onValueChange = {
                        subscriptionUrl = it
                        ProxyStorage.saveSubscriptionUrl(context, it)
                    },
                    label = { Text("Subscription URL") },
                    placeholder = { Text("https://...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (subscriptionUrl.isBlank()) {
                                Toast.makeText(context, "Enter a subscription URL", Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            scope.launch {
                                isFetching = true
                                val res = ProxySubscriptionManager.fetchSubscription(subscriptionUrl)
                                isFetching = false
                                res.fold(
                                    onSuccess = { fetched ->
                                        nodes = fetched
                                        ProxyStorage.saveNodes(context, fetched)
                                        if (selectedNodeId == null || fetched.none { it.id == selectedNodeId }) {
                                            selectedNodeId = fetched.firstOrNull()?.id
                                            ProxyStorage.saveSelectedId(context, selectedNodeId)
                                        }
                                        Toast.makeText(context, "Loaded ${fetched.size} configs", Toast.LENGTH_SHORT).show()
                                    },
                                    onFailure = { err ->
                                        Toast.makeText(context, "Fetch failed: ${err.message}", Toast.LENGTH_LONG).show()
                                    }
                                )
                            }
                        },
                        enabled = !isFetching,
                        modifier = Modifier.weight(1f)
                    ) {
                        if (isFetching) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                            Text("Fetching...")
                        } else {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Fetch Sub")
                        }
                    }

                    OutlinedButton(
                        onClick = { showAddUriDialog = true }
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("URI")
                    }

                    OutlinedButton(
                        onClick = {
                            if (nodes.isEmpty() || isPinging) return@OutlinedButton
                            scope.launch {
                                isPinging = true
                                val updated = nodes.map { node ->
                                    async {
                                        val ping = ProxySubscriptionManager.pingNode(node)
                                        node.copy(pingMs = ping)
                                    }
                                }.awaitAll()
                                nodes = updated
                                ProxyStorage.saveNodes(context, updated)
                                isPinging = false
                            }
                        },
                        enabled = nodes.isNotEmpty() && !isPinging
                    ) {
                        Text(if (isPinging) "..." else "Ping")
                    }
                }
            }
        }

        // Proxy List
        if (nodes.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "No configs yet.\nFetch a subscription URL or tap + URI to add VLESS / SS / HTTP / SOCKS.",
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
                items(nodes, key = { it.id }) { node ->
                    val isSelected = node.id == selectedNodeId
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedNodeId = node.id
                                ProxyStorage.saveSelectedId(context, node.id)
                            },
                        border = if (isSelected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                            }
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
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
                                Text(
                                    "${node.server}:${node.port}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                val pingText = when (val p = node.pingMs) {
                                    null -> "--"
                                    -1L -> "Timeout"
                                    else -> "${p} ms"
                                }
                                val pingColor = when (val p = node.pingMs) {
                                    null -> MaterialTheme.colorScheme.onSurfaceVariant
                                    -1L -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.primary
                                }
                                Text(
                                    pingText,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = pingColor
                                )
                                IconButton(
                                    onClick = {
                                        val updated = nodes.filterNot { it.id == node.id }
                                        nodes = updated
                                        ProxyStorage.saveNodes(context, updated)
                                        if (selectedNodeId == node.id) {
                                            selectedNodeId = updated.firstOrNull()?.id
                                            ProxyStorage.saveSelectedId(context, selectedNodeId)
                                        }
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "Delete",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bottom Connect / Status Bar (NekoBox-style)
        val selectedNode = nodes.firstOrNull { it.id == selectedNodeId }
        Card(
            modifier = Modifier.fillMaxWidth(),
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
                    val statusLine = if (vpnStatus == "connected" && vpnPing > 0) {
                        "$vpnMessage • Ping: ${vpnPing} ms"
                    } else {
                        vpnMessage
                    }
                    Text(
                        text = statusLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (vpnStatus == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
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
                                startSelectedVpn(selectedNode)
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
                    maxLines = 4
                )
            },
            confirmButton = {
                Button(onClick = {
                    val parsed = ProxySubscriptionManager.parseUriList(uriInput)
                    if (parsed.isEmpty()) {
                        Toast.makeText(context, "Invalid or unsupported URI", Toast.LENGTH_SHORT).show()
                    } else {
                        val updated = parsed + nodes
                        nodes = updated
                        ProxyStorage.saveNodes(context, updated)
                        selectedNodeId = parsed.first().id
                        ProxyStorage.saveSelectedId(context, selectedNodeId)
                        showAddUriDialog = false
                    }
                }) {
                    Text("Add")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddUriDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}
