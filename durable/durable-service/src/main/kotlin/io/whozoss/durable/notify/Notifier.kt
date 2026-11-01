package io.whozoss.durable.notify

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.config.DurableProperties
import mu.KLogging
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

/** Outgoing notifications. Sent by code (not by the agent), so the audit can rely on them. */
interface Notifier {
    /** Returns true when the message was delivered (or deliberately logged only). */
    fun send(channel: String?, text: String): Boolean
}

/**
 * Slack `chat.postMessage` with a bot token. Without a token or a channel, the message is only
 * logged: the pipeline never fails because Slack is not set up.
 */
@Component
class SlackNotifier(
    properties: DurableProperties,
    private val mapper: ObjectMapper,
) : Notifier {
    private val props = properties.slack

    private val rest: RestClient by lazy {
        RestClient.builder()
            .baseUrl(props.apiUrl.trimEnd('/'))
            .defaultHeader("Authorization", "Bearer ${props.botToken}")
            .build()
    }

    override fun send(channel: String?, text: String): Boolean {
        if (!props.configured || channel.isNullOrBlank()) {
            logger.info { "[Slack] (not sent, ${if (channel.isNullOrBlank()) "no channel" else "no token"}) $text" }
            return true
        }
        return try {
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
    }

    companion object : KLogging()
}
