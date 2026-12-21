package io.whozoss.agentos.caseEvent

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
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
import mu.KLogging
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.async.AsyncRequestNotUsableException
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SSE endpoint for streaming case events in real time.
 *
 * A reader of a case that is not terminal subscribes to the [CaseEventBus] by case id: it does not depend on a
 * runtime being in memory, and it never creates, restores or looks up one. Whatever publishes to the bus for that
 * case, now or later, reaches the stream.
 *
 * Tagged "sse" to be excluded from OpenAPI generation (ng-openapi-gen.json).
 * Clients should use the browser EventSource API, not a regular HTTP client.
 */
@Tag(name = "sse", description = "Server-Sent Events endpoints — use EventSource API, not HTTP client")
@RestController
@RequestMapping("/api/cases")
class CaseEventSseController(
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
    private val caseConfig: CaseConfigProperties,
    /**
     * Who has a collaborative stream open on which case. Optional, like the other late additions of the services: a
     * controller built without it simply serves no presence.
     */
    private val presenceRegistry: CasePresenceRegistry? = null,
    private val userService: UserService? = null,
    /**
     * The hands the invited agents have raised in a case. Optional, like [presenceRegistry]: a controller built
     * without it simply serves no hand raises.
     */
    private val handRaiseRegistry: CaseHandRaiseRegistry? = null,
    /**
     * Where the live events of a case come from. Defaults to a private in-memory bus so that a controller built by
     * hand compiles; in the application the shared [InMemoryCaseEventBus] bean is injected, the one the runtimes
     * publish to.
     */
    private val caseEventBus: CaseEventBus = InMemoryCaseEventBus(),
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
     * `includePreviousEvents` is non-null and defaults explicitly to true: a new or
     * reconnecting client receives durable history before buffered/live events.
     *
     * A case that does not exist, or that was removed, answers 404 instead of an empty
     * stream, which is what stops a client from reconnecting to it forever (#1616).
     *
     * A case that is not terminal gets a stream that stays open, with a heartbeat, whether or not a runtime exists:
     * live events come from the [CaseEventBus], and presence and hand raises are sent on every such stream. A
     * terminal case (`KILLED`, `ERROR`) keeps the historical behaviour: history if asked, then the stream ends. It
     * subscribes to nothing.
     *
     * `collaborative` is deprecated: it is accepted and ignored, so that a client and a server of different versions
     * keep working together.
     */
    @Operation(
        tags = ["sse"],
        summary = "Stream case events via SSE",
        description =
            "Every SSE frame uses the stable event name 'case-event'. " +
                "Its JSON CaseEvent payload carries the subtype in its 'type' discriminant. " +
                "includePreviousEvents defaults to true. " +
                "The stream of a case that is not terminal stays open, with or without a running agent, " +
                "and also carries 'case-presence' and 'case-hand-raises' frames. " +
                "The stream of a terminal case (KILLED, ERROR) replays its history, then ends. " +
                "collaborative is deprecated and ignored.",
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
    @Suppress("UNUSED_PARAMETER")
    fun streamEvents(
        @PathVariable caseId: UUID,
        @RequestParam(defaultValue = "true") includePreviousEvents: Boolean = true,
        @Parameter(
            deprecated = true,
            description = "Deprecated: accepted and ignored. Every stream of a case that is not terminal is live.",
        )
        @RequestParam(defaultValue = "false")
        collaborative: Boolean = false,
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
        // A terminal case is out of the live stream on purpose: history, then the end of the stream.
        val live = !case.status.isTerminal()

        val emitter = SseEmitter(0L) // Infinite timeout
        // History is replayed in the background and may be empty: the headers would wait for a frame (sendOpenFrame).
        emitter.sendOpenFrame()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        startCaseJob(
            scope = scope,
            includePreviousEvents = includePreviousEvents,
            caseId = caseId,
            emitter = emitter,
            live = live,
        )

        // Heartbeat: periodically send an SSE comment frame so that a client
        // disconnect is detected even when the case is IDLE and emits no events.
        // Without this, the collector coroutine above stays suspended on collect()
        // indefinitely, keeping the bus subscriber alive and blocking eviction.
        startHeartbeatJob(scope = scope, emitter = emitter, caseId = caseId)

        if (live) {
            // Presence: a viewer is told who else is there, and told again whenever that changes.
            startPresenceJob(scope = scope, caseId = caseId, emitter = emitter)

            // Hand raises: a viewer is told which invited agents have their hand up, now and on change.
            startHandRaiseJob(scope = scope, caseId = caseId, emitter = emitter)
        }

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
     * Establishes the live subscription before reading persistence. Live events are put in
     * a bounded per-connection queue while history is replayed, then sent in FIFO order.
     * A durable event which is visible both in history and in the live queue is emitted once,
     * keyed by its stable CaseEvent id.
     *
     * When [live] is false (terminal case) nothing is subscribed: the history is replayed if asked, then the
     * emitter completes. When it is true the stream then stays open until the client leaves or the live buffer
     * saturates, whether or not a runtime exists for the case.
     */
    private fun startCaseJob(
        scope: CoroutineScope,
        includePreviousEvents: Boolean,
        caseId: UUID,
        emitter: SseEmitter,
        live: Boolean,
    ) {
        val liveEvents = Channel<CaseEvent>(LIVE_BUFFER_CAPACITY)
        val invalidated = AtomicBoolean(false)

        fun invalidateForSaturation(cause: Throwable) {
            if (invalidated.compareAndSet(false, true)) {
                // Expected under load and handled (the browser reconnects and replays): one line, no stack trace.
                logger.warn { "SSE live buffer saturated for case $caseId; closing connection for durable replay" }
                emitter.completeWithError(cause)
                scope.cancel()
            }
        }

        if (live) {
            // UNDISPATCHED registers the collector on the hot SharedFlow before this call returns, hence before the
            // repository replay starts, and before a concurrent bus.release could drop an unused entry.
            // trySend is deliberately non-blocking: this collector must never feed back pressure
            // into the publishers. A full queue is an explicit reconnect/replay signal, never a drop.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                caseEventBus.subscribe(caseId).collect { event ->
                    if (liveEvents.trySend(event).isFailure) {
                        invalidateForSaturation(SseConnectionSaturatedException(caseId))
                    }
                }
            }
            // The bus never blocks: a rejected tryEmit means its own live buffer
            // cannot preserve the stream. Close this connection so EventSource reconnects
            // and durable history is replayed rather than continuing with a gap.
            scope.launch {
                caseEventBus.deliveryFailureCount(caseId).drop(1).first()
                invalidateForSaturation(SseConnectionSaturatedException(caseId))
            }
        }

        scope.launch {
            try {
                val emittedEventIds = mutableSetOf<UUID>()

                if (includePreviousEvents) {
                    // Replay persisted history first so clients connecting mid-run
                    // or reconnecting after a disconnect receive the full sequence.
                    caseEventService.findByParent(caseId).forEach { event ->
                        sendIfNew(event, emittedEventIds, emitter)
                    }
                }

                if (live) {
                    // First drain all live events accumulated while persistence was replayed.
                    // Thereafter receive continuously from the same FIFO queue.
                    while (true) {
                        val buffered = liveEvents.tryReceive().getOrNull() ?: break
                        sendIfNew(buffered, emittedEventIds, emitter)
                    }
                    for (event in liveEvents) {
                        sendIfNew(event, emittedEventIds, emitter)
                        logger.trace { "Event ${event.type} sent to SSE for case $caseId" }
                    }
                } else {
                    // Terminal case: the history was the whole answer.
                    emitter.complete()
                }
            } catch (e: CancellationException) {
            // Normal path: collectorJob was cancelled because the client disconnected
            // (onError/onCompletion fired and called scope.cancel()). Not an error.
                logger.debug { "SSE collector cancelled for case $caseId" }
                throw e
            } catch (error: Exception) {
                if (invalidated.get() || error.isClientGone()) {
                    // The client left (closed tab, reload, network) or the connection was just closed for replay:
                    // the normal end of a stream, not an error.
                    logger.debug { "SSE stream for case $caseId ended: ${error.message}" }
                } else {
                    logger.error(error) { "Error in event stream for case $caseId" }
                }
                emitter.completeWithError(error)
            }
        }
    }

    /**
     * Registers this connection as a viewer of the case, and sends the people present, now and on each change, as a
     * `case-presence` frame: `{"userIds": [...]}`, every user once whatever the number of tabs they have open.
     * Called on every stream of a case that is not terminal.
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

    private fun sendIfNew(event: CaseEvent, emittedEventIds: MutableSet<UUID>, emitter: SseEmitter) {
        if (emittedEventIds.add(event.id)) sendEvent(event, emitter)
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
                    // releases its subscription on the CaseEventBus, preventing a coroutine leak.
                    scope.cancel()
                }
            }
        }

    private class SseConnectionSaturatedException(caseId: UUID) :
        IllegalStateException("SSE live buffer saturated for case $caseId; reconnect to replay durable events")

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
