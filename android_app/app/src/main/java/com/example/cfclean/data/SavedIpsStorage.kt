package com.example.cfclean.data

import android.content.Context
import com.example.cfclean.engine.IPResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object SavedIpsStorage {
    private const val JSON_FILE = "selected-ips.json"
    private const val CSV_FILE = "selected-ips.csv"
    private const val TXT_FILE = "selected-ips.txt"

    /**
     * Removes duplicate IPs while keeping the newest measurement.
     * The original (user) order is preserved: the position of an IP's first
     * appearance stays the same, only its values are refreshed.
     */
    fun dedupeKeepingLast(results: List<IPResult>): List<IPResult> {
        val map = LinkedHashMap<String, IPResult>(results.size)
        for (result in results) {
            map[result.ip] = result
        }
        return map.values.toList()
    }

    fun saveAll(context: Context, results: List<IPResult>) {
        try {
            val deduped = dedupeKeepingLast(results)
            val jsonArray = JSONArray()
            for (r in deduped) {
                val obj = JSONObject().apply {
                    put("ip", r.ip)
                    put("ping", r.ping)
                    put("jitter", r.jitter)
                    put("latency", r.latency)
                    put("uploadSpeed", r.uploadSpeed)
                    put("downloadSpeed", r.downloadSpeed)
                    put("timestamp", r.timestamp)
                    put("city", r.city)
                    put("isp", r.isp)
                }
                jsonArray.put(obj)
            }
            File(context.filesDir, JSON_FILE).writeText(jsonArray.toString(2))
            File(context.filesDir, CSV_FILE).writeText(toCsv(deduped))
            File(context.filesDir, TXT_FILE).writeText(toTxt(deduped))
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun loadAll(context: Context): List<IPResult> {
        val file = File(context.filesDir, JSON_FILE)
        if (!file.exists()) return emptyList()
        return try {
            val arr = JSONArray(file.readText())
            val list = ArrayList<IPResult>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    IPResult(
                        ip = obj.getString("ip"),
                        ping = obj.optLong("ping", -1),
                        jitter = obj.optLong("jitter", -1),
                        latency = obj.optLong("latency", -1),
                        uploadSpeed = obj.optDouble("uploadSpeed", 0.0),
                        downloadSpeed = obj.optDouble("downloadSpeed", 0.0),
                        timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                        city = obj.optString("city", "Unknown"),
                        isp = obj.optString("isp", "Unknown")
                    )
                )
            }
            dedupeKeepingLast(list)
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    fun clear(context: Context) {
        listOf(JSON_FILE, CSV_FILE, TXT_FILE).forEach { name ->
            runCatching { File(context.filesDir, name).delete() }
        }
    }

    fun toCsv(results: List<IPResult>): String {
        val sb = StringBuilder()
        sb.append("#,IP,Ping (ms),Jitter (ms),Latency (ms),Upload (Mbps),Download (Mbps)\n")
        results.forEachIndexed { index, r ->
            sb.append("${index + 1},${r.ip},${r.ping},${r.jitter},${r.latency},${r.uploadSpeed},${r.downloadSpeed}\n")
        }
        return sb.toString()
    }

    fun toTxt(results: List<IPResult>): String {
        return results.joinToString("\n") { it.ip } + if (results.isNotEmpty()) "\n" else ""
    }
}
