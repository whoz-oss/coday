package io.whozoss.agentos.chatbridge

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.http.HttpHeaders
import java.net.URI

/**
 * Settings of the chat bridge, under `agentos.chat-bridge`; off by default. See agentos/docs/chat-bridge.md.
 *
 * The answer URL lives here and nowhere else: a request cannot choose it. [toString] hides the secrets.
 */
@ConfigurationProperties(prefix = "agentos.chat-bridge")
data class ChatBridgeProperties(
    val enabled: Boolean = false,
    val inboundToken: String = "",
    val signingSecret: String = "",
    val answerUrl: String = "",
    /**
     * Interim, Slack only: every top-level message is its own conversation, and a thread reply under the user's message or under the
     * bot's answer continues it. The first answer is then posted through the proactive API of the bridge, whose URLs are derived from
     * [answerUrl]: it must end in [ANSWERS_PATH]. See `agentos/docs/chat-bridge.md`.
     */
    val slackConversationPerMessage: Boolean = false,
    val signature: SignatureScheme = SignatureScheme(),
    /** Names used in the texts of [ChatBridgeTexts]. */
    val productName: String = "Whoz",
    val assistantName: String = "Astra",
    /** Link of a case on the web: `{caseId}` required, `{namespaceId}` and `{namespaceExternalId}` optional. Empty: no link. */
    val caseLinkTemplate: String = "",
    /** Must stay below the 300 s after which the bridge stops waiting for an answer. */
    val watchTimeoutSeconds: Long = 270,
    val answerTimeoutMs: Long = 5_000,
    val timestampToleranceSeconds: Long = 300,
    val dedupTtlMinutes: Long = 60,
    val dedupMaxEntries: Int = 10_000,
) {
    /** Fails fast, naming the missing or invalid settings. Never prints a value: a secret must not reach a log. */
    fun requireConfigured() {
        val problems =
            buildList {
                if (inboundToken.isBlank()) add("inbound-token is not set")
                when {
                    signingSecret.isBlank() -> add("signing-secret is not set")
                    signingSecret.length < MIN_SIGNING_SECRET_LENGTH ->
                        add("signing-secret is shorter than $MIN_SIGNING_SECRET_LENGTH characters")
                }
                // One credential must not do both jobs: a leaked token would let anyone forge signatures.
                if (inboundToken.isNotBlank() && inboundToken == signingSecret) add("inbound-token must differ from signing-secret")
                when {
                    answerUrl.isBlank() -> add("answer-url is not set")
                    !isHttpUrl(answerUrl) -> add("answer-url is not an http(s) URL")
                    slackConversationPerMessage && !answerUrl.trim().endsWith(ANSWERS_PATH) ->
                        add("answer-url must end with $ANSWERS_PATH when slack-conversation-per-message is true")
                }
                if (!signature.version.matches(ALPHANUMERIC)) add("signature.version must be letters or digits")
                if (signature.algorithm !in SIGNATURE_ALGORITHMS) add("signature.algorithm is not one of ${SIGNATURE_ALGORITHMS.joinToString()}")
                listOf("timestamp-header" to signature.timestampHeader, "signature-header" to signature.signatureHeader).forEach { (setting, name) ->
                    if (!name.matches(HEADER_TOKEN) || name.equals(HttpHeaders.AUTHORIZATION, ignoreCase = true)) {
                        add("signature.$setting is not a valid header name or is Authorization")
                    }
                }
                if (signature.timestampHeader.equals(signature.signatureHeader, ignoreCase = true)) {
                    add("signature.timestamp-header must differ from signature.signature-header")
                }
                if (productName.isBlank()) add("product-name is blank")
                if (assistantName.isBlank()) add("assistant-name is blank")
                // Not parsed as a URI: the braces of a placeholder are not legal URI characters.
                if (caseLinkTemplate.isNotBlank() && !(HTTP_PREFIX.containsMatchIn(caseLinkTemplate) && CASE_ID_PLACEHOLDER in caseLinkTemplate)) {
                    add("case-link-template must be an http(s) URL containing $CASE_ID_PLACEHOLDER")
                }
                if (watchTimeoutSeconds <= 0) add("watch-timeout-seconds must be positive")
            }
        check(problems.isEmpty()) {
            "agentos.chat-bridge.enabled is true but the bridge is not configured: ${problems.joinToString(", ")}"
        }
    }

    private fun isHttpUrl(value: String): Boolean =
        runCatching { URI.create(value.trim()) }
            .map { it.isAbsolute && it.scheme.lowercase() in setOf("http", "https") && !it.host.isNullOrBlank() }
            .getOrDefault(false)

    /**
     * The bridge's signing contract; the defaults are the values of Lumisdata Product API 2.3.0 (`application.yml` repeats
     * them as env-var fallbacks). [version] is embedded in `v0=` and `v0:`, so it is letters or digits only; [algorithm]
     * is limited to [SIGNATURE_ALGORITHMS].
     */
    data class SignatureScheme(
        val version: String = "v0",
        val algorithm: String = "HmacSHA256",
        val timestampHeader: String = "X-Lumisdata-Timestamp",
        val signatureHeader: String = "X-Lumisdata-Signature",
    )

    companion object {
        /** An allowlist, so that a weak digest the JDK offers (MD5, SHA-1) cannot be configured. */
        val SIGNATURE_ALGORITHMS = listOf("HmacSHA256", "HmacSHA384", "HmacSHA512")
        private val ALPHANUMERIC = Regex("^[A-Za-z0-9]+$")
        private val HEADER_TOKEN = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
        const val MIN_SIGNING_SECRET_LENGTH = 32

        /** The path an answer is posted to, and the tail the proactive URLs are derived from. */
        const val ANSWERS_PATH = "/product/answers"
        const val MESSAGES_PATH = "/product/messages"
        const val MESSAGES_STATUS_PATH = "/product/messages/status"
        const val CASE_ID_PLACEHOLDER = "{caseId}"
        private val HTTP_PREFIX = Regex("^https?://[^/\\s]", RegexOption.IGNORE_CASE)
        const val NAMESPACE_ID_PLACEHOLDER = "{namespaceId}"
        const val NAMESPACE_EXTERNAL_ID_PLACEHOLDER = "{namespaceExternalId}"
    }

    /** `<bridge>/product/messages`, derived from [answerUrl]; meaningful only when [slackConversationPerMessage]. */
    val messagesUrl: String get() = answerUrl.trim().removeSuffix(ANSWERS_PATH) + MESSAGES_PATH

    /** `<bridge>/product/messages/status`, derived from [answerUrl]; meaningful only when [slackConversationPerMessage]. */
    val messagesStatusUrl: String get() = answerUrl.trim().removeSuffix(ANSWERS_PATH) + MESSAGES_STATUS_PATH

    /** Hides the token, the secret and the URLs; the case link template is not printed either. */
    override fun toString(): String =
        "ChatBridgeProperties(enabled=$enabled, productName=$productName, assistantName=$assistantName, " +
            "slackConversationPerMessage=$slackConversationPerMessage, inboundToken=<hidden>, signingSecret=<hidden>, answerUrl=<hidden>)"
}
