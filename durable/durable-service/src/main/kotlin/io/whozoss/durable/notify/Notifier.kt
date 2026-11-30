package io.whozoss.durable.notify

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.agentos.AppToolAnswers
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import mu.KLogging
import org.springframework.stereotype.Component

/** Outgoing notifications. Sent by code (not by the agent), so the audit can rely on them. */
interface Notifier {
    /** Returns true when the message was delivered (or deliberately logged only). */
    fun send(channel: String?, text: String): Boolean

    /**
     * [send] for a watch: [namespaceId] and [owner] are the watch's, the namespace and the identity a message goes out as when Slack is
     * reached through AgentOS. A notifier that does not need them keeps this default.
     */
    fun send(channel: String?, text: String, namespaceId: String?, owner: String?): Boolean = send(channel, text)
}

/**
 * Slack `chat.postMessage` through the AgentOS integration selected in [DurableSettingsService]. The token stays in AgentOS.
 * Missing integration or credentials are logged as a handled notification; an explicit Slack refusal remains retryable.
 */
@Component
class SlackNotifier(
    properties: DurableProperties,
    @Suppress("UNUSED_PARAMETER") mapper: ObjectMapper,
    private val appTools: AppTools? = null,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) : Notifier {
    override fun send(channel: String?, text: String): Boolean = send(channel, text, null, null)

    override fun send(channel: String?, text: String, namespaceId: String?, owner: String?): Boolean {
        if (channel.isNullOrBlank()) {
            logger.info { "[Slack] (not sent, no channel) $text" }
            return true
        }
        if (appTools == null || namespaceId.isNullOrBlank()) {
            logger.info { "[Slack] (not sent, no way to reach the AgentOS ${settings.current().slackIntegration} integration) $text" }
            return true
        }
        return sendThroughAgentOs(appTools, namespaceId, owner, channel, text)
    }

    /** `SLACK__postMessage` (payload `{body: {channel, text, unfurl_links}}`): Slack answers 200 with `{ok, error}`, `ok` is what counts. */
    private fun sendThroughAgentOs(tools: AppTools, namespaceId: String, owner: String?, channel: String, text: String): Boolean {
        val result = tools.call(
            namespaceId, owner, "${settings.current().slackIntegration}__${settings.current().slackTool}",
            mapOf("body" to mapOf("channel" to channel, "text" to text, "unfurl_links" to false)),
        )
        if (!result.success) {
            if (result.errorType in NOT_SET_UP) {
                logger.warn { "[Slack] (not sent, ${settings.current().slackIntegration} is not set up for $owner: ${AppToolAnswers.describe(result)}) $text" }
                return true
            }
            logger.warn { "[Slack] ${settings.current().slackTool} through AgentOS failed: ${AppToolAnswers.describe(result)}" }
            return false
        }
        val answer = AppToolAnswers.tree(result)
        val ok = answer?.path("ok")?.asBoolean(false) == true
        if (!ok) logger.warn { "[Slack] ${settings.current().slackTool} refused: ${answer?.path("error")?.asText() ?: "unreadable answer: ${result.output.take(120)}"}" }
        return ok
    }

    companion object : KLogging() {
        /** AgentOS did not run the tool because Slack is not set up for that owner or namespace: not a failure of the pipeline. */
        private val NOT_SET_UP = setOf(
            AppToolAnswers.TOOL_NOT_AVAILABLE, AppToolAnswers.AUTHORIZATION_REQUIRED, AppToolAnswers.AUTH_MISSING, "NOT_CONFIGURED",
        )
    }
}
