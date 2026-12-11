package io.whozoss.agentos.chatbridge

import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Authentication of the chat bridge in both directions: a request or an answer is signed `<version>=` + lowercase hex of
 * `HMAC(secret, "<version>:" + timestamp + ":" + rawBody)`, over the body exactly as sent, with the version and the
 * algorithm of the [ChatBridgeProperties.SignatureScheme] (default `v0`, HMAC-SHA256). All secret comparisons are
 * constant-time ([MessageDigest.isEqual]) and a blank secret never matches (fail closed).
 *
 * The scheme covers the version label, the algorithm and the header names. A bridge version that changes how the signed
 * text is composed still needs a code change here.
 */
object ChatBridgeSignature {
    private const val BEARER_PREFIX = "Bearer "

    /** The signature of [rawBody] sent at [timestamp], version prefix included. */
    fun sign(
        scheme: ChatBridgeProperties.SignatureScheme,
        secret: String,
        timestamp: String,
        rawBody: ByteArray,
    ): String {
        val mac = Mac.getInstance(scheme.algorithm)
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), scheme.algorithm))
        mac.update("${scheme.version}:$timestamp:".toByteArray(Charsets.UTF_8))
        mac.update(rawBody)
        return "${scheme.version}=" + HexFormat.of().formatHex(mac.doFinal())
    }

    /**
     * Whether [signatureHeader] signs [rawBody] at [timestampHeader], which must be within [toleranceSeconds] of [now]
     * either way. Any missing or malformed input gives false.
     */
    fun verify(
        scheme: ChatBridgeProperties.SignatureScheme,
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
            secret.isBlank() || timestamp == null || !provided.startsWith("${scheme.version}=") -> false
            timestamp < now.epochSecond - toleranceSeconds || timestamp > now.epochSecond + toleranceSeconds -> false
            else ->
                MessageDigest.isEqual(
                    sign(scheme, secret, timestampText, rawBody).toByteArray(Charsets.UTF_8),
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
