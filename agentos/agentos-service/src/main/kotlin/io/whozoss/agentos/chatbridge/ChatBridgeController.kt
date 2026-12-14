package io.whozoss.agentos.chatbridge

import com.fasterxml.jackson.databind.ObjectMapper
import io.swagger.v3.oas.annotations.Hidden
import jakarta.servlet.http.HttpServletRequest
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Instant

/**
 * The one endpoint the chat bridge posts to; it only acknowledges, [ChatBridgeEventProcessor] answers later.
 *
 * 401: bad or missing token or signature, stale timestamp, or a body over [MAX_BODY_BYTES] (checked first, before any
 * HMAC). 400: no `eventId`. 204: anything but a text `MESSAGE`. 202: otherwise, a repeat included.
 *
 * It authenticates the bridge, not a user: no `@PreAuthorize`, no identity header, no user ever created.
 * [ChatBridgePaths] exempts it from the authentication filter. `X-Lumisdata-External-Id` is unsigned and never read.
 */
@RestController
@RequestMapping(ChatBridgePaths.BASE_PATH)
@ConditionalOnProperty(prefix = "agentos.chat-bridge", name = ["enabled"], havingValue = "true")
@Hidden
class ChatBridgeController(
    private val properties: ChatBridgeProperties,
    private val bridgeEventProcessor: ChatBridgeEventProcessor,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) {
    /** No `consumes`: a request is authenticated whatever its content type, so a stranger always gets the same 401. */
    @PostMapping("/events")
    fun receive(
        @RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Void> {
        // A missing body reads as empty and fails the signature: a 401 like any other.
        val rawBody = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
        val rejection =
            when {
                rawBody.size > MAX_BODY_BYTES -> "size"
                else ->
                    rejectionOf(
                        authorization,
                        request.getHeader(properties.signature.timestampHeader),
                        request.getHeader(properties.signature.signatureHeader),
                        rawBody,
                    )
            }
        return when {
            rejection != null -> {
                logger.debug { "[ChatBridge] rejected: $rejection" }
                ResponseEntity.status(HttpStatus.UNAUTHORIZED).build<Void>()
            }

            else -> accept(parse(rawBody))
        }
    }

    /** A fixed word saying why the request is refused, or null. Never a value. */
    private fun rejectionOf(
        authorization: String?,
        timestamp: String?,
        signature: String?,
        rawBody: ByteArray,
    ): String? =
        when {
            !ChatBridgeSignature.tokenMatches(properties.inboundToken, authorization) -> "token"
            !ChatBridgeSignature.verify(
                scheme = properties.signature,
                secret = properties.signingSecret,
                timestampHeader = timestamp,
                signatureHeader = signature,
                rawBody = rawBody,
                now = Instant.now(clock),
                toleranceSeconds = properties.timestampToleranceSeconds,
            ) -> "signature"

            else -> null
        }

    private fun accept(event: ChatBridgeEvent?): ResponseEntity<Void> =
        when {
            event == null || event.eventId.isNullOrBlank() -> ResponseEntity.badRequest().build<Void>()
            !event.isTextMessage() -> ResponseEntity.noContent().build<Void>()
            else -> {
                bridgeEventProcessor.accept(event)
                ResponseEntity.accepted().build<Void>()
            }
        }

    /** The event, or null when the body is not a JSON object. Nothing of it is logged. */
    private fun parse(rawBody: ByteArray): ChatBridgeEvent? =
        try {
            objectMapper.readValue(rawBody, ChatBridgeEvent::class.java)
        } catch (e: Exception) {
            logger.debug { "[ChatBridge] unreadable body (${e::class.java.simpleName})" }
            null
        }

    companion object : KLogging() {
        /** Far above any chat event, far below the 4 MB the bridge allows an answer. */
        const val MAX_BODY_BYTES = 1024 * 1024
    }
}
