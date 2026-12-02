package io.whozoss.agentos.lumisdata

import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Authentication of the Lumisdata bridge, in both directions: pure functions, no state.
 *
 * A request is signed `v0=` followed by the lowercase hex of `HMAC-SHA256(secret, "v0:" + timestamp + ":" + rawBody)`,
 * with the timestamp in epoch seconds and the body exactly as sent. The answers AgentOS posts back are signed the same
 * way with the same secret.
 *
 * Every comparison of a secret goes through [MessageDigest.isEqual], and an empty secret never matches (fail closed).
 */
object LumisdataSignature {
    const val TIMESTAMP_HEADER = "X-Lumisdata-Timestamp"
    const val SIGNATURE_HEADER = "X-Lumisdata-Signature"

    private const val VERSION_PREFIX = "v0="
    private const val BEARER_PREFIX = "Bearer "
    private const val ALGORITHM = "HmacSHA256"

    /** The signature of [rawBody] sent at [timestamp], `v0=` included. */
    fun sign(
        secret: String,
        timestamp: String,
        rawBody: ByteArray,
    ): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), ALGORITHM))
        mac.update("v0:$timestamp:".toByteArray(Charsets.UTF_8))
        mac.update(rawBody)
        return VERSION_PREFIX + HexFormat.of().formatHex(mac.doFinal())
    }

    /**
     * Whether [signatureHeader] is the signature of [rawBody] at the time [timestampHeader] says, and that time is within
     * [toleranceSeconds] of [now], in either direction. A missing, blank or non-numeric header, a missing `v0=` prefix
     * and an empty [secret] all give false.
     */
    fun verify(
        secret: String,
        timestampHeader: String?,
        signatureHeader: String?,
        rawBody: ByteArray,
        now: Instant,
        toleranceSeconds: Long,
    ): Boolean {
        val timestampText = timestampHeader?.trim().orEmpty()
        val timestamp = timestampText.toLongOrNull()
        val provided = signatureHeader?.trim().orEmpty()
        return when {
            secret.isBlank() || timestamp == null || !provided.startsWith(VERSION_PREFIX) -> false
            timestamp < now.epochSecond - toleranceSeconds || timestamp > now.epochSecond + toleranceSeconds -> false
            else ->
                MessageDigest.isEqual(
                    sign(secret, timestampText, rawBody).toByteArray(Charsets.UTF_8),
                    provided.toByteArray(Charsets.UTF_8),
                )
        }
    }

    /**
     * Whether [authorizationHeader] is `Bearer ` followed by the [expected] token. A blank [expected] token never
     * matches, so an unconfigured token cannot be guessed by sending nothing.
     */
    fun tokenMatches(
        expected: String,
        authorizationHeader: String?,
    ): Boolean {
        val presented =
            authorizationHeader
                ?.trim()
                ?.takeIf { it.startsWith(BEARER_PREFIX, ignoreCase = true) }
                ?.substring(BEARER_PREFIX.length)
                ?.trim()
        return expected.isNotBlank() &&
            presented != null &&
            MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), presented.toByteArray(Charsets.UTF_8))
    }
}
