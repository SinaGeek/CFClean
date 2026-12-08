package com.example.cfclean.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.cfclean.engine.BpbProxyManager
import com.example.cfclean.engine.IPResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProxyDeploymentDialog(
    bestIp: IPResult?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val prefs = remember {
        context.getSharedPreferences("bpb_prefs", Context.MODE_PRIVATE)
    }

    var accountId by remember { mutableStateOf(prefs.getString("account_id", "") ?: "") }
    var apiToken by remember { mutableStateOf(prefs.getString("api_token", "") ?: "") }
    var workerName by remember { mutableStateOf(prefs.getString("worker_name", "clean-cf-proxy") ?: "clean-cf-proxy") }
    var selectedIp by remember { mutableStateOf(bestIp?.ip ?: "104.16.1.1") }

    var isDeploying by remember { mutableStateOf(false) }
    var deployedLink by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("BPB Worker Proxy Setup") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "Deploy a BPB VLESS proxy worker to your Cloudflare account in one click and link it with a clean scanned IP.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = accountId,
                    onValueChange = { accountId = it },
                    label = { Text("Cloudflare Account ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = apiToken,
                    onValueChange = { apiToken = it },
                    label = { Text("API Token (Workers Edit)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = workerName,
                    onValueChange = { workerName = it },
                    label = { Text("Worker Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = selectedIp,
                    onValueChange = { selectedIp = it },
                    label = { Text("Clean IP for SNI/Routing") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (isDeploying) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Deploying worker to Cloudflare...")
                    }
                }

                errorMessage?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }

                deployedLink?.let { link ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Proxy Deployed Successfully!", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                            val config = BpbProxyManager.createConfig(link, selectedIp)
                            val vless = config.toVlessUri()
                            Text("VLESS Link ready for v2rayNG / NekoBox:", style = MaterialTheme.typography.labelSmall)
                            Text(vless, style = MaterialTheme.typography.bodySmall)

                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        clipboard.setPrimaryClip(ClipData.newPlainText("VLESS Link", vless))
                                        Toast.makeText(context, "Copied VLESS link to clipboard", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Copy VLESS")
                                }
                                Button(
                                    onClick = {
                                        val intent = Intent(context, com.example.cfclean.vpn.CleanVpnService::class.java).apply {
                                            action = com.example.cfclean.vpn.CleanVpnService.ACTION_START
                                            putExtra("WORKER_DOMAIN", link)
                                            putExtra("CLEAN_IP", selectedIp)
                                            putExtra("UUID", config.uuid)
                                        }
                                        val vpnIntent = VpnService.prepare(context)
                                        if (vpnIntent != null) {
                                            Toast.makeText(context, "Please grant VPN permission", Toast.LENGTH_LONG).show()
                                        } else {
                                            context.startService(intent)
                                            Toast.makeText(context, "Native Clean CF VPN Started!", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.tertiary),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Start Native VPN")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (accountId.isBlank() || apiToken.isBlank()) {
                        errorMessage = "Please enter Account ID and API Token"
                        return@Button
                    }
                    prefs.edit()
                        .putString("account_id", accountId.trim())
                        .putString("api_token", apiToken.trim())
                        .putString("worker_name", workerName.trim())
                        .apply()

                    coroutineScope.launch {
                        isDeploying = true
                        errorMessage = null
                        val template = """
                            export default {
                              async fetch(request, env, ctx) {
                                const upgrade = request.headers.get("Upgrade");
                                if (upgrade === "websocket") {
                                  return new Response(null, { status: 101, webSocket: (new WebSocketPair())._0 });
                                }
                                return new Response("BPB Worker Proxy active", { status: 200 });
                              }
                            };
                        """.trimIndent()

                        val result = BpbProxyManager.deployWorker(
                            accountId.trim(),
                            apiToken.trim(),
                            workerName.trim().ifBlank { "clean-cf-proxy" },
                            template
                        )
                        isDeploying = false
                        result.fold(
                            onSuccess = { deployedLink = it },
                            onFailure = { errorMessage = it.message }
                        )
                    }
                },
                enabled = !isDeploying
            ) {
                Text(if (deployedLink == null) "Deploy & Generate VLESS" else "Redeploy")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}
