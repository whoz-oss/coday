package io.whozoss.agentos.lumisdata

import com.fasterxml.jackson.databind.ObjectMapper
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Posts an answer to the Lumisdata bridge. A seam of its own so that the processor is tested without any network.
 *
 * An implementation never throws: whether the bridge received the answer must not change what happens to the case.
 */
fun interface LumisdataAnswerClient {
    fun post(callback: AnswerCallback)
}

/**
 * [LumisdataAnswerClient] over `java.net.http`, signing each body like the bridge signs its own requests (same secret,
 * same two headers, see [LumisdataSignature]).
 *
 * **One attempt, no retry**, bounded by [LumisdataProperties.answerTimeoutMs]. A failure is logged with the event id and
 * a status or an exception class: never the body, the markdown or an email. Redirects are not followed, so a signed body
 * never goes anywhere but the configured URL.
 */
@Component
@ConditionalOnProperty(prefix = "agentos.lumisdata", name = ["enabled"], havingValue = "true")
class HttpLumisdataAnswerClient(
    private val properties: LumisdataProperties,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) : LumisdataAnswerClient {
    private val httpClient: HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofMillis(properties.answerTimeoutMs))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    override fun post(callback: AnswerCallback) {
        val outcome =
            try {
                val body = objectMapper.writeValueAsBytes(callback)
                val timestamp = Instant.now(clock).epochSecond.toString()
                val request =
                    HttpRequest
                        .newBuilder(URI.create(properties.answerUrl.trim()))
                        .timeout(Duration.ofMillis(properties.answerTimeoutMs))
                        .header("Content-Type", "application/json; charset=UTF-8")
                        .header(LumisdataSignature.TIMESTAMP_HEADER, timestamp)
                        .header(LumisdataSignature.SIGNATURE_HEADER, LumisdataSignature.sign(properties.signingSecret, timestamp, body))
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
            logger.warn { "[Lumisdata] answer for event ${loggableId(callback.eventId)} not delivered: $outcome" }
        }
    }

    companion object : KLogging()
}
