package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.caseEvent.DefaultCaseEventEmitter
import io.whozoss.agentos.logging.LogContext
import io.whozoss.agentos.orchestration.CaseEventEmitter
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import mu.KLogging
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Runtime execution engine for a case.
 *
 * Owns only execution state; the event log, the SSE flow and the live status live in [eventLog], published
 * read-only as [liveView].
 * All business logic is delegated back to [CaseService] through four callbacks:
 *
 * ## Admission lock
 * This instance's monitor is the admission lock, shared with [GatedRunLauncher]:
 * it serialises claiming a run against Stop and Kill. Anything holding it must be
 * short and non-blocking — no I/O, no network call, no suspension. Persisting a
 * status transition happens outside it (see [claimPending]/[publishStatus]).
 *
 * @param updateStatusCallback called whenever the runtime transitions to a new [CaseStatus].
 * @param storeEvent called for every event produced by this runtime.
 *   The service persists the event and returns the saved copy (with stable id).
 *   [eventLog] then adds it to its list and emits it on the SSE flow itself —
 *   no reference to the runtime is ever passed outward.
 * @param selectAgent resolves which agent should handle the current message.
 *   Receives the message content and the full current event history, and returns an
 *   ordered list of events to store+emit (e.g. an optional
 *   [io.whozoss.agentos.sdk.caseEvent.WarnEvent] followed by an [AgentSelectedEvent],
 *   or just an [AgentSelectedEvent] for the default agent).
 *   Returns an empty list when no agent is configured and the loop should stop.
 * @param isAgentAuthorized defensive check called by [CaseTurnExecution] when it encounters an
 *   [AgentSelectedEvent] emitted by an agent (redirect). Returns true if the target agent
 *   is accessible to the current user. Called at redirect time — not pre-computed.
 * @param runAgent fetches the named agent, runs it against the current event history,
 *   and pipes each produced event through [storeEvent]. The implementation is responsible
 *   for deciding whether to emit [AgentRunningEvent] by inspecting the event history
 *   (e.g. skip if already the most recent orchestration event, to avoid duplicates on
 *   rehydration). Error handling is the responsibility of the service implementation.
 */
class CaseRuntime(
    val id: UUID,
    val namespaceId: UUID,
    /**
     * The case's immutable creation timestamp — used to resolve the date-sharded exchange root.
     * Required (no default) so every runtime resolves the same exchange shard as the controller
     * ([io.whozoss.agentos.exchange.ExchangeController.caseRootFor]); production supplies it via [buildRuntime].
     */
    val caseCreatedAt: Instant,
    private val updateStatusCallback: (UUID, CaseStatus) -> Unit,
    storeEvent: (CaseEvent) -> CaseEvent,
    private val selectAgent: (content: List<MessageContent>, pastEvents: List<CaseEvent>) -> List<CaseEvent>,
    isAgentAuthorized: (agentName: String, userId: UUID?) -> Boolean,
    runAgent: suspend (
        agentName: String,
        events: List<CaseEvent>,
        eventsProvider: () -> List<CaseEvent>,
        userId: UUID?,
        shouldContinue: () -> Boolean,
    ) -> Unit,
    inputEvents: List<CaseEvent> = emptyList(),
    initialStatus: CaseStatus = CaseStatus.CREATED,
    emitter: DefaultCaseEventEmitter = DefaultCaseEventEmitter(),
    /**
     * Maximum number of internal steps per user message before the runtime transitions to
     * [CaseStatus.ERROR]. Configurable via [io.whozoss.agentos.config.LimitsConfigProperties].
     * Defaults to 100 to preserve the previous hardcoded value.
     */
    maxIterations: Int = 100,
) : CaseEventEmitter {
    /**
     * Guards against concurrent [run] invocations.
     * Claimed atomically at the top of [run] via [AtomicBoolean.compareAndSet];
     * released in the finally block. Callers launch [run] unconditionally —
     * the second invocation returns immediately without doing any work.
     */
    private val runInFlight = AtomicBoolean(false)

    /**
     * The live journal of the case: event log, SSE flow, live status, activity. The flag [runInFlight] stays here,
     * guarded together with the admission lock; the log only reads it.
     */
    internal val eventLog =
        CaseEventLog(id, namespaceId, caseCreatedAt, storeEvent, inputEvents, initialStatus, emitter) { runInFlight.get() }

    /** Read-only observation handle of this case, for observers that must not drive its execution. */
    val liveView: CaseLiveView get() = eventLog

    /**
     * The conversation as it effectively stands (see [CaseEventLog.effectiveConversation]). This is the single door
     * through which the runtime, the agents and their tools read the history, so that none of them ever sees a
     * message that was replaced.
     */
    private fun conversation(): List<CaseEvent> = eventLog.effectiveConversation()

    /** The effective conversation, for the validation of a re-run (see [CaseServiceImpl.addMessage]). Delegates to [eventLog]; kept until WZ-36703. */
    fun conversationSnapshot(): List<CaseEvent> = conversation()

    override val events: SharedFlow<CaseEvent> get() = eventLog.events

    override fun emit(event: CaseEvent) = eventLog.emit(event)

    /**
     * The stop requested for the current turn, [StopRequest.NOT_REQUESTED] while there is none. Raised by
     * [requestInterrupt], [requestKill] and [requestShutdownStop], reset when [run] claims the runtime.
     * The run loop exits on any request, [stoppedStatus] reads the final status from it, and
     * [agentMayContinue] tells the agent whether it must stop between its steps.
     */
    private val stopRequest = AtomicReference(StopRequest.NOT_REQUESTED)

    /**
     * The stop requested for a turn, ordered from the weakest to the strongest: [raiseStopRequest] never
     * lowers the request already recorded, so a Kill is not downgraded by a later Stop.
     *
     * [NOT_REQUESTED] is the state of a turn nobody asked to stop. It is also what a turn cancelled from
     * the outside (e.g. its caller was cancelled) finds: it ends [CaseStatus.IDLE].
     *
     * Any request other than [NOT_REQUESTED] tells the agent to stop between its steps ([agentMayContinue]), an
     * [INTERRUPT] included, so an agent that does not suspend (a loop over blocking steps) still stops at its
     * next step. Reaching an agent suspended in a tool or an LLM stream is a separate step: the cancellation of
     * the turn ([cancelInterruptedTurn]), which a Stop does in a second pass.
     *
     * @property finalStatus the status a stopped turn ends in: only a Kill is terminal. A shutdown stop
     *   ends [CaseStatus.IDLE], so a conversation kept open across a restart is not closed.
     */
    private enum class StopRequest(
        val finalStatus: CaseStatus,
    ) {
        NOT_REQUESTED(CaseStatus.IDLE),
        INTERRUPT(CaseStatus.IDLE),
        SHUTDOWN(CaseStatus.IDLE),
        KILL(CaseStatus.KILLED),
    }

    /**
     * Monotonic start time of the latest user turn. It is recorded before persistence so the
     * resulting duration includes the full locally observable path: message storage, scheduling,
     * orchestration, LLM calls, tools, and final status publication.
     */
    private val userTurnStartedAtNanos = AtomicLong(0)

    /**
     * Job of the turn executing inside [run]: from the user's message until the agents hand back to
     * the user, so it may span several agent turns (redirects, answered questions, queued commands).
     * Cancelled by [requestKill], [requestShutdownStop] and [cancelInterruptedTurn] so they reach a turn
     * suspended in a tool or an LLM stream.
     * Owned by [run] (not its caller's job), so cancelling it never cancels the caller.
     * Cancelling it is non-blocking: safe under the admission lock.
     *
     * Written by the thread running [run], read by the thread requesting the stop. A request always
     * records its stop request before reading this job, and [run] publishes it before re-reading [stopRequest], so a
     * request racing with the start of a turn is never lost. Only plain get/set are needed (no
     * compare-and-set), so `@Volatile` would suffice: it gives the same visibility and ordering.
     * AtomicReference is used to match the other shared fields of this class.
     */
    private val turnJob = AtomicReference<Job?>(null)

    /**
     * Queue of commands to execute sequentially after each agent turn completes.
     * Commands are already fully resolved by [CaseServiceImpl] before being enqueued —
     * they are plain text, never slash-commands.
     */
    private val commandQueue = ConcurrentLinkedQueue<PendingCommand>()

    /**
     * The business loop of one turn, run by [runOnce] while [runInFlight] is held. It is lock-free: the stop state and
     * the admission stay here and reach it only through the two lambdas given to [CaseTurnExecution.execute].
     * Declared after [eventLog] and [commandQueue], which it is built from.
     */
    private val turnExecution =
        CaseTurnExecution(
            eventLog = eventLog,
            commandQueue = commandQueue,
            isAgentAuthorized = isAgentAuthorized,
            runAgent = runAgent,
            updateStatus = ::updateStatus,
            submitQueuedCommand = { actor, content -> addUserMessage(actor, content) },
            onTurnEnded = ::logResponseFinished,
            maxIterations = maxIterations,
        )

    // -------------------------------------------------------------------------
    // Public state
    // -------------------------------------------------------------------------

    /**
     * Reactive view of the current [CaseStatus].
     * Updated synchronously inside [run] before and after each transition.
     * Initialised to [initialStatus] so rehydrated runtimes start with the
     * correct persisted status rather than always [CaseStatus.CREATED].
     * Consumers can combine this with [subscriptionCount] to react to the
     * conjunction of "case is idle" and "no SSE subscribers".
     * Delegates to [eventLog]; kept until WZ-36703.
     */
    val statusFlow: StateFlow<CaseStatus> get() = eventLog.status

    /**
     * Mark the current turn stopped and clear the command queue: the turn ends as [CaseStatus.IDLE].
     * `shouldContinue` turns false at once, but an agent only reads it between two steps: on its own it does
     * not interrupt a call in progress, that is the cancellation's job.
     *
     * Only marks the turn, it does not cancel it: [cancelInterruptedTurn] does, as a second step.
     * The split is deliberate, so as not to break the forge (Git workspaces) cases. A cancelled child
     * turn ends [CaseStatus.IDLE], which completes its parent's delegation, so the parent must already
     * be marked by then. The same goes for a turn held back by the launch gate: releasing it sets it
     * [CaseStatus.IDLE]. Stopping a case family is
     * therefore done in two passes (see [CaseServiceImpl.interruptCase]): mark every runtime with this
     * method, then cancel every turn with [cancelInterruptedTurn]. [requestKill] and
     * [requestShutdownStop] cancel directly because they act on a single runtime.
     *
     * Without the second step, the agent stops at its next step and the turn ends once the current
     * step of [CaseTurnExecution] returns: an agent suspended in a tool or an LLM stream is not interrupted by the
     * mark alone. The runtime stays alive and the SSE flow stays open for the next user message.
     */
    fun requestInterrupt() {
        cancelAdmission()
        commandQueue.clear()
        raiseStopRequest(StopRequest.INTERRUPT)
    }

    /**
     * Cancel the running turn if a stop is pending ([requestInterrupt] only marks it), so it does not
     * wait for a tool or an LLM stream to return. The turn then ends as [CaseStatus.IDLE], or
     * [CaseStatus.KILLED] when a Kill was requested. Does nothing while no stop is pending.
     */
    fun cancelInterruptedTurn() = cancelTurn()

    /**
     * Request permanent termination of this runtime.
     * Raises the stop request to [StopRequest.KILL] (so the run loop breaks and [run] transitions to
     * [CaseStatus.KILLED] rather than [CaseStatus.IDLE]), then cancels the running turn. Also clears
     * the command queue so no orphaned commands are left behind.
     */
    fun requestKill() {
        cancelAdmission()
        raiseStopRequest(StopRequest.KILL)
        commandQueue.clear()
        cancelTurn()
    }

    /**
     * Stop the current turn for a server shutdown that keeps the case open: the turn is cancelled,
     * as with [requestKill], but ends as [CaseStatus.IDLE].
     */
    fun requestShutdownStop() {
        cancelAdmission()
        raiseStopRequest(StopRequest.SHUTDOWN)
        commandQueue.clear()
        cancelTurn()
    }

    /** Whether a Kill was requested since the current turn started. */
    fun isKillRequested(): Boolean = stopRequest.get() == StopRequest.KILL

    private fun isStopRequested(): Boolean = stopRequest.get() != StopRequest.NOT_REQUESTED

    /** What the agent checks between its steps: any stop request (Stop, Kill, shutdown) ends its turn. */
    private fun agentMayContinue(): Boolean = !isStopRequested()

    /** Records the stop requested for the turn, never lowering a stronger request already recorded. */
    private fun raiseStopRequest(request: StopRequest) {
        stopRequest.updateAndGet { maxOf(it, request) }
    }

    /**
     * Cancels the turn job, if it is published and a stop is requested. Non-blocking. Callers raise the
     * stop request first: one racing with the publication of the job is caught by [run].
     */
    private fun cancelTurn() {
        val request = stopRequest.get()
        if (request != StopRequest.NOT_REQUESTED) {
            turnJob.get()?.cancel(CancellationException("Case $id stopped (${request.name.lowercase()})"))
        }
    }

    /**
     * Enqueue a command for sequential execution after the current agent turn.
     * Used when a prompt resolves to multiple commands.
     */
    fun enqueueCommand(content: List<MessageContent>) {
        commandQueue.add(PendingCommand(content))
    }

    /** Process-local ownership of an explicit turn, including blocking message persistence. */
    class Admission internal constructor() {
        @Volatile internal var cancelled = false
    }

    private var admission: Admission? = null
    private var admissionWriting = false

    fun pendingStatusMayPublish(): Boolean = synchronized(this) { admission?.cancelled != true }

    fun claimAdmission(): Admission? = synchronized(this) {
        // A cancelled writer retains its reservation until it leaves persistence.
        if (admissionWriting || claimPending() == null) null
        else Admission().also { admission = it; admissionWriting = true }
    }

    fun ownsAdmission(owner: Admission): Boolean = synchronized(this) {
        admission === owner && !owner.cancelled && !eventLog.status.value.isTerminal()
    }

    fun releaseAdmission(owner: Admission) = synchronized(this) {
        if (admission === owner) {
            admissionWriting = false
            if (owner.cancelled || eventLog.status.value != CaseStatus.PENDING && !isRunning()) admission = null
        }
    }

    private fun cancelAdmission() = synchronized(this) {
        admission?.cancelled = true
    }

    fun isRunning(): Boolean = runInFlight.get()

    /**
     * Drop the event [eventId] and every later one from the in-memory history, so the next agent run no
     * longer sees them, and forget the commands queued from the removed turn. Returns the number of events
     * dropped, 0 when [eventId] is not in the history. The answered questions still to resume are not kept
     * anywhere between two turns: [CaseTurnExecution] rebuilds them at the start of each turn.
     *
     * Plain truncation: holds no admission lock and does no I/O. Checking that the case is idle is the
     * caller's job ([CaseServiceImpl.rewindCase]).
     */
    fun rewindFrom(eventId: UUID): Int {
        val removed = eventLog.truncateFrom(eventId)
        if (removed > 0) {
            commandQueue.clear()
        }
        return removed
    }

    /**
     * Drop the events [eventIds] from the in-memory history (hard deletion of a message), so the next agent run no
     * longer sees them. Returns the number of events dropped.
     *
     * Plain removal: holds no admission lock and does no I/O. Checking that the case is idle is the caller's job
     * ([CaseServiceImpl.deleteMessage]).
     */
    fun removeEvents(eventIds: Collection<UUID>): Int = eventLog.removeEvents(eventIds)

    /**
     * Claim the [CaseStatus.PENDING] transition atomically, in memory only: a turn is queued and has not
     * started. [GatedRunLauncher] claims it for a turn its gate holds back, then publishes it.
     * [CaseServiceImpl.resumeSubCase] claims it without a gate and does not publish it: [run] replaces it
     * with RUNNING as soon as the turn starts.
     *
     * Takes this instance's monitor (the admission lock); a caller that claims together with its own
     * state holds the monitor around the call. Returns the [CaseStatus] to publish if the claim succeeded,
     * or `null` if the runtime is already running or already PENDING. The caller is responsible for
     * calling [publishStatus] **outside** the monitor so no blocking I/O runs under the lock.
     */
    fun claimPending(): CaseStatus? = synchronized(this) {
        if (!isRunning() && !eventLog.status.value.isTerminal() && eventLog.status.value != CaseStatus.PENDING) {
            eventLog.setStatus(CaseStatus.PENDING)
            CaseStatus.PENDING
        } else null
    }

    /**
     * Claim the [CaseStatus.IDLE] transition atomically, in memory only, for a gated turn
     * that was held back and never started (mirror of [claimPending] for the cancel path).
     *
     * Must be called under this instance's monitor (the admission lock). Returns the
     * [CaseStatus] to publish if the claim succeeded, or `null` if the runtime is
     * running or not in [CaseStatus.PENDING] state. The caller is responsible for calling
     * [publishStatus] **outside** the monitor.
     */
    fun claimCancelPending(): CaseStatus? = synchronized(this) {
        if (!isRunning() && eventLog.status.value == CaseStatus.PENDING) {
            eventLog.setStatus(CaseStatus.IDLE)
            CaseStatus.IDLE
        } else null
    }

    /**
     * Persist and broadcast a status transition that was previously claimed atomically
     * via [claimPending] or [claimCancelPending].
     *
     * **Must be called outside the admission lock** — the callback reaches
     * [CaseServiceImpl.handleStatusChange] which performs blocking Neo4j round-trips.
     */
    fun publishStatus(status: CaseStatus) = updateStatusCallback(id, status)

    /** Number of active SSE subscribers. Delegates to [eventLog]; kept until WZ-36703. */
    val subscriptionCount get() = eventLog.subscriptionCount

    /** Monotonic count of non-blocking live emissions rejected by the runtime buffer. Delegates to [eventLog]; kept until WZ-36703. */
    val deliveryFailureCount get() = eventLog.deliveryFailureCount

    /** Monotonic count of this case's activity (see [CaseLiveView.activityCount]). Delegates to [eventLog]; kept until WZ-36703. */
    val activityCount: Long get() = eventLog.activityCount

    /** Record activity without an event (see [CaseEventLog.recordActivity]). Delegates to [eventLog]; kept until WZ-36703. */
    fun recordActivity() = eventLog.recordActivity()

    /** True while a tool call of the current agent run has not answered yet (see [CaseLiveView.isToolRunning]). Delegates to [eventLog]; kept until WZ-36703. */
    val isToolRunning: Boolean get() = eventLog.isToolRunning

    /** Add events to the in-memory log only. Delegates to [eventLog]; kept until WZ-36703. */
    fun pushEvents(events: Collection<CaseEvent>) = eventLog.appendInMemory(events)

    // -------------------------------------------------------------------------
    // Event emission
    // -------------------------------------------------------------------------

    /**
     * Emit an event on this runtime's SSE flow without persisting it or adding it to the local event list.
     * Delegates to [eventLog]; kept until WZ-36703.
     */
    fun emitEvent(event: CaseEvent) = eventLog.emitTransient(event)

    // -------------------------------------------------------------------------
    // User message entry point
    // -------------------------------------------------------------------------

    /**
     * Store a user message and emit the agent-selection events.
     * Does NOT start the execution loop — the caller ([CaseService]) is responsible
     * for launching [run] in a background coroutine.
     *
     * When [sessionContext] is non-null, it is embedded directly in the [MessageEvent]
     * as [io.whozoss.agentos.sdk.caseEvent.MessageEvent.sessionContext].
     */
    fun addUserMessage(
        actor: Actor,
        content: List<MessageContent>,
        answerToEventId: UUID? = null,
        sessionContext: Map<String, Any?>? = null,
        rerunOf: UUID? = null,
    ) {
        if (logger.isDebugEnabled) {
            userTurnStartedAtNanos.set(System.nanoTime())
            logger.debug {
                "[CaseRuntime $id] addUserMessage - actor: ${actor.id}, " +
                    "content: ${content.size} part(s), answerTo: $answerToEventId"
            }
        }

        if (answerToEventId != null) {
            val questionEvent = eventLog.findById(answerToEventId)
            when {
                questionEvent == null -> {
                    logger.warn { "[CaseRuntime $id] Question event $answerToEventId not found, treating as regular message" }
                }

                questionEvent !is QuestionEvent -> {
                    logger.warn {
                        "[CaseRuntime $id] Event $answerToEventId is not a QuestionEvent " +
                            "(${questionEvent::class.simpleName}), treating as regular message"
                    }
                }

                else -> {
                    val answerText =
                        content.filterIsInstance<MessageContent.Text>().joinToString(" ") { it.content }
                    if (answerText.isBlank()) {
                        logger.warn { "[CaseRuntime $id] Answer text is blank for question $answerToEventId" }
                    } else {
                        eventLog.storeAndEmit(questionEvent.createAnswer(actor, answerText))
                        logger.debug { "[CaseRuntime $id] Answer added for question: ${questionEvent.question}" }
                        return // answer is passive — waits for agent to process it
                    }
                }
            }
        }

        eventLog.storeAndEmit(
            MessageEvent(
                caseId = id,
                namespaceId = namespaceId,
                actor = actor,
                content = content,
                sessionContext = sessionContext,
                rerunOf = rerunOf,
            ),
        )
        // The new message is already in the log: for a re-run, the conversation is cut before the replaced message,
        // so the agent is chosen from what stood before it.
        selectAgent(content, conversation()).forEach { eventLog.storeAndEmit(it) }
    }

    // -------------------------------------------------------------------------
    // Main execution loop
    // -------------------------------------------------------------------------

    /** An explicit authorized selection bypasses legacy mention/default resolution. */
    fun addAddressedMessage(actor: Actor, content: List<MessageContent>, sessionContext: Map<String, Any?>?, selection: AgentSelectedEvent,
        owner: Admission? = null): Boolean {
        eventLog.storeAndEmit(MessageEvent(caseId = id, namespaceId = namespaceId, actor = actor,
            content = content, sessionContext = sessionContext))
        if (owner != null && !ownsAdmission(owner)) return false
        eventLog.storeAndEmit(selection.copy(timestamp = Instant.now()))
        return owner == null || ownsAdmission(owner)
    }

    /** Persist and broadcast team discussion without changing execution state. Delegates to [eventLog]; kept until WZ-36703. */
    fun addHumanMessage(actor: Actor, content: List<MessageContent>, sessionContext: Map<String, Any?>? = null) {
        eventLog.publishHumanMessage(actor, content, sessionContext)
    }

    /**
     * Run the execution loop for one agent turn.
     *
     * Self-guarding: if a run is already in-flight, returns immediately.
     * Callers do not need to check [isRunning] before launching — launching
     * unconditionally via a coroutine scope is the intended pattern.
     *
     * ## Lifecycle
     * - Normal turn-end ([AgentFinishedEvent] found): transitions to [CaseStatus.IDLE].
     *   The runtime stays in `activeRuntimes` and the SSE flow stays open, ready for
     *   the next user message.
     * - Kill requested ([requestKill] called): transitions to [CaseStatus.KILLED].
     *   Terminal — the service evicts the runtime.
     * - Max iterations reached: transitions to [CaseStatus.ERROR]. Terminal.
     *
     * When the turn ends while an answered question is still waiting for its resumption (see
     * [answeredQuestionAwaiting]), another turn is run before returning. A stopped turn (Stop, shutdown stop or Kill)
     * is never followed by an automatic one.
     */
    suspend fun run(owner: Admission? = null) {
        var claimed = runOnce(owner)
        // The explicit admission, if any, belonged to the first turn and has been released with it.
        while (claimed && answeredQuestionAwaiting()) {
            logger.info { "[CaseRuntime $id] An answer arrived while the previous turn was closing, resuming" }
            claimed = runOnce(null)
        }
    }

    /**
     * Whether an answered question still has to resume its agent, in a runtime that can still run.
     *
     * An answer stored while the asking turn is closing (its [AgentFinishedEvent] is out and the UI is unlocked, but
     * [runInFlight] is not yet released) is not resumed by its own launch: the in-flight guard of [runOnce] skips it, or
     * the launch gate drops it. The pre-flight of [CaseTurnExecution.execute] only looks at the answers stored before the turn
     * started, so [run] checks again once the turn has released the runtime. The answer is added to the log before its
     * launch tries to claim the runtime, so either that launch claims it, or this check, which follows the release, sees
     * the answer. The pre-flight is idempotent (the claim is the [AgentSelectedEvent.questionId]), so seeing it twice
     * resumes it once.
     *
     * Never true after a stop of any kind: a Stop or a shutdown stop ends the turn as [CaseStatus.IDLE], so the status
     * alone does not tell it, but [stopRequest] is only reset by the next claim and still records it here. A stopped
     * turn must not be followed by an automatic one; the answered question then waits for the next user message.
     */
    private fun answeredQuestionAwaiting(): Boolean =
        !isStopRequested() && !eventLog.status.value.isTerminal() && turnExecution.hasQuestionToResume()

    /**
     * One turn of [run]: claims the runtime, runs the turn and releases the runtime.
     *
     * @return true when this call claimed the runtime and ran a turn, false when it did nothing (not the owner of the
     * admission, or a run is already in-flight).
     */
    private suspend fun runOnce(owner: Admission?): Boolean {
        val context = currentCoroutineContext()
        val claimed =
            synchronized(this) {
                // A launch admitted by a CaseLaunchGate can be cancelled by Stop or Kill before it
                // starts. Claiming the runtime and resetting the stop request must be atomic with that.
                context.ensureActive()
                if (owner != null && !ownsAdmission(owner)) return false
                if (!runInFlight.compareAndSet(false, true)) {
                    false
                } else {
                    stopRequest.set(StopRequest.NOT_REQUESTED)
                    true
                }
            }
        if (!claimed) {
            logger.debug { "[CaseRuntime $id] run() already in-flight, skipping" }
            return false
        }

        try {
            // The turn runs in its own child job so a stop cancels the turn, not run()'s caller.
            // Undispatched: the body always starts, so even a turn stopped at once publishes its status.
            // The log context is attached to the launch itself (no cancellation check on entry), so every
            // log line of the turn, on whatever thread, carries the case identity.
            coroutineScope {
                val logContext = LogContext.mdcContext(LogContext.CASE_ID to id, LogContext.NAMESPACE_ID to namespaceId)
                val turn = launch(logContext, start = CoroutineStart.UNDISPATCHED) {
                    turnExecution.execute(::agentMayContinue, ::stoppedStatus)
                }
                turnJob.set(turn)
                // A stop requested between the claim and the line above found no job to cancel.
                if (isStopRequested()) {
                    turn.cancel(CancellationException("Case $id stopped before its turn started"))
                }
            }
        } finally {
            turnJob.set(null)
            eventLog.clearToolsInFlight()
            runInFlight.set(false)
            synchronized(this) {
                if (owner != null && admission === owner && !admissionWriting) admission = null
            }
        }
        return true
    }

    private fun logResponseFinished(status: CaseStatus) {
        if (!logger.isDebugEnabled) return
        val startedAtNanos = userTurnStartedAtNanos.getAndSet(0)
        if (startedAtNanos == 0L) return
        logger.debug {
            "[CaseRuntime $id] response finished in " +
                "${(System.nanoTime() - startedAtNanos) / 1_000_000}ms (status=$status)"
        }
    }

    /** Status a stopped turn ends in: only a Kill is terminal. */
    private fun stoppedStatus(): CaseStatus = stopRequest.get().finalStatus

    private fun updateStatus(caseStatus: CaseStatus) {
        // The live status is updated first so reactive watchers (e.g. eviction watcher)
        // see the new status immediately, before the persistence round-trip completes.
        eventLog.setStatus(caseStatus)
        updateStatusCallback(id, caseStatus)
    }

    companion object : KLogging()
}

