package com.example.cfclean.data

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader

object IPRepository {
    
    fun loadIPv4(context: Context): List<String> {
        return loadIPsFromAssets(context, "ipv4.txt")
    }
    
    fun loadIPv6(context: Context): List<String> {
        return loadIPsFromAssets(context, "ipv6.txt")
    }
    
    private fun loadIPsFromAssets(context: Context, fileName: String): List<String> {
        return try {
            context.assets.open(fileName).use { inputStream ->
                BufferedReader(InputStreamReader(inputStream)).use { reader ->
                    reader.lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                        .toList()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }
    
    fun expandCIDR(cidr: String): List<String> {
        // Simple CIDR expansion for /24 IPv4
        if (!cidr.contains("/")) return listOf(cidr)
        
        val parts = cidr.split("/")
        if (parts.size != 2) return listOf(cidr)
        
        val prefix = parts[0]
        val mask = parts[1].toIntOrNull() ?: return listOf(cidr)
        
        // For IPv4 /24, expand to individual IPs
        if (mask == 24 && prefix.count { it == '.' } == 3) {
            val baseIP = prefix.substringBeforeLast(".")
            return (1..254).map { "$baseIP.$it" }
        }
        
        // For other masks, return as-is for now
        return listOf(cidr)
    }
    
    fun expandCIDRList(cidrList: List<String>, maxExpand: Int = 1000): List<String> {
        val expanded = mutableListOf<String>()
        for (cidr in cidrList) {
            val ips = expandCIDR(cidr)
            expanded.addAll(ips)
            if (expanded.size >= maxExpand) break
        }
        return expanded.take(maxExpand)
    }
}
