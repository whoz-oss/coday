package io.whozoss.agentos.chatbridge

import org.springframework.boot.context.properties.ConfigurationProperties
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

    companion object {
        const val MIN_SIGNING_SECRET_LENGTH = 32
        const val CASE_ID_PLACEHOLDER = "{caseId}"
        private val HTTP_PREFIX = Regex("^https?://[^/\\s]", RegexOption.IGNORE_CASE)
        const val NAMESPACE_ID_PLACEHOLDER = "{namespaceId}"
        const val NAMESPACE_EXTERNAL_ID_PLACEHOLDER = "{namespaceExternalId}"
    }

    /** Hides the token, the secret and the URLs; the case link template is not printed either. */
    override fun toString(): String =
        "ChatBridgeProperties(enabled=$enabled, productName=$productName, assistantName=$assistantName, " +
            "inboundToken=<hidden>, signingSecret=<hidden>, answerUrl=<hidden>)"
}
