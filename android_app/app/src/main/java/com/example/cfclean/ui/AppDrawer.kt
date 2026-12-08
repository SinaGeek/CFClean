package com.example.cfclean.ui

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
import java.util.UUID

@Composable
fun AppDrawerContent(
    onClose: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenHelp: () -> Unit
) {
    val context = LocalContext.current
    var showAddGroup by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { ProxyState.load(context) }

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
                DrawerItem(
                    icon = { Icon(Icons.Default.List, contentDescription = null) },
                    title = group.name,
                    trailing = "$count",
                    selected = ProxyState.activeGroupId == group.id,
                    onClick = {
                        ProxyState.setActiveGroup(context, group.id)
                        onClose()
                    },
                    onDelete = {
                        ProxyState.deleteGroup(context, group.id)
                        Toast.makeText(context, "Removed group ${group.name}", Toast.LENGTH_SHORT).show()
                    }
                )
            }

            DrawerItem(
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                title = "Add subscription group",
                trailing = null,
                selected = false,
                onClick = { showAddGroup = true }
            )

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
            onAdd = { name, url ->
                val group = ProxyGroup(id = UUID.randomUUID().toString(), name = name, url = url)
                ProxyState.upsertGroup(context, group)
                ProxyState.setActiveGroup(context, group.id)
                showAddGroup = false
                Toast.makeText(context, "Group \"$name\" added", Toast.LENGTH_SHORT).show()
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
    if (onDelete != null) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 56.dp, end = 20.dp),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = onDelete, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text("Delete group", style = MaterialTheme.typography.labelSmall)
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
        title = { Text("New Subscription Group") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Group name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Subscription URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (name.isBlank()) {
                        return@Button
                    }
                    onAdd(name.trim(), url.trim())
                }
            ) { Text("Add") }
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
                    "Open the Scan tab, choose an IP version and strategy, then start. " +
                        "Passing IPs are saved and reported.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("2. Add configs", fontWeight = FontWeight.Bold)
                Text(
                    "In the Proxy tab paste a subscription URL and tap Fetch Sub, or use " +
                        "From Clipboard / URI to add a single vless://, ss://, http:// or socks5:// link.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("3. Groups", fontWeight = FontWeight.Bold)
                Text(
                    "Use the menu to create subscription groups. Selecting a group filters the list " +
                        "and fetching updates only that group.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text("4. Test", fontWeight = FontWeight.Bold)
                Text(
                    "Ping measures TCP latency, URL measures TLS handshake latency, and Speed " +
                        "downloads a test payload. Use Test All to run everything.",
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
