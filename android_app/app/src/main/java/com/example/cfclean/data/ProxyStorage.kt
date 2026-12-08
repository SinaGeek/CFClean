package com.example.cfclean.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object ProxyStorage {
    private const val PREFS_NAME = "clean_cf_proxy_prefs"
    private const val KEY_NODES = "proxy_nodes_json"
    private const val KEY_SELECTED_ID = "selected_node_id"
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
                if (n.pingMs != null) put("pingMs", n.pingMs)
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
                    add(
                        ProxyNode(
                            id = o.optString("id"),
                            protocol = proto,
                            name = o.optString("name"),
                            server = o.optString("server"),
                            port = o.optInt("port", 443),
                            rawUri = o.optString("rawUri"),
                            uuidOrPassword = o.optString("uuidOrPassword", ""),
                            sni = o.optString("sni", ""),
                            path = o.optString("path", "/"),
                            pingMs = if (o.has("pingMs")) o.optLong("pingMs") else null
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
