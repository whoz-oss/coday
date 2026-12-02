package io.whozoss.agentos.lumisdata

import com.fasterxml.jackson.databind.ObjectMapper
import io.swagger.v3.oas.annotations.Hidden
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Instant

/**
 * The one endpoint the Lumisdata bridge posts every chat event to, as is.
 *
 * It answers with an acknowledgement only, at once; the answer to the user is posted later by [LumisdataEventProcessor]:
 *
 * - **401** when the bearer token or the signature is missing or wrong, or the timestamp is more than
 *   [LumisdataProperties.timestampToleranceSeconds] off. Nothing else is looked at, and nothing is created.
 * - **400** when the body is not JSON or has no `eventId`.
 * - **204** for an event that deserves no answer: anything but a text `MESSAGE` (a welcome, a feedback, a button...).
 * - **202** otherwise, a repeat of an event already accepted included: the contract says it is "accepted again and
 *   answered once".
 *
 * **This endpoint authenticates the bridge, not a user.** It has no `@PreAuthorize`, never calls
 * [io.whozoss.agentos.user.UserService.getCurrentUser], and reads no identity header: the user is found by the email in
 * the body, by the processor, and is never created. For the same reason
 * [io.whozoss.agentos.security.declarative.AgentOsAuthenticationFilter] skips this path ([LumisdataPaths]), so that a
 * request carrying `X-External-User-Id`, or none at all, neither resolves nor auto-creates a user before the check.
 *
 * The body is read as raw bytes: the signature covers exactly what was sent, before any parsing. It is left out of the
 * generated OpenAPI spec and client: it is not an API of the web app.
 *
 * Present only when `agentos.lumisdata.enabled` is true.
 */
@RestController
@RequestMapping(LumisdataPaths.BASE_PATH)
@ConditionalOnProperty(prefix = "agentos.lumisdata", name = ["enabled"], havingValue = "true")
@Hidden
class LumisdataController(
    private val properties: LumisdataProperties,
    private val processor: LumisdataEventProcessor,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) {
    /**
     * No `consumes` on purpose: a request is authenticated whatever its content type, so that the answer to a stranger is
     * always the same 401.
     */
    @PostMapping("/events")
    fun receive(
        @RequestHeader(AUTHORIZATION_HEADER, required = false) authorization: String?,
        @RequestHeader(LumisdataSignature.TIMESTAMP_HEADER, required = false) timestamp: String?,
        @RequestHeader(LumisdataSignature.SIGNATURE_HEADER, required = false) signature: String?,
        @RequestBody(required = false) body: ByteArray?,
    ): ResponseEntity<Void> {
        // A missing body is an empty one: it fails the signature, so it is a 401 like any unauthenticated request.
        val rawBody = body ?: ByteArray(0)
        val rejection = rejectionOf(authorization, timestamp, signature, rawBody)
        return when {
            rejection != null -> {
                logger.info { "[Lumisdata] rejected: $rejection" }
                ResponseEntity.status(401).build<Void>()
            }

            else -> accept(parse(rawBody))
        }
    }

    /** A fixed word saying why the request is refused, or null when it comes from the bridge. Never a value. */
    private fun rejectionOf(
        authorization: String?,
        timestamp: String?,
        signature: String?,
        rawBody: ByteArray,
    ): String? =
        when {
            !LumisdataSignature.tokenMatches(properties.inboundToken, authorization) -> "token"
            !LumisdataSignature.verify(
                secret = properties.signingSecret,
                timestampHeader = timestamp,
                signatureHeader = signature,
                rawBody = rawBody,
                now = Instant.now(clock),
                toleranceSeconds = properties.timestampToleranceSeconds,
            ) -> "signature"

            else -> null
        }

    private fun accept(event: LumisdataEvent?): ResponseEntity<Void> =
        when {
            event == null || event.eventId.isNullOrBlank() -> ResponseEntity.badRequest().build<Void>()
            !event.isTextMessage() -> ResponseEntity.noContent().build<Void>()
            else -> {
                processor.accept(event)
                ResponseEntity.accepted().build<Void>()
            }
        }

    /** The event, or null when the body is not a JSON object: nothing of it is logged. */
    private fun parse(rawBody: ByteArray): LumisdataEvent? =
        try {
            objectMapper.readValue(rawBody, LumisdataEvent::class.java)
        } catch (e: Exception) {
            logger.info { "[Lumisdata] unreadable body (${e::class.java.simpleName})" }
            null
        }

    companion object : KLogging() {
        private const val AUTHORIZATION_HEADER = "Authorization"
    }
}
