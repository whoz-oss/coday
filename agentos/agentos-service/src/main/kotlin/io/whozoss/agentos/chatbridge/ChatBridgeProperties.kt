package io.whozoss.agentos.chatbridge

import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.util.UUID

/**
 * Settings of the chat bridge, under `agentos.chat-bridge`; off by default. See agentos/docs/chat-bridge.md.
 *
 * The namespace, the agent and the answer URL live here and nowhere else: a request cannot choose them. [toString]
 * hides the secrets so that no log line leaks them.
 */
@ConfigurationProperties(prefix = "agentos.chat-bridge")
data class ChatBridgeProperties(
    val enabled: Boolean = false,
    val inboundToken: String = "",
    val signingSecret: String = "",
    val answerUrl: String = "",
    val namespaceId: UUID? = null,
    val agentName: String = "",
    /** Origin of the web app: when set, answers that point to the web carry the case link. */
    val webBaseUrl: String = "",
    /** Must stay below the 300 s after which the bridge stops waiting for an answer. */
    val watchTimeoutSeconds: Long = 270,
    val answerTimeoutMs: Long = 5_000,
    val timestampToleranceSeconds: Long = 300,
    val dedupTtlMinutes: Long = 60,
    val dedupMaxEntries: Int = 10_000,
) {
    /**
     * Fails fast, naming the missing or invalid settings. Never prints a value: a secret must not reach a log through
     * this error.
     */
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
                if (namespaceId == null) add("namespace-id is not set")
                if (agentName.isBlank()) add("agent-name is not set")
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
    }

    /** Hides the token, the secret and the URL: this object is the one most likely to be printed by mistake. */
    override fun toString(): String =
        "ChatBridgeProperties(enabled=$enabled, namespaceId=$namespaceId, agentName=$agentName, " +
            "inboundToken=<hidden>, signingSecret=<hidden>, answerUrl=<hidden>)"
}
