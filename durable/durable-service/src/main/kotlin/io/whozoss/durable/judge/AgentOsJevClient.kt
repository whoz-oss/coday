package io.whozoss.durable.judge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.whozoss.durable.agentos.AppToolAnswers
import io.whozoss.durable.agentos.AppTools
import kotlin.math.min
import kotlin.math.pow

/**
 * jev through the AgentOS `JEV` HTTP_API integration (agentos-config/integrations/JEV.yaml), as an app tool call run for the watch owner:
 * the endpoint and the API key (Auth Setting `JEV_API_KEY`) are AgentOS', coday-durable holds neither. The request body is the very one the
 * direct [JevClient] sends and the answer goes through the same validation, so a broken answer is rejected whatever the route.
 *
 * The integration must answer in JSON (`responseFormat: json`) and keep the whole envelope (`maxResponseChars`): a YAML or a cut answer
 * is read when it is whole, and refused (never guessed at) when it is not. Rate limits and server errors of the target are retried like
 * the direct client does.
 */
class AgentOsJevClient(
    private val tools: AppTools,
    private val mapper: ObjectMapper,
    private val integration: String,
    /** `ask` (System One) or `askChat` (a gateway's chat completions). */
    private val operation: String,
    private val retryDelayMs: Long = 500,
) {
    private val chat = operation == ASK_CHAT

    fun ask(namespaceId: String, owner: String?, model: String, state: JsonNode, questions: ObjectNode): JevResult {
        val payload = mapOf<String, Any?>("body" to JevClient.requestBody(mapper, chat, model, state, questions))
        for (attempt in 1..MAX_ATTEMPTS) {
            val answer = tools.call(namespaceId, owner, "${integration}__$operation", payload)
            if (!answer.success) {
                if (answer.errorType in RETRYABLE && attempt < MAX_ATTEMPTS) {
                    Thread.sleep(min(8_000L, (retryDelayMs * 2.0.pow(attempt - 1)).toLong()))
                    continue
                }
                val hint = when (answer.errorType) {
                    AppToolAnswers.TOOL_NOT_AVAILABLE -> " The integration $integration is not installed in this namespace, or the coday-durable app is not granted it."
                    AppToolAnswers.AUTHORIZATION_REQUIRED, AppToolAnswers.AUTH_MISSING -> " The JEV_API_KEY Auth Setting is missing for the watch owner."
                    "UNAUTHORIZED" -> " Check the JEV_API_KEY Auth Setting."
                    "FORBIDDEN" -> " The key may not be allowed to use this model."
                    else -> ""
                }
                error("jev through AgentOS failed (${AppToolAnswers.describe(answer)}).$hint")
            }
            val json = AppToolAnswers.tree(answer)
                ?: throw JevContractException("Invalid response JSON (empty, cut by maxResponseChars, or not JSON): set responseFormat json on the $integration integration.")
            return JevClient.parse(mapper, chat, json, questions)
        }
        error("jev retries exhausted")
    }

    companion object {
        const val ASK_CHAT = "askChat"
        private const val MAX_ATTEMPTS = 3
        private val RETRYABLE = setOf("RATE_LIMITED", "HTTP_SERVER_ERROR")
    }
}
