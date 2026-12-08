package com.example.cfclean.data

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.math.BigInteger
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.random.Random

enum class IpScanMode(val label: String) {
    IPV4("IPv4"),
    IPV6("IPv6"),
    BOTH("Both")
}

enum class ScanStrategy(val label: String, val shortLabel: String) {
    RANDOM_SAMPLE("Random Sample", "Random"),
    FULL_IPV4_ENUM("Full IPv4 Enumeration", "Full"),
    BALANCED_SAMPLE("Balanced Sample per Range", "Balanced")
}

object IPRepository {

    fun loadIPv4Cidrs(context: Context): List<String> = loadCidrsFromAssets(context, "ipv4.txt")

    fun loadIPv6Cidrs(context: Context): List<String> = loadCidrsFromAssets(context, "ipv6.txt")

    private fun loadCidrsFromAssets(context: Context, fileName: String): List<String> {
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

    fun filterCidrs(
        cidrs: List<String>,
        includeRaw: String,
        excludeRaw: String
    ): List<String> {
        val includes = includeRaw.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "-" }
        val excludes = excludeRaw.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "-" }

        return cidrs.filter { cidr ->
            val includeOk = if (includes.isEmpty()) true else includes.any { prefix ->
                cidr.startsWith(prefix) || cidr == prefix
            }
            val excludeHit = excludes.any { prefix ->
                cidr.startsWith(prefix) || cidr == prefix
            }
            includeOk && !excludeHit
        }
    }

    /**
     * Generates candidate IP addresses based on scan strategy.
     * Supports random sampling, balanced per-range sampling, or full IPv4 enumeration.
     */
    fun generateCandidateIps(
        cidrs: List<String>,
        strategy: ScanStrategy = ScanStrategy.BALANCED_SAMPLE,
        maxCandidates: Int = 50000,
        ipsPerCidr: Int = 5,
        random: Random = Random.Default
    ): List<String> {
        if (cidrs.isEmpty()) return emptyList()

        return when (strategy) {
            ScanStrategy.FULL_IPV4_ENUM -> {
                // Expand all /24 IPv4 CIDRs fully - can generate millions of IPs
                val allIps = mutableListOf<String>()
                for (cidr in cidrs) {
                    val expanded = expandCidrFully(cidr)
                    allIps.addAll(expanded)
                    if (allIps.size >= maxCandidates) break
                }
                allIps.take(maxCandidates).shuffled(random)
            }

            ScanStrategy.BALANCED_SAMPLE -> {
                // Sample ipsPerCidr from each CIDR for balanced coverage
                val shuffledCidrs = cidrs.shuffled(random)
                val result = LinkedHashSet<String>()
                for (cidr in shuffledCidrs) {
                    for (i in 0 until ipsPerCidr) {
                        if (result.size >= maxCandidates) break
                        val ip = sampleOneIpFromCidr(cidr, random)
                        if (ip != null) result.add(ip)
                    }
                    if (result.size >= maxCandidates) break
                }
                result.toList().shuffled(random)
            }

            ScanStrategy.RANDOM_SAMPLE -> {
                val shuffledCidrs = cidrs.shuffled(random)
                val result = LinkedHashSet<String>()
                val passes = if (shuffledCidrs.size < maxCandidates) {
                    (maxCandidates / shuffledCidrs.size) + 2
                } else {
                    1
                }

                for (pass in 0 until passes) {
                    for (cidr in shuffledCidrs) {
                        if (result.size >= maxCandidates) break
                        val sampled = sampleOneIpFromCidr(cidr, random)
                        if (sampled != null) {
                            result.add(sampled)
                        }
                    }
                    if (result.size >= maxCandidates) break
                }
                result.toList().shuffled(random)
            }
        }
    }

    /**
     * Fully expands a CIDR block into individual IP addresses.
     * For /24 IPv4, this yields 256 IPs per CIDR.
     * Use with caution for large ranges.
     */
    fun expandCidrFully(cidr: String): List<String> {
        val trimmed = cidr.trim()
        if (trimmed.isEmpty()) return emptyList()

        return try {
            if (!trimmed.contains("/")) {
                listOf(InetAddress.getByName(trimmed).hostAddress ?: trimmed)
            } else {
                val parts = trimmed.split("/", limit = 2)
                val baseAddr = InetAddress.getByName(parts[0])
                val prefixLen = parts[1].toIntOrNull() ?: return emptyList()

                if (baseAddr is Inet4Address && prefixLen in 0..32) {
                    val hostBits = 32 - prefixLen
                    val rawBytes = baseAddr.address
                    var baseInt = 0L
                    for (b in rawBytes) {
                        baseInt = (baseInt shl 8) or (b.toLong() and 0xFFL)
                    }
                    val mask = if (prefixLen == 0) 0L else (-1L shl hostBits) and 0xFFFFFFFFL
                    val networkInt = baseInt and mask
                    val totalHosts = 1L shl hostBits

                    // Limit expansion to avoid memory issues on very large ranges
                    if (totalHosts > 65536) {
                        // Return sampled subset if range is too large
                        return emptyList()
                    }

                    (0L until totalHosts).map { offset ->
                        val targetInt = networkInt or offset
                        val outBytes = byteArrayOf(
                            ((targetInt ushr 24) and 0xFF).toByte(),
                            ((targetInt ushr 16) and 0xFF).toByte(),
                            ((targetInt ushr 8) and 0xFF).toByte(),
                            (targetInt and 0xFF).toByte()
                        )
                        InetAddress.getByAddress(outBytes).hostAddress ?: ""
                    }
                } else {
                    emptyList()
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun sampleOneIpFromCidr(cidr: String, random: Random = Random.Default): String? {
        val trimmed = cidr.trim()
        if (trimmed.isEmpty()) return null

        return try {
            if (!trimmed.contains("/")) {
                return InetAddress.getByName(trimmed).hostAddress
            }

            val parts = trimmed.split("/", limit = 2)
            val baseAddr = InetAddress.getByName(parts[0])
            val prefixLen = parts[1].toIntOrNull() ?: return null

            when (baseAddr) {
                is Inet4Address -> {
                    if (prefixLen !in 0..32) return null
                    val hostBits = 32 - prefixLen
                    if (hostBits == 0) return baseAddr.hostAddress

                    val rawBytes = baseAddr.address
                    var baseInt = 0L
                    for (b in rawBytes) {
                        baseInt = (baseInt shl 8) or (b.toLong() and 0xFFL)
                    }
                    val mask = if (prefixLen == 0) 0L else (-1L shl hostBits) and 0xFFFFFFFFL
                    val networkInt = baseInt and mask
                    val totalHosts = 1L shl hostBits

                    val offset = if (totalHosts <= 2L) {
                        random.nextLong(totalHosts)
                    } else {
                        random.nextLong(1L, totalHosts - 1L)
                    }

                    val targetInt = networkInt or offset
                    val outBytes = byteArrayOf(
                        ((targetInt ushr 24) and 0xFF).toByte(),
                        ((targetInt ushr 16) and 0xFF).toByte(),
                        ((targetInt ushr 8) and 0xFF).toByte(),
                        (targetInt and 0xFF).toByte()
                    )
                    InetAddress.getByAddress(outBytes).hostAddress
                }

                is Inet6Address -> {
                    if (prefixLen !in 0..128) return null
                    val hostBits = 128 - prefixLen
                    if (hostBits == 0) return baseAddr.hostAddress

                    val baseBig = BigInteger(1, baseAddr.address)
                    val networkMask = BigInteger.ONE.shiftLeft(128)
                        .subtract(BigInteger.ONE)
                        .shiftRight(hostBits)
                        .shiftLeft(hostBits)
                    val networkBig = baseBig.and(networkMask)

                    val randBytes = ByteArray((hostBits + 7) / 8)
                    random.nextBytes(randBytes)
                    val randBig = BigInteger(1, randBytes)
                    val hostMask = BigInteger.ONE.shiftLeft(hostBits).subtract(BigInteger.ONE)
                    var hostOffset = randBig.and(hostMask)
                    if (hostOffset == BigInteger.ZERO && hostBits > 1) {
                        hostOffset = BigInteger.ONE
                    }

                    val targetBig = networkBig.or(hostOffset)
                    val raw = targetBig.toByteArray()
                    val outBytes = ByteArray(16)
                    val srcPos = if (raw.size > 16) raw.size - 16 else 0
                    val copyLen = minOf(raw.size, 16)
                    System.arraycopy(raw, srcPos, outBytes, 16 - copyLen, copyLen)
                    InetAddress.getByAddress(outBytes).hostAddress
                }

                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}
