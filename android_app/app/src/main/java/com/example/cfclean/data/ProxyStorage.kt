package com.example.cfclean.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object ProxyStorage {
    private const val PREFS_NAME = "clean_cf_proxy_prefs"
    private const val KEY_NODES = "proxy_nodes_json"
    private const val KEY_GROUPS = "proxy_groups_json"
    private const val KEY_SELECTED_ID = "selected_node_id"
    private const val KEY_ACTIVE_GROUP = "active_group_id"
    private const val KEY_SUB_URL = "subscription_url"

    fun saveNodes(context: Context, nodes: List<ProxyNode>) {
        val arr = JSONArray()
        nodes.forEach { n ->
            arr.put(JSONObject().apply {
                put("id", n.id)
                put("protocol", n.protocol.name)
                put("name", n.name)
                put("server", n.server)
                put("port", n.port)
                put("rawUri", n.rawUri)
                put("uuidOrPassword", n.uuidOrPassword)
                put("sni", n.sni)
                put("path", n.path)
                put("groupId", n.groupId)
                put("transport", n.transport)
                put("security", n.security)
                put("hostHeader", n.hostHeader)
                put("flow", n.flow)
                put("alpn", n.alpn)
                put("allowInsecure", n.allowInsecure)
                if (n.pingMs != null) put("pingMs", n.pingMs)
                if (n.urlMs != null) put("urlMs", n.urlMs)
                if (n.speedMbps != null) put("speedMbps", n.speedMbps)
            })
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_NODES, arr.toString())
            .apply()
    }

    fun loadNodes(context: Context): List<ProxyNode> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_NODES, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val proto = try {
                        ProxyProtocol.valueOf(o.optString("protocol", "VLESS"))
                    } catch (_: Exception) {
                        ProxyProtocol.VLESS
                    }
                    val rawUri = o.optString("rawUri")
                    val hasTransport = o.has("transport")
                    val fallbackParsed = if (!hasTransport && rawUri.isNotBlank()) {
                        ProxySubscriptionManager.parseSingleUri(rawUri, o.optString("groupId", ""))
                    } else null
                    add(
                        ProxyNode(
                            id = o.optString("id"),
                            protocol = proto,
                            name = o.optString("name"),
                            server = o.optString("server"),
                            port = o.optInt("port", 443),
                            rawUri = rawUri,
                            uuidOrPassword = o.optString("uuidOrPassword", ""),
                            sni = o.optString("sni", ""),
                            path = o.optString("path", "/"),
                            groupId = o.optString("groupId", ""),
                            pingMs = if (o.has("pingMs") && !o.isNull("pingMs")) o.optLong("pingMs") else null,
                            urlMs = if (o.has("urlMs") && !o.isNull("urlMs")) o.optLong("urlMs") else null,
                            speedMbps = if (o.has("speedMbps") && !o.isNull("speedMbps")) o.optDouble("speedMbps") else null,
                            transport = if (hasTransport) o.optString("transport", "tcp") else fallbackParsed?.transport ?: "tcp",
                            security = if (hasTransport) o.optString("security", "none") else fallbackParsed?.security ?: "none",
                            hostHeader = if (hasTransport) o.optString("hostHeader", "") else fallbackParsed?.hostHeader ?: "",
                            flow = if (hasTransport) o.optString("flow", "") else fallbackParsed?.flow ?: "",
                            alpn = if (hasTransport) o.optString("alpn", "") else fallbackParsed?.alpn ?: "",
                            allowInsecure = if (hasTransport) o.optBoolean("allowInsecure", false) else fallbackParsed?.allowInsecure ?: false
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveGroups(context: Context, groups: List<ProxyGroup>) {
        val arr = JSONArray()
        groups.forEach { g ->
            arr.put(JSONObject().apply {
                put("id", g.id)
                put("name", g.name)
                put("url", g.url)
            })
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GROUPS, arr.toString())
            .apply()
    }

    fun loadGroups(context: Context): List<ProxyGroup> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GROUPS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        ProxyGroup(
                            id = o.optString("id"),
                            name = o.optString("name"),
                            url = o.optString("url")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveSelectedId(context: Context, id: String?) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SELECTED_ID, id)
            .apply()
    }

    fun loadSelectedId(context: Context): String? {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SELECTED_ID, null)
    }

    fun saveActiveGroup(context: Context, id: String?) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_GROUP, id)
            .apply()
    }

    fun loadActiveGroup(context: Context): String? {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_GROUP, null)
    }

    fun saveSubscriptionUrl(context: Context, url: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SUB_URL, url)
            .apply()
    }

    fun loadSubscriptionUrl(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SUB_URL, "") ?: ""
    }
}
