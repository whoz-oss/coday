package io.whozoss.agentos.chatbridge

import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Authentication of the chat bridge in both directions: a request or an answer is signed `v0=` + lowercase hex of
 * `HMAC-SHA256(secret, "v0:" + timestamp + ":" + rawBody)`, over the body exactly as sent. All secret comparisons are
 * constant-time ([MessageDigest.isEqual]) and a blank secret never matches (fail closed).
 */
object ChatBridgeSignature {
    /** Wire names of the third-party bridge: its contract, not ours; they never change with our naming. */
    const val TIMESTAMP_HEADER = "X-Lumisdata-Timestamp"
    const val SIGNATURE_HEADER = "X-Lumisdata-Signature"

    private const val VERSION = "v0"
    private const val VERSION_PREFIX = "$VERSION="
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
        mac.update("$VERSION:$timestamp:".toByteArray(Charsets.UTF_8))
        mac.update(rawBody)
        return VERSION_PREFIX + HexFormat.of().formatHex(mac.doFinal())
    }

    /**
     * Whether [signatureHeader] signs [rawBody] at [timestampHeader], which must be within [toleranceSeconds] of [now]
     * either way. Any missing or malformed input gives false.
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
     * Whether [authorizationHeader] is `Bearer ` + [expected]. A blank [expected] never matches, so an unset token
     * cannot be guessed.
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
