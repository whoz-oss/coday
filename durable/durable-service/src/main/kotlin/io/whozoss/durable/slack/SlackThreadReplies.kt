package io.whozoss.durable.slack

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.agentos.AppToolAnswers
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import org.springframework.stereotype.Component

/**
 * The answer to a feedback message, in its thread: `<integration>__postMessage` with `thread_ts`, as the watch owner, through AgentOS (the
 * bot token stays there). The ONLY place durable writes in a feedback channel, and only for a watch whose routing is ON. [thread] reads
 * the thread back (`<integration>__conversationsReplies`): the author's answer to the one question durable may ask them.
 *
 * The caller sends a reply at most once, so the result says whether sending again is safe: [Result.Refused] (Slack or AgentOS refused it,
 * nothing was posted) may be retried; [Result.Unknown] (no readable answer, AgentOS unreachable) must never be.
 */
@Component
class SlackThreadReplies(
    private val properties: DurableProperties,
    private val tools: AppTools,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) {
    sealed interface Result {
        data class Posted(val ts: String?) : Result

        data class Refused(val error: String) : Result

        data class Unknown(val error: String) : Result
    }

    /** The messages of a thread, or why it could not be read. */
    sealed interface Thread {
        data class Read(val messages: List<JsonNode>) : Thread

        data class Failed(val error: String) : Thread
    }

    /** The replies in the thread of [threadTs] posted after [oldest] (excluded), at most [THREAD_MAX], oldest first; the root is left out. */
    fun thread(namespaceId: String, owner: String?, integration: String?, channel: String, threadTs: String, oldest: String): Thread {
        val name = integration?.trim()?.takeIf { it.isNotEmpty() } ?: settings.current().slackIntegration
        val result = try {
            tools.call(
                namespaceId, owner, "${name}__$REPLIES_TOOL",
                mapOf("channel" to channel, "ts" to threadTs, "oldest" to oldest, "inclusive" to false, "limit" to THREAD_MAX),
            )
        } catch (e: Exception) {
            return Thread.Failed("Slack: ${e.message?.take(200)}")
        }
        if (!result.success) return Thread.Failed("Slack: ${AppToolAnswers.describe(result)}")
        val answer = AppToolAnswers.tree(result) ?: return Thread.Failed("Slack: unreadable thread: ${result.output.take(120)}")
        if (!answer.path("ok").asBoolean(false)) return Thread.Failed("Slack refused to read the thread: ${answer.path("error").asText("unknown_error")}")
        return Thread.Read(answer.path("messages").filter { it.path("ts").asText() != threadTs })
    }

    /**
     * Puts the reaction [name] on a message (`<integration>__reactionsAdd`). Safe to repeat: a reaction already there is [Result.Posted].
     */
    fun react(namespaceId: String, owner: String?, integration: String?, channel: String, ts: String, name: String): Result {
        val tool = (integration?.trim()?.takeIf { it.isNotEmpty() } ?: settings.current().slackIntegration) + "__$REACTION_TOOL"
        val result = try {
            tools.call(namespaceId, owner, tool, mapOf("body" to mapOf("channel" to channel, "timestamp" to ts, "name" to name)))
        } catch (e: Exception) {
            return Result.Unknown("Slack: ${e.message?.take(200)}")
        }
        if (!result.success) {
            val described = "Slack: ${AppToolAnswers.describe(result)}"
            return if (result.errorType in NOT_SENT) Result.Refused(described) else Result.Unknown(described)
        }
        val answer = AppToolAnswers.tree(result) ?: return Result.Unknown("Slack: unreadable answer: ${result.output.take(120)}")
        val error = answer.path("error").asText("")
        if (answer.path("ok").asBoolean(false) || error == "already_reacted") return Result.Posted(null)
        return Result.Refused("Slack refused the reaction: ${error.ifEmpty { "unknown_error" }}")
    }

    /** [integration] blank = the Slack integration of the Admin page. */
    fun reply(namespaceId: String, owner: String?, integration: String?, channel: String, threadTs: String, text: String): Result {
        val name = integration?.trim()?.takeIf { it.isNotEmpty() } ?: settings.current().slackIntegration
        val result = try {
            tools.call(
                namespaceId, owner, "${name}__${settings.current().slackTool}",
                mapOf("body" to mapOf("channel" to channel, "text" to text, "thread_ts" to threadTs, "unfurl_links" to false)),
            )
        } catch (e: Exception) {
            return Result.Unknown("Slack: ${e.message?.take(200)}")
        }
        if (!result.success) {
            val described = "Slack: ${AppToolAnswers.describe(result)}"
            return if (result.errorType in NOT_SENT) Result.Refused(described) else Result.Unknown(described)
        }
        val answer = AppToolAnswers.tree(result) ?: return Result.Unknown("Slack: unreadable answer: ${result.output.take(120)}")
        if (!answer.path("ok").asBoolean(false)) return Result.Refused("Slack refused the reply: ${answer.path("error").asText("unknown_error")}")
        return Result.Posted(answer.path("ts").textValue())
    }

    companion object {
        const val REPLIES_TOOL = "conversationsReplies"
        const val REACTION_TOOL = "reactionsAdd"
        const val THREAD_MAX = 50

        /** AgentOS did not call Slack at all: nothing can have been posted. */
        private val NOT_SENT = setOf(
            AppToolAnswers.TOOL_NOT_AVAILABLE, AppToolAnswers.AUTHORIZATION_REQUIRED, AppToolAnswers.AUTH_MISSING, "NOT_CONFIGURED",
        )
    }
}
