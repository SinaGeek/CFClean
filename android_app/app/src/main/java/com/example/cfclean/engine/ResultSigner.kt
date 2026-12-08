package com.example.cfclean.engine

import com.example.cfclean.BuildConfig
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToLong

/**
 * Creates an HMAC-SHA256 signature for every result and for the whole report.
 *
 * This is NOT encryption: the data stays readable. The signature proves that
 * the payload was produced by someone who knows the shared secret. The Worker
 * recomputes the same signature and rejects anything that does not match.
 *
 * The secret is injected at build time from the APP_SIGNING_SECRET environment
 * variable (GitHub secret) and must be identical to the Worker secret set via:
 *   wrangler secret put APP_SIGNING_SECRET
 */
object ResultSigner {

    // U+001F unit separator: safe and identical in Kotlin and JavaScript.
    private const val SEP = "\u001F"
    private const val ALGORITHM = "HmacSHA256"

    fun newNonce(): String = UUID.randomUUID().toString()

    /**
     * Signature for one IP result.
     * Canonical form:
     *   ip SEP city SEP isp SEP ping SEP jitter SEP latency SEP
     *   uploadHundredths SEP downloadHundredths SEP timestamp
     */
    fun signatureForResult(result: IPResult, timestamp: Long): String {
        val canonical = buildString {
            append(result.ip); append(SEP)
            append(result.city); append(SEP)
            append(result.isp); append(SEP)
            append(result.ping); append(SEP)
            append(result.jitter); append(SEP)
            append(result.latency); append(SEP)
            append(toHundredths(result.uploadSpeed)); append(SEP)
            append(toHundredths(result.downloadSpeed)); append(SEP)
            append(timestamp)
        }
        return hmacHex(canonical)
    }

    /**
     * Signature for the whole report, binding the agent, timestamp, nonce and
     * all per-result signatures together so a single result cannot be removed,
     * reordered or swapped without invalidating the report.
     * Canonical form:
     *   agent SEP timestamp SEP nonce SEP sig1 SEP sig2 SEP ...
     */
    fun signatureForBatch(
        agent: String,
        timestamp: Long,
        nonce: String,
        resultSignatures: List<String>
    ): String {
        val canonical = buildString {
            append(agent); append(SEP)
            append(timestamp); append(SEP)
            append(nonce)
            for (signature in resultSignatures) {
                append(SEP); append(signature)
            }
        }
        return hmacHex(canonical)
    }

    /** Rounds to integer hundredths so Kotlin and JavaScript agree exactly. */
    private fun toHundredths(value: Double): Long {
        if (!value.isFinite()) return 0L
        return (value * 100.0).roundToLong()
    }

    private fun hmacHex(input: String): String {
        val secret = BuildConfig.APP_SIGNING_SECRET.ifBlank { "CHANGE_ME_APP_SIGNING_SECRET" }
        val mac = Mac.getInstance(ALGORITHM)
        val key = SecretKeySpec(
            secret.toByteArray(Charsets.UTF_8),
            ALGORITHM
        )
        mac.init(key)
        val bytes = mac.doFinal(input.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val value = b.toInt() and 0xFF
            out.append(HEX[value ushr 4])
            out.append(HEX[value and 0x0F])
        }
        return out.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
