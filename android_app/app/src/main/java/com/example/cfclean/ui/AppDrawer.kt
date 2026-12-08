package com.example.cfclean.ui

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.cfclean.BuildConfig
import com.example.cfclean.data.AppSettings
import com.example.cfclean.data.ProxyGroup
import com.example.cfclean.data.ProxySubscriptionManager
import java.util.UUID
import kotlinx.coroutines.launch

@Composable
fun AppDrawerContent(
    onClose: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenHelp: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showAddGroup by remember { mutableStateOf(false) }
    var fetchingGroupId by remember { mutableStateOf<String?>(null) }
    var isUpdatingAll by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { ProxyState.load(context) }

    fun fetchGroup(group: ProxyGroup) {
        if (group.url.isBlank() || fetchingGroupId != null) return
        scope.launch {
            fetchingGroupId = group.id
            val res = ProxySubscriptionManager.fetchSubscription(group.url, group.id)
            fetchingGroupId = null
            res.fold(
                onSuccess = { fetched ->
                    ProxyState.replaceNodesForGroup(context, group.id, fetched)
                    Toast.makeText(
                        context,
                        "Updated \"${group.name}\": ${fetched.size} config(s)",
                        Toast.LENGTH_SHORT
                    ).show()
                },
                onFailure = { err ->
                    Toast.makeText(
                        context,
                        "Update failed (${group.name}): ${err.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            )
        }
    }

    ModalDrawerSheet {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 16.dp)
        ) {
            Column(modifier = Modifier.padding(horizontal = 20.dp)) {
                Text("Clean CF", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "Version ${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(16.dp))
            DrawerSectionTitle("Subscriptions")

            val allCount = ProxyState.nodes.size
            DrawerItem(
                icon = { Icon(Icons.Default.List, contentDescription = null) },
                title = "All configs",
                trailing = "$allCount",
                selected = ProxyState.activeGroupId == null,
                onClick = {
                    ProxyState.setActiveGroup(context, null)
                    onClose()
                }
            )

            ProxyState.groups.forEach { group ->
                val count = ProxyState.nodes.count { it.groupId == group.id }
                val isFetchingThis = fetchingGroupId == group.id
                DrawerItem(
                    icon = { Icon(Icons.Default.List, contentDescription = null) },
                    title = group.name,
                    trailing = "$count",
                    selected = ProxyState.activeGroupId == group.id,
                    onClick = {
                        ProxyState.setActiveGroup(context, group.id)
                        onClose()
                    },
                    onRefresh = if (group.url.isNotBlank()) {
                        { fetchGroup(group) }
                    } else null,
                    isRefreshing = isFetchingThis,
                    onDelete = {
                        ProxyState.deleteGroup(context, group.id)
                        Toast.makeText(context, "Removed group ${group.name}", Toast.LENGTH_SHORT).show()
                    }
                )
            }

            DrawerItem(
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                title = "Add subscription",
                trailing = null,
                selected = false,
                onClick = { showAddGroup = true }
            )

            val urlGroups = ProxyState.groups.filter { it.url.isNotBlank() }
            if (urlGroups.isNotEmpty()) {
                DrawerItem(
                    icon = {
                        if (isUpdatingAll) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Default.Refresh, contentDescription = null)
                        }
                    },
                    title = if (isUpdatingAll) "Updating subscriptions…" else "Update all subscriptions",
                    trailing = "${urlGroups.size}",
                    selected = false,
                    onClick = {
                        if (isUpdatingAll) return@DrawerItem
                        scope.launch {
                            isUpdatingAll = true
                            var totalLoaded = 0
                            var failures = 0
                            for (g in urlGroups) {
                                val res = ProxySubscriptionManager.fetchSubscription(g.url, g.id)
                                res.fold(
                                    onSuccess = { fetched ->
                                        ProxyState.replaceNodesForGroup(context, g.id, fetched)
                                        totalLoaded += fetched.size
                                    },
                                    onFailure = { failures++ }
                                )
                            }
                            isUpdatingAll = false
                            val msg = if (failures == 0) {
                                "Updated ${urlGroups.size} subscription(s): $totalLoaded config(s)"
                            } else {
                                "Loaded $totalLoaded config(s), $failures failed"
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                )
            }

            Spacer(Modifier.height(8.dp))
            Divider()
            Spacer(Modifier.height(8.dp))
            DrawerSectionTitle("Settings")

            Text(
                "Theme",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
            )
            listOf(
                AppSettings.THEME_SYSTEM to "System default",
                AppSettings.THEME_LIGHT to "Light",
                AppSettings.THEME_DARK to "Dark"
            ).forEach { (mode, label) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { AppSettings.setThemeMode(context, mode) }
                        .padding(horizontal = 20.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = AppSettings.themeMode == mode,
                        onClick = { AppSettings.setThemeMode(context, mode) }
                    )
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                }
            }

            Spacer(Modifier.height(8.dp))
            Divider()
            Spacer(Modifier.height(8.dp))

            DrawerItem(
                icon = { Icon(Icons.Default.Info, contentDescription = null) },
                title = "About",
                trailing = null,
                selected = false,
                onClick = {
                    onClose()
                    onOpenAbout()
                }
            )
            DrawerItem(
                icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                title = "Help",
                trailing = null,
                selected = false,
                onClick = {
                    onClose()
                    onOpenHelp()
                }
            )
        }
    }

    if (showAddGroup) {
        AddGroupDialog(
            onDismiss = { showAddGroup = false },
            onAdd = { rawName, rawUrl ->
                val url = rawUrl.trim()
                val resolvedName = rawName.trim().ifBlank {
                    runCatching { Uri.parse(url).host }.getOrNull()?.takeIf { !it.isNullOrBlank() } ?: "Subscription"
                }
                val group = ProxyGroup(id = UUID.randomUUID().toString(), name = resolvedName, url = url)
                ProxyState.upsertGroup(context, group)
                ProxyState.setActiveGroup(context, group.id)
                showAddGroup = false
                if (url.isNotBlank()) {
                    fetchGroup(group)
                } else {
                    Toast.makeText(context, "Group \"$resolvedName\" added", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }
}

@Composable
private fun DrawerSectionTitle(text: String) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
    )
}

@Composable
private fun DrawerItem(
    icon: @Composable () -> Unit,
    title: String,
    trailing: String?,
    selected: Boolean,
    onClick: () -> Unit,
    onRefresh: (() -> Unit)? = null,
    isRefreshing: Boolean = false,
    onDelete: (() -> Unit)? = null
) {
    NavigationDrawerItem(
        icon = icon,
        label = {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        badge = trailing?.let { { Text(it) } },
        selected = selected,
        onClick = onClick,
        modifier = Modifier.padding(horizontal = 12.dp),
        colors = NavigationDrawerItemDefaults.colors(
            unselectedContainerColor = MaterialTheme.colorScheme.surface
        )
    )
    if (onRefresh != null || onDelete != null) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 56.dp, end = 20.dp),
            horizontalArrangement = Arrangement.End
        ) {
            if (onRefresh != null) {
                TextButton(
                    onClick = onRefresh,
                    enabled = !isRefreshing,
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(4.dp))
                        Text("Fetching…", style = MaterialTheme.typography.labelSmall)
                    } else {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Update", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            if (onDelete != null) {
                TextButton(onClick = onDelete, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Delete", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun AddGroupDialog(
    onDismiss: () -> Unit,
    onAdd: (String, String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add Subscription") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Group name (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Subscription URL") },
                    placeholder = { Text("https://...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (name.isBlank() && url.isBlank()) return@Button
                    onAdd(name, url)
                }
            ) { Text(if (url.isNotBlank()) "Add & Fetch" else "Add") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun AboutDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("About Clean CF") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Clean CF ${BuildConfig.VERSION_NAME}", fontWeight = FontWeight.Bold)
                Text(
                    "Scans Cloudflare ranges, ranks clean IPs, and connects through a " +
                        "built-in VLESS / Shadowsocks / HTTP / SOCKS proxy.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "Proxy features are intended for personal connectivity testing. " +
                        "Use only on networks you are permitted to use.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

@Composable
fun HelpDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Help") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("1. Scan", fontWeight = FontWeight.Bold)
                Text(
                    "Open the Scan tab, tap Start Scan (or expand Thresholds & Advanced to customize " +
                        "steps and limits). Passing IPs are saved and reported.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("2. Subscriptions & Configs", fontWeight = FontWeight.Bold)
                Text(
                    "Open the menu (☰) to add or update subscription URLs. In the Proxy tab you can " +
                        "also import single vless://, ss://, http:// or socks5:// links from Clipboard or URI.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("3. Groups", fontWeight = FontWeight.Bold)
                Text(
                    "Select a subscription group in the menu to filter the Proxy list or update that group.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("4. Test", fontWeight = FontWeight.Bold)
                Text(
                    "Ping measures TCP latency, URL tests the proxy handshake, and Speed downloads a " +
                        "test payload through the config. Use Test All to run everything.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("5. Connect", fontWeight = FontWeight.Bold)
                Text(
                    "Select a config and tap Connect. Android will ask for VPN permission once.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
