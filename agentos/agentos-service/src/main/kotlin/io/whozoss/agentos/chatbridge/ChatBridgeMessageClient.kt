package io.whozoss.agentos.chatbridge

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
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

/**
 * What the bridge says of a proactive message. [status] is `QUEUED`, `RETRYING`, `SENT` or `FAILED`; [threadId] is set once it is
 * posted; [code] says why it failed (`NO_INSTALLATION`, `UNKNOWN_USER`, ...) and is only ever logged as a class.
 */
data class ProactiveStatus(
    val status: String?,
    val threadId: String?,
    val code: String? = null,
)

/** What a request to the proactive API came to. Never an exception: a failure is a [Rejected] with the class of its status. */
sealed interface ProactiveResult {
    /** `202` on a send, `200` on a status. [status] is the first recipient's, null on a send. */
    data class Accepted(
        val status: ProactiveStatus? = null,
    ) : ProactiveResult

    /** `409 MESSAGE_ID_REUSED`: the message exists with other content. For a send it means "already delivered". */
    data object Conflict : ProactiveResult

    /** `404` on a status: the bridge does not know this message id. */
    data object Unknown : ProactiveResult

    /** Anything else: another status, a timeout, an unreadable answer. [reason] is a status class or an exception class, never a body. */
    data class Rejected(
        val reason: String,
    ) : ProactiveResult
}

/**
 * Posts a message to a user on the initiative of AgentOS, and asks what became of it (the proactive API of the bridge). Never
 * throws.
 */
interface ChatBridgeMessageClient {
    /** `POST <bridge>/product/messages`; the [messageId] is OUR idempotency key. */
    fun send(
        messageId: String,
        tenantId: String,
        email: String,
        answerId: String,
        markdown: String,
    ): ProactiveResult

    /** `POST <bridge>/product/messages/status`. */
    fun status(messageId: String): ProactiveResult
}

/**
 * Signs each body like the answers ([ChatBridgeSignature]); same timeouts, no redirects, and the same discipline in the logs: a
 * status class or an exception class only, never the body, an email, a tenant id, a thread id or an URL.
 */
@Component
@ConditionalOnProperty(prefix = "agentos.chat-bridge", name = ["enabled"], havingValue = "true")
class HttpChatBridgeMessageClient(
    private val properties: ChatBridgeProperties,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) : ChatBridgeMessageClient {
    private val httpClient: HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofMillis(properties.answerTimeoutMs))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    /**
     * A status is asked while a lock is held or an event waits, so it gets a short timeout of its own: at most [STATUS_CONNECT_TIMEOUT_MS]
     * to connect plus [STATUS_REQUEST_TIMEOUT_MS] to answer, never more than the timeout of an answer.
     */
    private val statusClient: HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofMillis(minOf(STATUS_CONNECT_TIMEOUT_MS, properties.answerTimeoutMs)))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    override fun send(
        messageId: String,
        tenantId: String,
        email: String,
        answerId: String,
        markdown: String,
    ): ProactiveResult {
        val body =
            mapOf(
                "messageId" to messageId,
                "tenant" to tenantId,
                "to" to listOf(mapOf("email" to email)),
                "channels" to listOf("SLACK"),
                "answers" to listOf(mapOf("answerId" to answerId, "markdown" to markdown)),
            )
        return call(properties.messagesUrl, body, httpClient, properties.answerTimeoutMs) { status, _ ->
            when (status) {
                202 -> ProactiveResult.Accepted()
                409 -> ProactiveResult.Conflict
                else -> ProactiveResult.Rejected("status=$status")
            }
        }
    }

    override fun status(messageId: String): ProactiveResult =
        call(
            properties.messagesStatusUrl,
            mapOf("messageId" to messageId),
            statusClient,
            minOf(STATUS_REQUEST_TIMEOUT_MS, properties.answerTimeoutMs),
        ) { status, bytes ->
            when (status) {
                200 -> ProactiveResult.Accepted(readStatus(bytes))
                404 -> ProactiveResult.Unknown
                else -> ProactiveResult.Rejected("status=$status")
            }
        }

    private fun readStatus(bytes: ByteArray): ProactiveStatus? =
        runCatching { objectMapper.readValue(bytes, StatusBody::class.java).recipients?.firstOrNull() }
            .getOrNull()
            ?.let { ProactiveStatus(it.status, it.threadId, it.code) }

    private fun call(
        url: String,
        payload: Any,
        client: HttpClient,
        timeoutMs: Long,
        interpret: (Int, ByteArray) -> ProactiveResult,
    ): ProactiveResult =
        try {
            val body = objectMapper.writeValueAsBytes(payload)
            val timestamp = Instant.now(clock).epochSecond.toString()
            val request =
                HttpRequest
                    .newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header(HttpHeaders.CONTENT_TYPE, "${MediaType.APPLICATION_JSON_VALUE}; charset=${Charsets.UTF_8.name()}")
                    .header(properties.signature.timestampHeader, timestamp)
                    .header(
                        properties.signature.signatureHeader,
                        ChatBridgeSignature.sign(properties.signature, properties.signingSecret, timestamp, body),
                    )
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
            interpret(response.statusCode(), response.body())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            ProactiveResult.Rejected(e::class.java.simpleName)
        } catch (e: Exception) {
            ProactiveResult.Rejected(e::class.java.simpleName)
        }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class StatusBody(
        val recipients: List<Recipient>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Recipient(
        val status: String? = null,
        val threadId: String? = null,
        val code: String? = null,
    )

    companion object : KLogging() {
        /** At most this to connect and this to answer for a status: 2 s a call at the most. Not a setting. */
        const val STATUS_CONNECT_TIMEOUT_MS = 1_000L
        const val STATUS_REQUEST_TIMEOUT_MS = 1_000L
    }
}
