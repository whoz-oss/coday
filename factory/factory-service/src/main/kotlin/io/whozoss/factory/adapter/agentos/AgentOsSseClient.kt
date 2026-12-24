package io.whozoss.factory.adapter.agentos

import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Robust SSE observer of a single AgentOS case.
 *
 * Observation protocol:
 * - Opens `GET /api/cases/{caseId}/events?includePreviousEvents=false` with the
 *   trusted `X-External-User-Id` header, streaming over the JDK [HttpClient]
 *   (servlet stack — no WebFlux). The stream is **live-only**: it carries no
 *   history.
 * - The durable history comes from a REST catch-up (`reconcile` callback) run on
 *   **every** connection, the first one included. The stream is opened first
 *   and the catch-up runs as soon as the server accepted it (2xx), while a
 *   reader thread already buffers the incoming lines: an event emitted after the
 *   accepted connection is therefore either in the catch-up snapshot or in the
 *   buffered frames, never in neither, and the frames are only processed once the
 *   catch-up is done. Both sources go through the same per-event path.
 * - Deduplication is client-side by `eventId` through an [EventCheckpoint]
 *   `(timestamp, lastEventId)` high-water mark, so an event present in both the
 *   catch-up and the stream is processed once. A failed catch-up (exception or
 *   null) is tolerated: the observation goes on with the stream.
 * - Strict caseId filtering: any frame whose decoded `caseId` differs from
 *   the observed case is ignored (defensive — the endpoint is per-case but
 *   the adapter does not trust it).
 * - Transient events (`ThinkingEvent`, `TextChunkEvent`, `CaseUpdatedEvent`)
 *   are display-only: they slide the active observation deadline while the case
 *   is actively running, then are dropped before any verdict/checkpoint logic.
 * - Reconnection uses bounded exponential backoff; the catch-up of the new
 *   connection recovers every durable event missed while the stream was down.
 * - Heartbeat-stall detection: a stream that delivers no frame and no
 *   `:keep-alive` within [stallTimeoutMs] is treated as dropped.
 * - A verdict is **never** derived from silence: when the reconnection budget
 *   is exhausted the result is
 *   `Indeterminate("SSE reconnection budget exhausted")`, and when the sliding
 *   active-execution inactivity budget elapses it is
 *   `Indeterminate("SSE observation timeout")`. Waiting for a human pauses
 *   that budget and uses the separate bounded [humanWaitTimeoutMs].
 * - A local observation can be abandoned (`abandoned` callback of [observe]): the observer then returns an
 *   interrupted verdict within [ABANDON_POLL_MS], whatever the state of the stream.
 */
class AgentOsSseClient(
    private val baseUrl: String,
    private val httpClient: HttpClient = HttpClient.newBuilder().build(),
    private val objectMapper: ObjectMapper = ObjectMapper(),
    private val backoffBaseMs: Long = DEFAULT_BACKOFF_BASE_MS,
    private val backoffMaxMs: Long = DEFAULT_BACKOFF_MAX_MS,
    private val maxReconnects: Int = DEFAULT_MAX_RECONNECTS,
    private val stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
    private val humanWaitTimeoutMs: Long = DEFAULT_HUMAN_WAIT_TIMEOUT_MS,
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    /** Sent in `X-Gateway-Token` when set: AgentOS in auth mode reads the identity header only with it. */
    private val gatewayToken: String? = null,
) {

    /** Result of a REST catch-up: the durable events seen, plus the verdict they derive (null = not terminal). */
    data class ReconcileResult(
        val events: List<CaseEventView>,
        val verdict: AgentOsExecutionVerdict?,
    )

    /**
     * Observe [caseId] until a verdict is derivable or a budget elapses.
     *
     * @param timeoutMs active-execution budget; paused while a human answer is pending.
     * @param checkpoint per-`(caseId, attemptId)` dedup/high-water state; a
     *   fresh instance means "full catch-up + eventId dedup".
     * @param reconcile REST catch-up of the durable events, invoked on every
     *   connection (the first included) once the stream is accepted, before its
     *   frames are processed. Events already seen are skipped by `eventId`.
     *   Default: no reconciler (live stream only).
     * @param onEvent sink invoked exactly once per processed (non-duplicate,
     *   non-transient, case-matching) event — useful for tests and auditing.
     * @param abandoned polled at every loop turn and at most every [ABANDON_POLL_MS] while the stream is idle;
     *   once true the observation returns [abandonedObservation] without waiting for the case.
     * @param onIntermediateVerdict called when the case waits for a human (a question, an iteration limit or a tool
     *   confirmation) while the observation keeps going. Called once per wait; an AMBIGUOUS confirmation, which
     *   pauses again on the same ref after a resume, is notified again.
     * @param onAnswerObserved called for every `AnswerEvent` of the case (the answer to a `queryUser` question), on
     *   the live stream and on the REST catch-up alike. It is only about answers: it is never called for the resume
     *   of a pause.
     * @param onPauseResumed called once, with the resume event, when the pause the observation was holding
     *   (iteration limit or tool confirmation) is resumed: a turn-starting user message, a `RUNNING` status or, for
     *   a confirmation, its `ConfirmationResolvedEvent`. It is never called for a question.
     */
    fun observe(
        caseId: String,
        timeoutMs: Long,
        externalUserId: String? = null,
        checkpoint: EventCheckpoint = EventCheckpoint(),
        context: VerdictDeriver.DerivationContext = VerdictDeriver.DerivationContext(caseId),
        reconcile: (String) -> ReconcileResult? = { null },
        abandoned: () -> Boolean = { false },
        onEvent: (CaseEventView) -> Unit = {},
        onIntermediateVerdict: (AgentOsExecutionVerdict.WaitingHuman) -> Unit = {},
        onAnswerObserved: (CaseEventView) -> Unit = {},
        onPauseResumed: (CaseEventView) -> Unit = {},
    ): AgentOsExecutionVerdict {
        var activeBudgetMs = timeoutMs
        var deadline = now() + activeBudgetMs
        var phase: HumanWaitPhase = HumanWaitPhase.Active
        var reconnects = 0
        fun recordActivity() {
            reconnects = 0
            if (phase is HumanWaitPhase.Active) {
                activeBudgetMs = timeoutMs
                deadline = now() + activeBudgetMs
            }
        }
        fun handleIntermediate(verdict: AgentOsExecutionVerdict.WaitingHuman) {
            val current = phase
            if (current is HumanWaitPhase.WaitingHuman && current.questionRef == verdict.questionRef) return
            val observedAt = now()
            if (current is HumanWaitPhase.Active) {
                activeBudgetMs = (deadline - observedAt).coerceAtLeast(0)
            }
            phase = HumanWaitPhase.WaitingHuman(verdict.questionRef, observedAt + humanWaitTimeoutMs, verdict.waitKind)
            onIntermediateVerdict(verdict)
        }
        fun onQuestionLifecycle(event: CaseEventView, current: HumanWaitPhase.WaitingHuman) {
            if (event.answeredQuestionId == current.questionRef) {
                phase = HumanWaitPhase.WaitingForResume(current.questionRef)
                deadline = now() + activeBudgetMs
            }
        }
        fun onPauseLifecycle(event: CaseEventView, current: HumanWaitPhase.WaitingHuman) {
            if (!VerdictDeriver.isResumeEvent(event, current.questionRef, current.waitKind)) return
            val running = event.type == CaseEventView.CASE_STATUS_EVENT && event.status == "RUNNING"
            phase = if (running) HumanWaitPhase.Active else HumanWaitPhase.WaitingForResume(current.questionRef)
            deadline = now() + activeBudgetMs
            onPauseResumed(event)
        }
        fun applyLifecycleEvent(event: CaseEventView) {
            when (val current = phase) {
                is HumanWaitPhase.WaitingHuman ->
                    if (current.waitKind == VerdictDeriver.WAIT_KIND_QUESTION) {
                        onQuestionLifecycle(event, current)
                    } else {
                        onPauseLifecycle(event, current)
                    }
                is HumanWaitPhase.WaitingForResume -> {
                    val resumedBySelection = event.selectedQuestionId == current.questionRef
                    val resumedByStatus = event.type == CaseEventView.CASE_STATUS_EVENT && event.status == "RUNNING"
                    if (resumedBySelection || resumedByStatus) phase = HumanWaitPhase.Active
                }
                HumanWaitPhase.Active -> Unit
            }
        }
        fun currentDeadline(): Long = when (val current = phase) {
            is HumanWaitPhase.WaitingHuman -> current.deadline
            else -> deadline
        }
        fun timeoutVerdict(): AgentOsExecutionVerdict = when (val current = phase) {
            is HumanWaitPhase.WaitingHuman -> humanWaitTimeout(caseId, current)
            else -> observationTimeout(caseId)
        }
        // Seed from the warm checkpoint (fresh start ⇒ empty ⇒ full catch-up + dedup).
        val observed = checkpoint.events().toMutableList()
        fun evaluateVerdict(): AgentOsExecutionVerdict? {
            val verdict = VerdictDeriver.derive(observed, context) ?: return null
            return when (verdict) {
                is AgentOsExecutionVerdict.WaitingHuman -> {
                    handleIntermediate(verdict)
                    null
                }
                else -> if (phase is HumanWaitPhase.WaitingForResume) null else verdict
            }
        }
        // REST catch-up of the durable events, run by streamOnce once a connection is accepted. A failure never
        // ends the observation: the stream goes on.
        fun catchUp(): StreamOutcome? {
            val result: ReconcileResult? = try {
                reconcile(caseId)
            } catch (_: Exception) {
                null
            }
            if (result == null) return null
            for (event in result.events) {
                if (event.caseId != caseId || event.isTransient()) continue
                if (checkpoint.record(event)) {
                    recordActivity()
                    observed.add(event)
                    onEvent(event)
                    applyLifecycleEvent(event)
                    if (event.type == CaseEventView.ANSWER_EVENT) onAnswerObserved(event)
                }
            }
            return evaluateVerdict()?.let(StreamOutcome::Verdict)
        }
        observed.forEach(::applyLifecycleEvent)
        var connectedOnce = false
        while (true) {
            if (abandoned()) return abandonedObservation(caseId)
            if (connectedOnce) {
                if (now() >= currentDeadline()) return timeoutVerdict()
                if (reconnects >= maxReconnects) {
                    if (phase is HumanWaitPhase.WaitingHuman) {
                        reconnects = 0
                    } else {
                        return AgentOsExecutionVerdict.Indeterminate(
                            VerdictDeriver.RECONNECT_BUDGET_EXHAUSTED,
                            mapOf("caseId" to caseId, "reconnects" to reconnects),
                        )
                    }
                }
                val delay = backoffDelay(reconnects)
                reconnects++
                if (now() + delay >= currentDeadline()) return timeoutVerdict()
                try {
                    // Slept in slices so that an abandonment is noticed without waiting for the whole backoff.
                    var slept = 0L
                    while (slept < delay) {
                        if (abandoned()) return abandonedObservation(caseId)
                        val slice = minOf(delay - slept, ABANDON_POLL_MS)
                        sleep(slice)
                        slept += slice
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return interruptedObservation(caseId)
                }
            }
            when (
                val outcome = streamOnce(
                    caseId, externalUserId, checkpoint,
                    ::currentDeadline, ::recordActivity, observed, onEvent, onAnswerObserved, ::applyLifecycleEvent, ::evaluateVerdict,
                    ::catchUp, abandoned,
                )
            ) {
                is StreamOutcome.Verdict -> return outcome.verdict
                StreamOutcome.Timeout -> return timeoutVerdict()
                StreamOutcome.Interrupted -> return interruptedObservation(caseId)
                StreamOutcome.Abandoned -> return abandonedObservation(caseId)
                StreamOutcome.Dropped -> connectedOnce = true
            }
        }
    }

    private fun observationTimeout(caseId: String): AgentOsExecutionVerdict =
        AgentOsExecutionVerdict.Indeterminate(
            VerdictDeriver.OBSERVATION_TIMEOUT,
            mapOf("caseId" to caseId),
        )

    private fun humanWaitTimeout(caseId: String, current: HumanWaitPhase.WaitingHuman): AgentOsExecutionVerdict =
        AgentOsExecutionVerdict.Indeterminate(
            VerdictDeriver.HUMAN_WAIT_TIMEOUT,
            mapOf(
                "caseId" to caseId,
                "questionRef" to current.questionRef,
                "waitKind" to current.waitKind,
                "humanWaitTimeoutMs" to humanWaitTimeoutMs,
            ),
        )

    private fun interruptedObservation(caseId: String): AgentOsExecutionVerdict =
        AgentOsExecutionVerdict.Interrupted(
            "SSE observation interrupted",
            mapOf("caseId" to caseId),
        )

    /** The observation was abandoned on purpose after a user Stop: the verdict says so, whatever the case state. */
    private fun abandonedObservation(caseId: String): AgentOsExecutionVerdict =
        AgentOsExecutionVerdict.Interrupted(
            OBSERVATION_ABANDONED,
            mapOf("caseId" to caseId),
        )

    private sealed interface HumanWaitPhase {
        data object Active : HumanWaitPhase
        data class WaitingHuman(val questionRef: String, val deadline: Long, val waitKind: String) : HumanWaitPhase
        data class WaitingForResume(val questionRef: String) : HumanWaitPhase
    }

    private sealed interface StreamOutcome {
        data class Verdict(val verdict: AgentOsExecutionVerdict) : StreamOutcome
        data object Dropped : StreamOutcome
        data object Timeout : StreamOutcome
        data object Interrupted : StreamOutcome
        data object Abandoned : StreamOutcome
    }

    private sealed interface Signal {
        data class Line(val value: String) : Signal
        data object End : Signal
    }

    private fun streamOnce(
        caseId: String,
        externalUserId: String?,
        checkpoint: EventCheckpoint,
        deadline: () -> Long,
        onActivity: () -> Unit,
        observed: MutableList<CaseEventView>,
        onEvent: (CaseEventView) -> Unit,
        onAnswerObserved: (CaseEventView) -> Unit,
        onLifecycleEvent: (CaseEventView) -> Unit,
        evaluateVerdict: () -> AgentOsExecutionVerdict?,
        catchUp: () -> StreamOutcome?,
        abandoned: () -> Boolean,
    ): StreamOutcome {
        val requestBuilder = HttpRequest.newBuilder()
            .uri(URI.create("${baseUrl.trimEnd('/')}/api/cases/$caseId/events?includePreviousEvents=false"))
            .header("Accept", "text/event-stream")
            .GET()
        if (!externalUserId.isNullOrBlank()) requestBuilder.header("X-External-User-Id", externalUserId)
        if (!gatewayToken.isNullOrBlank()) requestBuilder.header("X-Gateway-Token", gatewayToken)
        val response = try {
            httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
        } catch (_: Exception) {
            return StreamOutcome.Dropped
        }
        if (response.statusCode() !in 200..299) {
            try {
                response.body().close()
            } catch (_: Exception) {
                // ignored — the connection is dead either way
            }
            return StreamOutcome.Dropped
        }
        val body = response.body()
        val signals = ArrayBlockingQueue<Signal>(SIGNAL_QUEUE_CAPACITY)
        val reader = thread(start = true, isDaemon = true, name = "agentos-sse-$caseId") {
            try {
                body.bufferedReader(Charsets.UTF_8).use { buffered ->
                    while (true) {
                        val line = buffered.readLine() ?: break
                        try {
                            signals.put(Signal.Line(line))
                        } catch (_: InterruptedException) {
                            return@thread
                        }
                    }
                }
            } catch (_: Exception) {
                // broken stream: fall through to the End signal
            } finally {
                signals.offer(Signal.End)
            }
        }
        try {
            // The stream is accepted and already buffered by the reader: run the REST catch-up now. What the
            // stream delivered meanwhile waits in the queue and is processed afterwards (dedup by checkpoint).
            catchUp()?.let { return it }
            val parser = SseFrameParser()
            // Time already waited with no signal at all. The original single wait of min(stall window, remaining
            // budget) is kept as is, only cut into slices so that an abandonment is polled during it.
            var idleMs = 0L
            while (true) {
                if (abandoned()) return StreamOutcome.Abandoned
                val remaining = deadline() - now()
                if (remaining <= 0) return StreamOutcome.Timeout
                val wait = minOf(stallTimeoutMs - idleMs, remaining)
                val slice = minOf(wait, ABANDON_POLL_MS)
                val signal = try {
                    signals.poll(slice, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return StreamOutcome.Interrupted
                }
                if (signal == null) {
                    idleMs += slice
                    // The whole original wait elapsed without a signal: a timeout when the budget is spent, else a stall.
                    if (slice == wait) return if (now() >= deadline()) StreamOutcome.Timeout else StreamOutcome.Dropped
                    continue
                }
                idleMs = 0L
                when (signal) {
                    Signal.End -> {
                        // Flush any unterminated trailing frame before treating
                        // the close as a dropped connection.
                        val frame = parser.finish()
                        if (frame != null) {
                            handleFrame(
                                frame, caseId, checkpoint, onActivity, observed, onEvent, onAnswerObserved, onLifecycleEvent, evaluateVerdict,
                            )?.let { return it }
                        }
                        return StreamOutcome.Dropped
                    }
                    is Signal.Line -> {
                        val frame = parser.feedLine(signal.value) ?: continue
                        handleFrame(
                            frame, caseId, checkpoint, onActivity, observed, onEvent, onAnswerObserved, onLifecycleEvent, evaluateVerdict,
                        )?.let { return it }
                    }
                }
            }
        } finally {
            reader.interrupt()
            try {
                body.close()
            } catch (_: Exception) {
                // ignored — best-effort cleanup
            }
        }
    }

    /**
     * Apply the boundary rules to one dispatched frame. Returns a terminal
     * [StreamOutcome.Verdict] when the case is now decidable, null otherwise.
     */
    private fun handleFrame(
        frame: SseFrame,
        caseId: String,
        checkpoint: EventCheckpoint,
        onActivity: () -> Unit,
        observed: MutableList<CaseEventView>,
        onEvent: (CaseEventView) -> Unit,
        onAnswerObserved: (CaseEventView) -> Unit,
        onLifecycleEvent: (CaseEventView) -> Unit,
        evaluateVerdict: () -> AgentOsExecutionVerdict?,
    ): StreamOutcome.Verdict? {
        if (frame.isHeartbeat) return null // :keep-alive — liveness only
        val view = decode(frame) ?: return null
        if (view.caseId != caseId) return null // strict caseId filter
        if (view.isTransient()) {
            onActivity()
            return null // display-only, but proves active agent execution
        }
        if (!checkpoint.record(view)) return null // duplicate eventId
        onActivity()
        observed.add(view)
        onEvent(view)
        onLifecycleEvent(view)
        if (view.type == CaseEventView.ANSWER_EVENT) onAnswerObserved(view)
        return evaluateVerdict()?.let(StreamOutcome::Verdict)
    }

    private fun decode(frame: SseFrame): CaseEventView? {
        if (frame.data.isBlank()) return null
        if (frame.event != null && frame.event != CASE_EVENT_CHANNEL) return null
        val map = try {
            @Suppress("UNCHECKED_CAST")
            objectMapper.readValue(frame.data, Map::class.java) as Map<String, Any?>
        } catch (_: Exception) {
            return null
        }
        return CaseEventView.fromJson(map)
    }

    /** Bounded exponential backoff (attempt 0 → [backoffBaseMs], capped at [backoffMaxMs]). */
    private fun backoffDelay(attempt: Int): Long {
        val shift = attempt.coerceIn(0, 20)
        val exponential = backoffBaseMs * (1L shl shift)
        return minOf(backoffMaxMs, exponential)
    }

    companion object {
        const val CASE_EVENT_CHANNEL = "case-event"
        const val DEFAULT_BACKOFF_BASE_MS = 500L
        const val DEFAULT_BACKOFF_MAX_MS = 30_000L
        const val DEFAULT_MAX_RECONNECTS = 5
        const val DEFAULT_STALL_TIMEOUT_MS = 60_000L
        const val DEFAULT_HUMAN_WAIT_TIMEOUT_MS = 86_400_000L

        /** How often an idle observation checks whether it was abandoned. */
        const val ABANDON_POLL_MS = 1_000L

        /** Interrupted reason of an observation abandoned after a user Stop. */
        const val OBSERVATION_ABANDONED = "${VerdictDeriver.USER_CANCELLED_PREFIX}: observation abandoned"
        private const val SIGNAL_QUEUE_CAPACITY = 1_024
    }
}
