package io.whozoss.durable.slack

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.agentos.AgentOsAppTools
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import org.springframework.stereotype.Component

/** A Slack read that failed, with what to do about it. Always fails the inspect or the sweep: never an empty success. */
class SlackReadException(val errorType: String?, message: String) : IllegalStateException(message)

/**
 * Reading a Slack channel through the AgentOS `HTTP_API` integration `SLACK` (spec `agentos-config/specs/slack-chat.yaml`), as the watch
 * owner: `POST /api/apps/tool-calls`, tool `<integration>__conversationsHistory`, payload = the query parameters by name. The bot token stays
 * in AgentOS (`SLACK_BOT_TOKEN`, scope `channels:history`, or `groups:history` for a private channel, and the bot invited in the channel).
 *
 * Read only: nothing here writes to Slack (the notifier is the only writer of durable, and never to a feedback channel in this lot).
 */
@Component
class SlackReader(
    private val properties: DurableProperties,
    private val tools: AppTools,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) {
    private val mapper = ObjectMapper()

    private fun integration() = settings.current().slackIntegration

    /** One page of `conversations.history`: newest first, as Slack returns it. */
    data class HistoryPage(val messages: List<JsonNode>, val hasMore: Boolean, val nextCursor: String?)

    /** The root messages of [channel] posted after [oldest] (a Slack `ts`, excluded), one page of at most [limit]. */
    fun history(
        namespaceId: String,
        user: String?,
        channel: String,
        oldest: String?,
        limit: Int,
        cursor: String?,
        latest: String? = null,
    ): HistoryPage {
        val action = "read the history of channel $channel"
        val payload = buildMap<String, Any?> {
            put("channel", channel)
            put("limit", limit.coerceIn(1, MAX_PAGE))
            put("inclusive", false)
            oldest?.let { put("oldest", it) }
            latest?.let { put("latest", it) }
            cursor?.takeIf { it.isNotBlank() }?.let { put("cursor", it) }
        }
        val result = tools.call(namespaceId, user, "${integration()}__$HISTORY_TOOL", payload)
        if (!result.success) throw SlackReadException(result.errorType, describe(action, result.errorType, detailOf(result)))
        val node = parse(result) ?: throw SlackReadException(UNREADABLE, "Slack: unreadable answer to $action: ${result.output.take(120)}")
        if (!node.path("ok").asBoolean(false)) {
            val error = node.path("error").asText("unknown_error")
            throw SlackReadException(error, describe(action, error, error))
        }
        val messages = node.path("messages")
        if (!messages.isArray) throw SlackReadException(UNREADABLE, "Slack: unexpected answer to $action: no 'messages' array")
        return HistoryPage(
            messages = messages.toList(),
            hasMore = node.path("has_more").asBoolean(false),
            nextCursor = node.path("response_metadata").path("next_cursor").asText("").ifBlank { null },
        )
    }

    private fun parse(result: AppToolResult): JsonNode? {
        result.structuredOutput?.takeIf { it.isObject }?.let { return it }
        val text = result.output.trim()
        if (TRUNCATION_MARKER in text) {
            throw SlackReadException(
                UNREADABLE,
                "Slack: the answer was cut by AgentOS: raise maxResponseChars of $HISTORY_TOOL in the ${integration()} integration",
            )
        }
        return runCatching { mapper.readTree(text) }.getOrNull()?.takeIf { it.isObject }
    }

    private fun detailOf(result: AppToolResult): String =
        (result.errorMessage ?: result.output.takeIf { it.isNotBlank() })?.take(300) ?: "no detail"

    /** One actionable line: what failed, the error, and what to check. */
    private fun describe(action: String, type: String?, detail: String): String {
        val hint = when (type) {
            "TOOL_NOT_AVAILABLE" ->
                "the integration ${integration()} has no $HISTORY_TOOL operation in this namespace, or the coday-durable app is not granted it " +
                    "(agentos.apps.registrations)"
            "AUTHORIZATION_REQUIRED", "AUTH_MISSING", "UNAUTHORIZED", "invalid_auth", "not_authed" ->
                "the SLACK_BOT_TOKEN Auth Setting is missing or refused"
            "missing_scope" -> "the Slack app lacks channels:history (groups:history for a private channel): a workspace admin must add it"
            "not_in_channel" -> "invite the bot in the channel (/invite @<bot>)"
            "channel_not_found" -> "unknown channel id, or a private channel the bot is not in"
            "ratelimited" -> "Slack rate limit: read again at the next sweep"
            AgentOsAppTools.UNREACHABLE -> "AgentOS is unreachable"
            else -> null
        }
        return "Slack: could not $action${type?.let { " ($it)" }.orEmpty()}: $detail" + (hint?.let { " — $it" }.orEmpty())
    }

    companion object {
        const val HISTORY_TOOL = "conversationsHistory"
        const val UNREADABLE = "UNREADABLE_ANSWER"
        const val MAX_PAGE = 200
        private const val TRUNCATION_MARKER = "[truncated:"
    }
}
