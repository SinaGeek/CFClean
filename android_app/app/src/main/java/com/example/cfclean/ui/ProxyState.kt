package com.example.cfclean.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.cfclean.data.ProxyGroup
import com.example.cfclean.data.ProxyNode
import com.example.cfclean.data.ProxyStorage
import com.example.cfclean.data.ProxySubscriptionManager

/**
 * App-wide proxy state shared between the Proxy tab and the navigation drawer.
 * Backed by SharedPreferences through [ProxyStorage].
 */
object ProxyState {
    var nodes by mutableStateOf<List<ProxyNode>>(emptyList())
        private set
    var groups by mutableStateOf<List<ProxyGroup>>(emptyList())
        private set
    var selectedNodeId by mutableStateOf<String?>(null)
        private set
    /** null = "All configs"; otherwise only nodes of that subscription group. */
    var activeGroupId by mutableStateOf<String?>(null)
        private set
    var loaded by mutableStateOf(false)
        private set

    fun load(context: Context) {
        if (loaded) return
        nodes = ProxyStorage.loadNodes(context)
        groups = ProxyStorage.loadGroups(context)
        selectedNodeId = ProxyStorage.loadSelectedId(context)
        activeGroupId = ProxyStorage.loadActiveGroup(context)
        loaded = true
    }

    fun visibleNodes(): List<ProxyNode> =
        if (activeGroupId == null) nodes else nodes.filter { it.groupId == activeGroupId }

    fun setActiveGroup(context: Context, groupId: String?) {
        activeGroupId = groupId
        ProxyStorage.saveActiveGroup(context, groupId)
        // Keep the selection inside the active group when possible.
        val visible = visibleNodes()
        if (visible.none { it.id == selectedNodeId }) {
            selectNode(context, visible.firstOrNull()?.id)
        }
    }

    fun selectNode(context: Context, id: String?) {
        selectedNodeId = id
        ProxyStorage.saveSelectedId(context, id)
    }

    fun setSubscriptionUrl(context: Context, url: String) {
        ProxyStorage.saveSubscriptionUrl(context, url)
    }

    fun subscriptionUrl(context: Context): String = ProxyStorage.loadSubscriptionUrl(context)

    fun replaceNodesForGroup(context: Context, groupId: String, newNodes: List<ProxyNode>) {
        val merged = nodes.filterNot { it.groupId == groupId } + newNodes
        nodes = merged
        ProxyStorage.saveNodes(context, merged)
        if (selectedNodeId == null || merged.none { it.id == selectedNodeId }) {
            selectNode(context, visibleNodes().firstOrNull()?.id)
        }
    }

    fun addNodes(context: Context, newNodes: List<ProxyNode>) {
        if (newNodes.isEmpty()) return
        nodes = newNodes + nodes
        ProxyStorage.saveNodes(context, nodes)
        selectNode(context, newNodes.first().id)
    }

    fun updateNode(context: Context, updated: ProxyNode) {
        nodes = nodes.map { if (it.id == updated.id) updated else it }
        ProxyStorage.saveNodes(context, nodes)
    }

    fun deleteNode(context: Context, id: String) {
        nodes = nodes.filterNot { it.id == id }
        ProxyStorage.saveNodes(context, nodes)
        if (selectedNodeId == id) {
            selectNode(context, visibleNodes().firstOrNull()?.id)
        }
    }

    fun upsertGroup(context: Context, group: ProxyGroup) {
        groups = (groups.filterNot { it.id == group.id } + group)
            .sortedBy { it.name.lowercase() }
        ProxyStorage.saveGroups(context, groups)
    }

    fun deleteGroup(context: Context, groupId: String) {
        groups = groups.filterNot { it.id == groupId }
        ProxyStorage.saveGroups(context, groups)
        nodes = nodes.filterNot { it.groupId == groupId }
        ProxyStorage.saveNodes(context, nodes)
        if (activeGroupId == groupId) {
            setActiveGroup(context, null)
        }
    }

    /** Parses clipboard/subscription text and adds any supported configs. */
    fun importText(context: Context, text: String, groupId: String = activeGroupId ?: ""): Int {
        val parsed = ProxySubscriptionManager.parseUriList(text, groupId)
        addNodes(context, parsed)
        return parsed.size
    }

    fun groupName(groupId: String): String =
        groups.firstOrNull { it.id == groupId }?.name ?: "Ungrouped"
}
