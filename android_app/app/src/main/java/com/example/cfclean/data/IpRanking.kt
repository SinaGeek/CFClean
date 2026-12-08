package com.example.cfclean.data

import com.example.cfclean.engine.IPResult

/**
 * Orders saved IPs by a composite performance score.
 *
 * Each IP receives a rank for every metric (1 = best):
 *  - ping, jitter and latency: lower is better
 *  - upload and download speed: higher is better
 *
 * The composite score is the sum of those ranks, so the lowest score wins.
 * Missing / failed measurements (<= 0) are treated as the worst value.
 */
object IpRanking {

    private data class RankEntry(
        val index: Int,
        val value: Double,
        val missing: Boolean
    )

    fun compositeScores(results: List<IPResult>): IntArray {
        if (results.isEmpty()) return IntArray(0)
        val ping = ranks(results, { it.ping.toDouble() }, higherIsBetter = false)
        val jitter = ranks(results, { it.jitter.toDouble() }, higherIsBetter = false)
        val latency = ranks(results, { it.latency.toDouble() }, higherIsBetter = false)
        val upload = ranks(results, { it.uploadSpeed }, higherIsBetter = true)
        val download = ranks(results, { it.downloadSpeed }, higherIsBetter = true)
        return IntArray(results.size) {
            ping[it] + jitter[it] + latency[it] + upload[it] + download[it]
        }
    }

    /**
     * Returns the list with the best [topN] IPs first (sorted by composite score)
     * followed by the remaining IPs in their original (user) order.
     */
    fun orderForDisplay(results: List<IPResult>, topN: Int = 20): List<IPResult> {
        if (results.size <= 1) return results

        val scores = compositeScores(results)
        val prioritizedCount = topN.coerceIn(1, results.size)
        val prioritized = results.indices
            .sortedWith(compareBy({ scores[it] }, { it }))
            .take(prioritizedCount)
        val prioritizedIps = prioritized.map { results[it].ip }.toHashSet()

        val ordered = ArrayList<IPResult>(results.size)
        prioritized.forEach { ordered.add(results[it]) }
        results.forEach { if (it.ip !in prioritizedIps) ordered.add(it) }
        return ordered
    }

    /**
     * Ranks every result 1..n for the given selector (1 = best).
     * Missing / zero values always receive the worst rank (n).
     */
    private inline fun ranks(
        results: List<IPResult>,
        crossinline selector: (IPResult) -> Double,
        higherIsBetter: Boolean
    ): IntArray {
        val n = results.size
        val ranks = IntArray(n)
        if (n == 0) return ranks

        val entries = ArrayList<RankEntry>(n)
        results.forEachIndexed { index, result ->
            val raw = selector(result)
            val missing = raw.isNaN() || raw.isInfinite() || raw <= 0.0
            entries.add(RankEntry(index, if (missing) 0.0 else raw, missing))
        }

        val sorted = entries.sortedWith { a, b ->
            when {
                a.missing != b.missing -> if (a.missing) 1 else -1
                higherIsBetter -> b.value.compareTo(a.value)
                else -> a.value.compareTo(b.value)
            }
        }

        var currentRank = 1
        var previous: RankEntry? = null
        sorted.forEachIndexed { position, entry ->
            val tied = previous != null &&
                !entry.missing &&
                !previous!!.missing &&
                entry.value == previous!!.value
            currentRank = if (tied) currentRank else position + 1
            ranks[entry.index] = if (entry.missing) n else currentRank
            previous = entry
        }
        return ranks
    }
}
