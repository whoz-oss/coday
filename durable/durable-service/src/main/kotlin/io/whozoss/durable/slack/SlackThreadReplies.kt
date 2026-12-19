package io.whozoss.durable.slack

import io.whozoss.durable.agentos.AppToolAnswers
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import org.springframework.stereotype.Component

/**
 * The answer to a feedback message, in its thread: `<integration>__postMessage` with `thread_ts`, as the watch owner, through AgentOS (the
 * bot token stays there). The ONLY place durable writes in a feedback channel, and only for a watch whose routing is ON.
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
        /** AgentOS did not call Slack at all: nothing can have been posted. */
        private val NOT_SENT = setOf(
            AppToolAnswers.TOOL_NOT_AVAILABLE, AppToolAnswers.AUTHORIZATION_REQUIRED, AppToolAnswers.AUTH_MISSING, "NOT_CONFIGURED",
        )
    }
}
