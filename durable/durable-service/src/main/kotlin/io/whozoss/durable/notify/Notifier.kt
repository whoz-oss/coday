package io.whozoss.durable.notify

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.agentos.AppToolAnswers
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import mu.KLogging
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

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
 * Slack `chat.postMessage`. Two routes, picked by `durable.slack.mode`: coday-durable's own bot token (`durable.slack.bot-token`, direct call
 * to Slack), or the AgentOS `SLACK` integration (app tool call `SLACK__postMessage` as the watch owner, Auth Setting `SLACK_BOT_TOKEN` held by
 * AgentOS, see agentos-config/integrations/SLACK.yaml). `auto` (default) uses the token when there is one, AgentOS otherwise.
 *
 * The pipeline never fails because Slack is not set up: without a channel, or when the AgentOS integration is not installed, not granted or has
 * no credential for the owner, the message is only logged (and reported as handled). A message Slack itself refuses, or a transport failure,
 * is reported as not delivered: the action stays planned and is sent again by the next sweep.
 */
@Component
class SlackNotifier(
    properties: DurableProperties,
    private val mapper: ObjectMapper,
    private val appTools: AppTools? = null,
) : Notifier {
    private val props = properties.slack

    private val rest: RestClient by lazy {
        RestClient.builder()
            .baseUrl(props.apiUrl.trimEnd('/'))
            .defaultHeader("Authorization", "Bearer ${props.botToken}")
            .build()
    }

    override fun send(channel: String?, text: String): Boolean = send(channel, text, null, null)

    override fun send(channel: String?, text: String, namespaceId: String?, owner: String?): Boolean {
        if (channel.isNullOrBlank()) {
            logger.info { "[Slack] (not sent, no channel) $text" }
            return true
        }
        if (props.useApi) {
            if (!props.configured) {
                logger.info { "[Slack] (not sent, no token) $text" }
                return true
            }
            return sendDirect(channel, text)
        }
        if (appTools == null || namespaceId.isNullOrBlank()) {
            logger.info { "[Slack] (not sent, no way to reach the AgentOS ${props.integration} integration) $text" }
            return true
        }
        return sendThroughAgentOs(appTools, namespaceId, owner, channel, text)
    }

    private fun sendDirect(channel: String, text: String): Boolean = try {
        val body = mapper.createObjectNode().put("channel", channel).put("text", text).put("unfurl_links", false)
        val response = rest.post().uri("/chat.postMessage")
            .contentType(MediaType.APPLICATION_JSON)
            .body(body)
            .retrieve()
            .body(JsonNode::class.java)
        val ok = response?.path("ok")?.asBoolean(false) == true
        if (!ok) logger.warn { "[Slack] chat.postMessage refused: ${response?.path("error")?.asText()}" }
        ok
    } catch (e: Exception) {
        logger.warn { "[Slack] chat.postMessage failed: ${e.message}" }
        false
    }

    /** `SLACK__postMessage` (payload `{body: {channel, text, unfurl_links}}`): Slack answers 200 with `{ok, error}`, `ok` is what counts. */
    private fun sendThroughAgentOs(tools: AppTools, namespaceId: String, owner: String?, channel: String, text: String): Boolean {
        val result = tools.call(
            namespaceId, owner, "${props.integration}__${props.tool}",
            mapOf("body" to mapOf("channel" to channel, "text" to text, "unfurl_links" to false)),
        )
        if (!result.success) {
            if (result.errorType in NOT_SET_UP) {
                logger.warn { "[Slack] (not sent, ${props.integration} is not set up for $owner: ${AppToolAnswers.describe(result)}) $text" }
                return true
            }
            logger.warn { "[Slack] ${props.tool} through AgentOS failed: ${AppToolAnswers.describe(result)}" }
            return false
        }
        val answer = AppToolAnswers.tree(result)
        val ok = answer?.path("ok")?.asBoolean(false) == true
        if (!ok) logger.warn { "[Slack] ${props.tool} refused: ${answer?.path("error")?.asText() ?: "unreadable answer: ${result.output.take(120)}"}" }
        return ok
    }

    companion object : KLogging() {
        /** AgentOS did not run the tool because Slack is not set up for that owner or namespace: not a failure of the pipeline. */
        private val NOT_SET_UP = setOf(
            AppToolAnswers.TOOL_NOT_AVAILABLE, AppToolAnswers.AUTHORIZATION_REQUIRED, AppToolAnswers.AUTH_MISSING, "NOT_CONFIGURED",
        )
    }
}
