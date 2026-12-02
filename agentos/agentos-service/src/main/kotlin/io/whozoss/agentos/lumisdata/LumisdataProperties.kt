package io.whozoss.agentos.lumisdata

import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.util.UUID

/**
 * Configuration of the Lumisdata chat bridge (Slack or Teams to a new Astra case), under `agentos.lumisdata`.
 *
 * The feature is off by default: nothing of this package exists in the application until [enabled] is true.
 * Everything the bridge must not choose lives here: the namespace and the agent of the case, and the URL the answers
 * go to. The request only carries a message and the email of its author.
 *
 * | Property | Env var | Default | Description |
 * |---|---|---|---|
 * | `enabled` | `AGENTOS_LUMISDATA_ENABLED` | false | Switches the whole feature on |
 * | `inbound-token` | `AGENTOS_LUMISDATA_INBOUND_TOKEN` | empty | Bearer token the bridge sends (Product tab, scheme BEARER) |
 * | `signing-secret` | `AGENTOS_LUMISDATA_SIGNING_SECRET` | empty | HMAC secret: verifies the requests, signs the answers |
 * | `answer-url` | `AGENTOS_LUMISDATA_ANSWER_URL` | empty | Full URL of the answers endpoint of the bridge |
 * | `namespace-id` | `AGENTOS_LUMISDATA_NAMESPACE_ID` | empty | Namespace the cases are created in |
 * | `agent-name` | `AGENTOS_LUMISDATA_AGENT_NAME` | empty | Agent that answers |
 * | `web-base-url` | `AGENTOS_LUMISDATA_WEB_BASE_URL` | empty | Origin of the web app, to link a case in the answers |
 *
 * Secrets come from the environment only, never from a committed file. [toString] hides them, so that a log line or an
 * error message that prints this object never leaks them.
 */
@ConfigurationProperties(prefix = "agentos.lumisdata")
data class LumisdataProperties(
    val enabled: Boolean = false,
    /** Bearer token the bridge sends with every event. */
    val inboundToken: String = "",
    /** Shared HMAC secret: verifies the events received, signs the answers sent. */
    val signingSecret: String = "",
    /** Full URL the answers are posted to, for example `https://bridge.example.com/product/answers`. */
    val answerUrl: String = "",
    /** Namespace of every case the bridge creates. */
    val namespaceId: UUID? = null,
    /** Agent that answers the messages. */
    val agentName: String = "",
    /** Optional origin of the AgentOS web app: when set, the answers link the case on the web. */
    val webBaseUrl: String = "",
    /** How long a case is watched for its outcome. Must stay below the 300 s after which the bridge stops waiting. */
    val watchTimeoutSeconds: Long = 270,
    /** Connect and response timeout of the call that posts an answer. */
    val answerTimeoutMs: Long = 5_000,
    /** Largest gap accepted between the timestamp of a request and now. */
    val timestampToleranceSeconds: Long = 300,
    /** How long an event id is remembered to answer a repeat only once. */
    val dedupTtlMinutes: Long = 60,
    /** Most event ids remembered at once; the oldest go first. */
    val dedupMaxEntries: Int = 10_000,
) {
    /**
     * Fails fast, naming the missing or invalid settings, when the feature is enabled but not fully configured.
     * Never prints a value: a secret must not reach a log through a configuration error.
     */
    fun requireConfigured() {
        val problems =
            buildList {
                if (inboundToken.isBlank()) add("inbound-token is not set")
                if (signingSecret.isBlank()) add("signing-secret is not set")
                when {
                    answerUrl.isBlank() -> add("answer-url is not set")
                    !isHttpUrl(answerUrl) -> add("answer-url is not an http(s) URL")
                }
                if (namespaceId == null) add("namespace-id is not set")
                if (agentName.isBlank()) add("agent-name is not set")
                if (watchTimeoutSeconds <= 0) add("watch-timeout-seconds must be positive")
            }
        check(problems.isEmpty()) {
            "agentos.lumisdata.enabled is true but the bridge is not configured: ${problems.joinToString(", ")}"
        }
    }

    private fun isHttpUrl(value: String): Boolean =
        runCatching { URI.create(value.trim()) }
            .map { it.isAbsolute && it.scheme.lowercase() in setOf("http", "https") && !it.host.isNullOrBlank() }
            .getOrDefault(false)

    /** Hides the token and the secret: this object is the one most likely to be printed by mistake. */
    override fun toString(): String =
        "LumisdataProperties(enabled=$enabled, namespaceId=$namespaceId, agentName=$agentName, " +
            "inboundToken=<hidden>, signingSecret=<hidden>, answerUrl=<hidden>)"
}
