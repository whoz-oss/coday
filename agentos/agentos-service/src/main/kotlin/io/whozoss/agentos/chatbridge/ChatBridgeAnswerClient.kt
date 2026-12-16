package io.whozoss.agentos.chatbridge

import com.fasterxml.jackson.databind.ObjectMapper
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** Posts an answer to the bridge. Never throws: whether the bridge got it must not change what happens to the case. */
fun interface ChatBridgeAnswerClient {
    fun post(callback: AnswerCallback)

    /**
     * Same as [post], and says whether the bridge took it: what a caller that may retry needs to know. The default is for a client
     * that cannot tell: it delivered if [post] did not throw.
     */
    fun postDelivered(callback: AnswerCallback): Boolean {
        post(callback)
        return true
    }
}

/**
 * Signs each body like the bridge signs its own requests ([ChatBridgeSignature]). One attempt, no retry. A failure logs
 * the event id and a status or exception class, never the body or an email. Redirects are not followed, so a signed
 * body goes nowhere but the configured URL.
 */
@Component
@ConditionalOnProperty(prefix = "agentos.chat-bridge", name = ["enabled"], havingValue = "true")
class HttpChatBridgeAnswerClient(
    private val properties: ChatBridgeProperties,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) : ChatBridgeAnswerClient {
    private val httpClient: HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofMillis(properties.answerTimeoutMs))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    override fun post(callback: AnswerCallback) {
        postDelivered(callback)
    }

    override fun postDelivered(callback: AnswerCallback): Boolean {
        val outcome =
            try {
                val body = objectMapper.writeValueAsBytes(callback)
                val timestamp = Instant.now(clock).epochSecond.toString()
                val contentType = "${MediaType.APPLICATION_JSON_VALUE}; charset=${Charsets.UTF_8.name()}"
                val request =
                    HttpRequest
                        .newBuilder(URI.create(properties.answerUrl.trim()))
                        .timeout(Duration.ofMillis(properties.answerTimeoutMs))
                        .header(HttpHeaders.CONTENT_TYPE, contentType)
                        .header(properties.signature.timestampHeader, timestamp)
                        .header(
                            properties.signature.signatureHeader,
                            ChatBridgeSignature.sign(properties.signature, properties.signingSecret, timestamp, body),
                        )
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build()
                val status = httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
                if (status in 200..299) null else "status=$status"
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                e::class.java.simpleName
            } catch (e: Exception) {
                e::class.java.simpleName
            }
        if (outcome != null) {
            logger.warn { "[ChatBridge] answer for event ${loggableId(callback.eventId)} not delivered: $outcome" }
        }
        return outcome == null
    }

    companion object : KLogging()
}
