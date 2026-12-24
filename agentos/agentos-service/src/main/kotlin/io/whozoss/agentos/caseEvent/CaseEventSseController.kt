package io.whozoss.agentos.caseEvent

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import io.whozoss.agentos.caseFlow.CaseConfigProperties
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.sendOpenFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import io.whozoss.agentos.logging.errorSafe
import mu.KLogging
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.async.AsyncRequestNotUsableException
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SSE endpoint for streaming case events in real time.
 *
 * The stream carries live events only: a client reads the history of a case by REST
 * (`GET /api/case-events/by-parentId/{caseId}`), then opens the stream and refetches that history
 * whenever the stream (re)opens, so that nothing emitted in between is missed.
 *
 * Tagged "sse" to be excluded from OpenAPI generation (ng-openapi-gen.json).
 * Clients should use the browser EventSource API, not a regular HTTP client.
 */
@Tag(name = "sse", description = "Server-Sent Events endpoints — use EventSource API, not HTTP client")
@RestController
@RequestMapping("/api/cases")
class CaseEventSseController(
    private val caseService: CaseService,
    private val caseConfig: CaseConfigProperties,
    /**
     * Who has a stream open on which case. Optional, like the other late additions of the services: a
     * controller built without it simply serves no presence.
     */
    private val presenceRegistry: CasePresenceRegistry? = null,
    private val userService: UserService? = null,
    /**
     * The hands the invited agents have raised in a case. Optional, like [presenceRegistry]: a controller built
     * without it simply serves no hand raises.
     */
    private val handRaiseRegistry: CaseHandRaiseRegistry? = null,
) {
    private val heartbeatIntervalMs get() = caseConfig.sseHeartbeatIntervalMs

    /**
     * Stream events for a case via SSE.
     *
     * GET /api/cases/:caseId/events
     *
     * BREAKING PROTOCOL CHANGE: every domain event is sent on the single stable
     * `event: case-event` channel. Consumers must discriminate the JSON payload using
     * `data.type`; event-type-specific SSE names are no longer emitted.
     *
     * Only live events are sent, plus the `case-presence` and `case-hand-raises` frames: there is no
     * history replay and no flag. A client reads the history by REST and refetches it on each `open`.
     * The stream of a case that is not terminal keeps the case's runtime (rehydrated when the case was
     * inactive, without running an agent) so that team messages reach every reader.
     *
     * A terminal case (KILLED or ERROR) has no live stream: only the open frame is sent, then the
     * stream completes at once, with no runtime lookup, presence or hand raises. To be revisited.
     *
     * A case that does not exist, or that was removed, answers 404 instead of an empty
     * stream, which is what stops a client from reconnecting to it forever (#1616).
     */
    @Operation(
        tags = ["sse"],
        summary = "Stream case events via SSE",
        description =
            "Every SSE frame uses the stable event name 'case-event'. " +
                "Its JSON CaseEvent payload carries the subtype in its 'type' discriminant. " +
                "The stream carries live events only (frames 'case-event', 'case-presence', 'case-hand-raises'): " +
                "read the history with GET /api/case-events/by-parentId/{caseId}. " +
                "The stream of a terminal case completes immediately.",
        responses = [
            ApiResponse(
                responseCode = "200",
                description =
                    "SSE stream — every event is named 'case-event' and carries a " +
                        "JSON-serialized CaseEvent subtype with a 'type' discriminant.",
                content = [Content(mediaType = "text/event-stream")],
            ),
        ],
    )
    @GetMapping("/{caseId}/events", produces = ["text/event-stream"])
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun streamEvents(
        @PathVariable caseId: UUID,
    ): SseEmitter {
        logger.debug { "Client connecting to event stream for case: $caseId" }

        // A case that is gone must be refused, never served as an empty stream: EventSource
        // reads a stream that ended as a transport hiccup and reconnects three seconds later,
        // for as long as the tab stays open. Each of those reconnections takes one of the six
        // connections a browser grants per origin, which the live case streams already need
        // in full (#1616). Any status but 200 makes the browser give up instead.
        val case =
            caseService.findById(caseId, withRemoved = false)
                ?: throw ResourceNotFoundException("Case $caseId not found")

        val emitter = SseEmitter(0L) // Infinite timeout
        // The case may stay silent for a long time: the headers would wait for a frame (sendOpenFrame).
        emitter.sendOpenFrame()

        // A terminal case has no live stream: nothing will ever be emitted, so end it at once, without touching
        // the runtime registry (which would rehydrate a case that must stay down), presence or hand raises.
        if (case.status.isTerminal()) {
            logger.debug { "Case $caseId is ${case.status}: completing its event stream at once" }
            emitter.complete()
            return emitter
        }

        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        startCaseJob(scope = scope, caseId = caseId, emitter = emitter)

        // Heartbeat: periodically send an SSE comment frame so that a client
        // disconnect is detected even when the case is IDLE and emits no events.
        // Without this, the collector coroutine above stays suspended on collect()
        // indefinitely, keeping the SharedFlow subscriber alive and blocking eviction.
        startHeartbeatJob(scope = scope, emitter = emitter, caseId = caseId)

        // Presence: a viewer of a case is told who else is there, and told again whenever that changes.
        startPresenceJob(scope = scope, caseId = caseId, emitter = emitter)

        // Hand raises: a viewer of a case is told which invited agents have their hand up, now and on change.
        startHandRaiseJob(scope = scope, caseId = caseId, emitter = emitter)

        emitter.onCompletion {
            logger.debug { "SSE emitter completed for case $caseId" }
            scope.cancel() // cancels all child jobs (collectorJob, heartbeatJob)
        }
        emitter.onTimeout {
            logger.debug { "SSE emitter timed out for case $caseId" }
            scope.cancel()
        }
        emitter.onError { throwable ->
            logger.debug { "SSE emitter error for case $caseId: ${throwable.message}" }
            scope.cancel()
        }

        logger.debug { "SSE connection established for case: $caseId" }
        return emitter
    }

    /**
     * Subscribes to the live events of the case's runtime, rehydrating it when the case was inactive (without
     * running an agent; the idle eviction of the runtime keeps memory bounded), and sends them in FIFO order
     * through a bounded per-connection queue. No history is read: that is the client's job, by REST.
     */
    private fun startCaseJob(
        scope: CoroutineScope,
        caseId: UUID,
        emitter: SseEmitter,
    ) {
        val liveCase = caseService.getOrLoadLiveView(caseId)
        val liveEvents = Channel<CaseEvent>(LIVE_BUFFER_CAPACITY)
        val invalidated = AtomicBoolean(false)

        fun invalidateForSaturation(cause: Throwable) {
            if (invalidated.compareAndSet(false, true)) {
                // Expected under load and handled (the browser reconnects and refetches the history by REST on
                // `open`): one line, no stack trace.
                logger.warn { "SSE live buffer saturated for case $caseId; closing connection, the client refetches the history" }
                emitter.completeWithError(cause)
                scope.cancel()
            }
        }

        // UNDISPATCHED: the subscription to the hot SharedFlow is in place when startCaseJob returns.
        // trySend is deliberately non-blocking: this collector must never feed back pressure
        // into the case. A full queue is an explicit reconnect signal, never a drop.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            liveCase.events.collect { event ->
                if (liveEvents.trySend(event).isFailure) {
                    invalidateForSaturation(SseConnectionSaturatedException(caseId))
                }
            }
        }
        // The case never blocks: a rejected tryEmit means its own live buffer
        // cannot preserve the stream. Close this connection so EventSource reconnects
        // and the client refetches the history rather than continuing with a gap.
        scope.launch {
            liveCase.deliveryFailureCount.drop(1).first()
            invalidateForSaturation(SseConnectionSaturatedException(caseId))
        }

        scope.launch {
            try {
                for (event in liveEvents) {
                    sendEvent(event, emitter)
                    logger.trace { "Event ${event.type} sent to SSE for case $caseId" }
                }
            } catch (e: CancellationException) {
                // Normal path: the collector was cancelled because the client disconnected
                // (onError/onCompletion fired and called scope.cancel()). Not an error.
                logger.debug { "SSE collector cancelled for case $caseId" }
                throw e
            } catch (error: Exception) {
                if (invalidated.get() || error.isClientGone()) {
                    // The client left (closed tab, reload, network) or the connection was just closed on saturation:
                    // the normal end of a stream, not an error.
                    logger.debug { "SSE stream for case $caseId ended: ${error.message}" }
                } else {
                    logger.errorSafe(error) { "Error in event stream for case $caseId" }
                }
                emitter.completeWithError(error)
            }
        }
    }

    /**
     * Registers this connection as a viewer of the case, and sends the people present, now and on each change, as a
     * `case-presence` frame: `{"userIds": [...]}`, every user once whatever the number of tabs they have open.
     *
     * Subscribed before the registration (UNDISPATCHED), so that the viewer receives the frame their own arrival
     * triggers, which is also the snapshot of who was already there. The connection leaves when its scope ends, which
     * every way of closing the emitter (completion, timeout, error, a failed heartbeat) does.
     */
    private fun startPresenceJob(scope: CoroutineScope, caseId: UUID, emitter: SseEmitter) {
        val registry = presenceRegistry
        val users = userService
        if (registry != null && users != null) {
            val userId = users.getCurrentUser().id
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    registry.changes(caseId).collect {
                        emitter.send(
                            SseEmitter
                                .event()
                                .name(CASE_PRESENCE_CHANNEL)
                                .data(mapOf("userIds" to registry.usersOf(caseId).map { it.toString() })),
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.debug { "Failed to send the presence of case $caseId: ${e.message}" }
                    emitter.completeWithError(e)
                    scope.cancel()
                }
            }
            val connectionId = registry.join(caseId, userId)
            scope.coroutineContext[Job]?.invokeOnCompletion { registry.leave(caseId, connectionId) }
        }
    }

    /**
     * Sends the hands raised in the case, now and on each change, as a `case-hand-raises` frame:
     * `{"handRaises": [{"agentName": ..., "reason": ..., "raisedAt": <ISO-8601>}]}`, empty when no hand is up. The frame
     * always carries the complete current list, so a client replaces what it holds.
     *
     * The subscription to the changes is taken first (UNDISPATCHED: it is in place when the launch returns), then the
     * first frame is requested, so that a change between the two is not lost, which is also what makes a client that
     * connects or reconnects see the hands already up. Changes only wake a single sender, through a conflated
     * channel: the frames are written one at a time and each reads the registry at the moment it is written, so a
     * burst of changes costs at most one more frame and an old frame never overtakes a newer one.
     */
    private fun startHandRaiseJob(scope: CoroutineScope, caseId: UUID, emitter: SseEmitter) {
        val registry = handRaiseRegistry ?: return
        val wakeUps = Channel<Unit>(Channel.CONFLATED)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            registry.changes(caseId).collect { wakeUps.trySend(Unit) }
        }
        scope.launch {
            try {
                wakeUps.trySend(Unit) // the initial snapshot
                for (ignored in wakeUps) {
                    emitter.send(
                        SseEmitter
                            .event()
                            .name(CASE_HAND_RAISES_CHANNEL)
                            .data(
                                mapOf(
                                    "handRaises" to
                                        registry.list(caseId).map {
                                            mapOf(
                                                "agentName" to it.agentName,
                                                "reason" to it.reason,
                                                "raisedAt" to it.raisedAt.toString(),
                                            )
                                        },
                                ),
                            ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.debug { "Failed to send the hand raises of case $caseId: ${e.message}" }
                emitter.completeWithError(e)
                scope.cancel()
            }
        }
    }

    private fun sendEvent(event: CaseEvent, emitter: SseEmitter) =
        emitter.send(
            SseEmitter.event().id(event.id.toString()).name(CASE_EVENT_CHANNEL).data(event),
        )

    private fun startHeartbeatJob(scope: CoroutineScope, emitter: SseEmitter, caseId: UUID): Job =
        scope.launch {
            while (isActive) {
                delay(heartbeatIntervalMs)
                try {
                    emitter.send(SseEmitter.event().comment("keep-alive"))
                } catch (e: Exception) {
                    logger.debug { "Heartbeat write failed for case $caseId — client likely disconnected" }
                    // A failed keep-alive write is the most reliable signal of client disconnection:
                    // SseEmitter does not always fire onError/onCompletion on a broken pipe.
                    // Cancelling the whole scope also tears down the startCaseJob collector and
                    // releases its SharedFlow subscription on the case live view, preventing a coroutine leak.
                    scope.cancel()
                }
            }
        }

    private class SseConnectionSaturatedException(caseId: UUID) :
        IllegalStateException("SSE live buffer saturated for case $caseId; reconnect and refetch the history")

    /**
     * A write that failed because the client is gone (closed tab, reload, network): Spring wraps the broken pipe in
     * [AsyncRequestNotUsableException]. Deliberately narrow, so that a serialization bug still logs as an error.
     */
    private fun Throwable.isClientGone(): Boolean =
        generateSequence(this) { it.cause }.any { it is AsyncRequestNotUsableException }

    companion object : KLogging() {
        const val CASE_EVENT_CHANNEL = "case-event"

        /** The frame naming the people present on a shared case, next to the case events. */
        const val CASE_PRESENCE_CHANNEL = "case-presence"

        /** The frame carrying the hands the invited agents have raised, next to the case events. */
        const val CASE_HAND_RAISES_CHANNEL = "case-hand-raises"
        private const val LIVE_BUFFER_CAPACITY = 100
    }
}
