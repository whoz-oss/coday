package io.whozoss.durable.agentos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper

/**
 * Reads the answer of an `HTTP_API` app tool call (Slack, jev, Factory...) as a tree. AgentOS renders the JSON body of the target either as
 * JSON (`responseFormat: json` of the integration) or, by default, as YAML, with a leading `Created` / `Accepted` line for a 201 / 202:
 * all of them are read. An answer AgentOS cut (`maxResponseChars`) is never guessed at: it reads as no answer.
 */
object AppToolAnswers {
    const val TOOL_NOT_AVAILABLE = "TOOL_NOT_AVAILABLE"
    const val AUTHORIZATION_REQUIRED = "AUTHORIZATION_REQUIRED"
    const val AUTH_MISSING = "AUTH_MISSING"

    private const val TRUNCATION_MARKER = "[truncated:"
    private val json = ObjectMapper()
    private val yaml = YAMLMapper()
    private val STATUS_LINE = Regex("^(Created|Accepted|No content)[ \\t]*\\r?\\n")

    /** The object or array the tool answered, or null when it answered anything else (empty, cut, not JSON nor YAML). */
    fun tree(result: AppToolResult): JsonNode? {
        result.structuredOutput?.takeIf { it.isObject || it.isArray }?.let { return it }
        val raw = result.output.trim()
        val text = STATUS_LINE.find(raw)?.let { raw.removeRange(it.range).trim() } ?: raw
        if (text.isEmpty() || TRUNCATION_MARKER in text) return null
        if (text.startsWith("{") || text.startsWith("[")) {
            runCatching { json.readTree(text) }.getOrNull()?.takeIf { it.isObject || it.isArray }?.let { return it }
        }
        return runCatching { yaml.readTree(text) }.getOrNull()?.takeIf { it.isObject || it.isArray }
    }

    /** Why the call failed, on one line: AgentOS' error type and message. */
    fun describe(result: AppToolResult): String =
        listOfNotNull(result.errorType, result.errorMessage ?: result.output.takeIf { it.isNotBlank() }).joinToString(": ").take(300)
}
