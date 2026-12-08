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

    fun saveAll(context: Context, results: List<IPResult>) {
        try {
            val jsonArray = JSONArray()
            for (r in results) {
                val obj = JSONObject().apply {
                    put("ip", r.ip)
                    put("ping", r.ping)
                    put("jitter", r.jitter)
                    put("latency", r.latency)
                    put("uploadSpeed", r.uploadSpeed)
                    put("downloadSpeed", r.downloadSpeed)
                    put("timestamp", r.timestamp)
                }
                jsonArray.put(obj)
            }
            File(context.filesDir, JSON_FILE).writeText(jsonArray.toString(2))
            File(context.filesDir, CSV_FILE).writeText(toCsv(results))
            File(context.filesDir, TXT_FILE).writeText(toTxt(results))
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
                        timestamp = obj.optLong("timestamp", System.currentTimeMillis())
                    )
                )
            }
            list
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
