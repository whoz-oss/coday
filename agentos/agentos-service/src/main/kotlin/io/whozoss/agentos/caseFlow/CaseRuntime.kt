package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.caseEvent.DefaultCaseEventEmitter
import io.whozoss.agentos.caseEvent.InMemoryCaseEventList
import io.whozoss.agentos.caseEvent.effectiveConversation
import io.whozoss.agentos.logging.LogContext
import io.whozoss.agentos.orchestration.CaseEventEmitter
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mu.KLogging
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Holds a pending command to be executed sequentially after the current agent turn. */
private data class PendingCommand(
    val content: List<MessageContent>,
)

/**
 * Runtime execution engine for a case.
 *
 * Owns only execution state: the event list, the SSE flow, and the stop requested for the turn, if any.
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
 *   The runtime then adds it to its list and emits it on the SSE flow itself —
 *   no reference to the runtime is ever passed outward.
 * @param selectAgent resolves which agent should handle the current message.
 *   Receives the message content and the full current event history, and returns an
 *   ordered list of events to store+emit (e.g. an optional
 *   [io.whozoss.agentos.sdk.caseEvent.WarnEvent] followed by an [AgentSelectedEvent],
 *   or just an [AgentSelectedEvent] for the default agent).
 *   Returns an empty list when no agent is configured and the loop should stop.
 * @param isAgentAuthorized defensive check called when [processNextStep] encounters an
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
    private val storeEvent: (CaseEvent) -> CaseEvent,
    private val selectAgent: (content: List<MessageContent>, pastEvents: List<CaseEvent>) -> List<CaseEvent>,
    private val isAgentAuthorized: (agentName: String, userId: UUID?) -> Boolean,
    private val runAgent: suspend (
        agentName: String,
        events: List<CaseEvent>,
        eventsProvider: () -> List<CaseEvent>,
        userId: UUID?,
        shouldContinue: () -> Boolean,
    ) -> Unit,
    inputEvents: List<CaseEvent> = emptyList(),
    initialStatus: CaseStatus = CaseStatus.CREATED,
    private val emitter: DefaultCaseEventEmitter = DefaultCaseEventEmitter(),
    /**
     * Maximum number of internal steps per user message before the runtime transitions to
     * [CaseStatus.ERROR]. Configurable via [io.whozoss.agentos.config.LimitsConfigProperties].
     * Defaults to 100 to preserve the previous hardcoded value.
     */
    private val maxIterations: Int = 100,
) : CaseEventEmitter by emitter {
    /** The whole log of the case, re-runs included. Read it through [conversation] to reason on it. */
    private val eventList = InMemoryCaseEventList(inputEvents)

    /**
     * The conversation as it effectively stands: the log without what a re-run of a user message cut off
     * (see [effectiveConversation]). This is the single door through which the runtime, the agents and their
     * tools read the history, so that none of them ever sees a message that was replaced.
     */
    private fun conversation(): List<CaseEvent> = eventList.getAll().effectiveConversation()

    /** The effective conversation, for the validation of a re-run (see [CaseServiceImpl.addMessage]). */
    fun conversationSnapshot(): List<CaseEvent> = conversation()

    /**
     * The stop requested for the current turn, [StopRequest.NOT_REQUESTED] while there is none. Raised by
     * [requestInterrupt], [requestKill] and [requestShutdownStop], reset when [run] claims the runtime.
     * The run loop exits on any request, [stoppedStatus] reads the final status from it, and
     * [agentMayContinue] tells the agent whether it must stop between its steps.
     */
    private val stopRequest = AtomicReference(StopRequest.NOT_REQUESTED)

    /** What [processNextStep] signals back to the run loop. */
    private enum class StepResult { CONTINUE, AGENT_FINISHED, STOP }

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
     * Guards against concurrent [run] invocations.
     * Claimed atomically at the top of [run] via [AtomicBoolean.compareAndSet];
     * released in the finally block. Callers launch [run] unconditionally —
     * the second invocation returns immediately without doing any work.
     */
    private val runInFlight = AtomicBoolean(false)

    /**
     * Monotonic start time of the latest user turn. It is recorded before persistence so the
     * resulting duration includes the full locally observable path: message storage, scheduling,
     * orchestration, LLM calls, tools, and final status publication.
     */
    private val userTurnStartedAtNanos = AtomicLong(0)

    /** Backs [activityCount]. */
    private val activity = AtomicLong(0)

    /** Backs [isToolRunning]: ids of the tool requests emitted by the current agent run and not answered yet. */
    private val toolsInFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()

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

    private var iterationCount = 0

    /**
     * Queue of commands to execute sequentially after each agent turn completes.
     * Commands are already fully resolved by [CaseServiceImpl] before being enqueued —
     * they are plain text, never slash-commands.
     */
    private val commandQueue = ConcurrentLinkedQueue<PendingCommand>()

    /**
     * Questions found answered during the pre-flight, after the first one has been
     * scheduled. They are deliberately executed one at a time by [runTurns].
     *
     * The runtime is single-threaded while [runInFlight] is held: persisting all
     * AgentSelectedEvents up front would make the newest selection hide earlier ones
     * from [processNextStep]'s backwards scan. Keeping this queue lets each completed
     * resumption yield before the next selection is emitted.
     */
    private val pendingQuestionResumptions = ArrayDeque<QuestionEvent>()

    private val _statusFlow = MutableStateFlow(initialStatus)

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
     */
    val statusFlow: StateFlow<CaseStatus> = _statusFlow.asStateFlow()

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
     * [processNextStep] returns: an agent suspended in a tool or an LLM stream is not interrupted by the
     * mark alone. The runtime stays alive and the SSE flow stays open for the next user message.
     */
    fun requestInterrupt() {
        synchronized(this) {
            cancelAdmission()
            commandQueue.clear()
            raiseStopRequest(StopRequest.INTERRUPT)
        }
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
        synchronized(this) {
            cancelScheduledRestart()
            cancelAdmission()
            raiseStopRequest(StopRequest.KILL)
        }
        commandQueue.clear()
        cancelTurn()
    }

    /**
     * Stop the current turn for a server shutdown that keeps the case open: the turn is cancelled,
     * as with [requestKill], but ends as [CaseStatus.IDLE].
     */
    fun requestShutdownStop() {
        synchronized(this) {
            cancelScheduledRestart()
            cancelAdmission()
            raiseStopRequest(StopRequest.SHUTDOWN)
        }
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
    fun enqueueCommand(content: List<MessageContent>, owner: Admission? = null) {
        synchronized(this) {
            if (owner == null || ownsAdmission(owner)) commandQueue.add(PendingCommand(content))
        }
    }

    /** Process-local ownership of an explicit turn, including blocking message persistence. */
    class Admission internal constructor() {
        @Volatile internal var cancelled = false
    }

    data class RestartRequest(
        val actor: Actor,
        val content: List<MessageContent>,
        val rerunOf: UUID,
        val sessionContext: Map<String, Any?>?,
    )

    data class LaunchedRestart(val owner: Admission, val messageId: UUID)

    // Lock order: editLock, turnBoundaryLock, admission monitor. Only the first two may span I/O.
    internal val editLock = ReentrantLock()
    internal val turnBoundaryLock = ReentrantLock()
    private var scheduledRestart: RestartRequest? = null
    private var scheduledRestartArmed = false
    private var restartMessageId: UUID? = null
    private var launchedRestart: LaunchedRestart? = null

    fun scheduleRestartIfRunning(request: RestartRequest): Boolean = synchronized(this) {
        if (!isRunning() && _statusFlow.value != CaseStatus.PENDING) {
            return@synchronized false
        }
        scheduledRestart = request
        scheduledRestartArmed = false
        true
    }

    fun armScheduledRestart(request: RestartRequest): Unit = synchronized(this) {
        if (scheduledRestart === request) scheduledRestartArmed = true
    }

    // A failed Stop must not leave an unarmed request suppressing IDLE post-processing indefinitely.
    fun cancelScheduledRestart(request: RestartRequest? = null): Boolean = synchronized(this) {
        if (scheduledRestart == null || (request != null && scheduledRestart !== request)) return@synchronized false
        scheduledRestart = null
        scheduledRestartArmed = false
        true
    }

    fun hasScheduledRestart(): Boolean = synchronized(this) { scheduledRestart != null }

    fun takeScheduledRestart(): RestartRequest? = synchronized(this) {
        if (!scheduledRestartArmed) return@synchronized null
        scheduledRestart.also { cancelScheduledRestart() }
    }

    fun takeRestartMessageId(): UUID? = synchronized(this) {
        restartMessageId.also { restartMessageId = null }
    }

    fun markRestartLaunched(owner: Admission): Boolean = synchronized(this) {
        if (!ownsAdmission(owner)) return@synchronized false
        val messageId = takeRestartMessageId() ?: return@synchronized false
        launchedRestart = LaunchedRestart(owner, messageId)
        true
    }

    fun takeAbandonedRestart(): LaunchedRestart? = synchronized(this) {
        launchedRestart?.takeIf { it.owner.cancelled }?.also { launchedRestart = null }
    }

    fun takeRestartMarker(owner: Admission): LaunchedRestart? = synchronized(this) {
        launchedRestart?.takeIf { it.owner === owner }?.also { launchedRestart = null }
    }

    fun closeAbandonedTurn(restart: LaunchedRestart): Boolean = turnBoundaryLock.withLock {
        val lastMessage = conversation().lastOrNull { it is MessageEvent && it.actor.role == ActorRole.USER && it.startsAgentTurn }
        if (lastMessage?.id != restart.messageId) return@withLock false
        closeAgentLeftOpenByCurrentTurn()
        true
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
        admission === owner && !owner.cancelled && !_statusFlow.value.isTerminal()
    }

    fun releaseAdmission(owner: Admission) = synchronized(this) {
        if (admission === owner) {
            admissionWriting = false
            if (owner.cancelled || _statusFlow.value != CaseStatus.PENDING && !isRunning()) admission = null
        }
    }

    private fun cancelAdmission() = synchronized(this) {
        admission?.cancelled = true
    }

    fun isRunning(): Boolean = runInFlight.get()

    /**
     * Drop the event [eventId] and every later one from the in-memory history, so the next agent run no
     * longer sees them, and forget the commands queued from the removed turn. Returns the number of events
     * dropped, 0 when [eventId] is not in the history.
     *
     * Plain truncation: holds no admission lock and does no I/O. Checking that the case is idle is the
     * caller's job ([CaseServiceImpl.rewindCase]).
     */
    fun rewindFrom(eventId: UUID): Int {
        val removed = eventList.removeFrom(eventId)
        if (removed > 0) {
            commandQueue.clear()
            pendingQuestionResumptions.clear()
        }
        return removed
    }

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
        if (!isRunning() && !_statusFlow.value.isTerminal() && _statusFlow.value != CaseStatus.PENDING) {
            _statusFlow.value = CaseStatus.PENDING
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
        if (!isRunning() && _statusFlow.value == CaseStatus.PENDING) {
            _statusFlow.value = CaseStatus.IDLE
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

    /** Number of active SSE subscribers. Useful as a synchronisation barrier in tests. */
    val subscriptionCount get() = emitter.subscriptionCount

    /** Monotonic count of non-blocking live emissions rejected by the runtime buffer. */
    val deliveryFailureCount get() = emitter.deliveryFailureCount

    /**
     * Monotonic count of this case's activity: every event it emits and every [recordActivity].
     * Only its changes matter: a delegation waiting on this case compares two readings to tell a
     * sub-case that is working from a silent one.
     */
    val activityCount: Long get() = activity.get()

    /**
     * Record activity without an event. A delegation relays the activity of the sub-case it waits on
     * to its own case this way, so that a delegation waiting on that case sees it working too.
     */
    fun recordActivity() {
        activity.incrementAndGet()
    }

    /**
     * True while a tool call of the current agent run has started and not answered yet. A delegation waiting on
     * this case does not count that time against its inactivity budget: the tool's own timeout bounds it
     * (a bash command, an MCP or an HTTP call), and a build or a test run legitimately stays silent for minutes.
     * Agent runs are serial, so whatever is left when a run ends (a cancelled tool, a tool whose cancellation
     * escaped, never answers) is dropped then, see [runAgentOnConversation].
     */
    val isToolRunning: Boolean get() = toolsInFlight.isNotEmpty()

    fun pushEvents(events: Collection<CaseEvent>) {
        events.forEach { eventList.add(it) }
    }

    // -------------------------------------------------------------------------
    // Event emission
    // -------------------------------------------------------------------------

    /**
     * Persist an event via the service callback, then add it to the local list and
     * emit it on the SSE flow. The runtime never passes itself to the service.
     */
    private fun storeAndEmitEvent(event: CaseEvent): CaseEvent {
        val saved = storeEvent(event)
        eventList.add(saved)
        emit(saved)
        return saved
    }

    /**
     * Emit an event on this runtime's SSE flow
     * without persisting or adding it to the local event list.
     */
    fun emitEvent(event: CaseEvent) {
        emit(event)
    }

    /** Every live emission, stored or not, is activity of the case (see [activityCount]). */
    override fun emit(event: CaseEvent) {
        recordActivity()
        when (event) {
            is ToolRequestEvent -> toolsInFlight.add(event.toolRequestId)
            is ToolResponseEvent -> toolsInFlight.remove(event.toolRequestId)
            else -> Unit
        }
        emitter.emit(event)
    }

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
        owner: Admission? = null,
    ): Boolean = turnBoundaryLock.withLock {
        if (owner != null && !ownsAdmission(owner)) return@withLock false
        if (logger.isDebugEnabled) {
            userTurnStartedAtNanos.set(System.nanoTime())
            logger.debug {
                "[CaseRuntime $id] addUserMessage - actor: ${actor.id}, " +
                    "content: ${content.size} part(s), answerTo: $answerToEventId"
            }
        }

        if (answerToEventId != null) {
            val questionEvent = eventList.getById(answerToEventId)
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
                        storeAndEmitEvent(questionEvent.createAnswer(actor, answerText))
                        logger.info { "[CaseRuntime $id] Answer added for question: ${questionEvent.question}" }
                        return@withLock true // answer is passive — waits for agent to process it
                    }
                }
            }
        }

        val saved = storeAndEmitEvent(
            MessageEvent(
                caseId = id,
                namespaceId = namespaceId,
                actor = actor,
                content = content,
                sessionContext = sessionContext,
                rerunOf = rerunOf,
            ),
        )
        if (owner != null) {
            synchronized(this) { restartMessageId = saved.id }
            if (!ownsAdmission(owner)) return@withLock false
        }
        // The new message is already in the log: for a re-run, the conversation is cut before the replaced message,
        // so the agent is chosen from what stood before it.
        val selection = selectAgent(content, conversation())
        if (owner != null && !ownsAdmission(owner)) return@withLock false
        selection.forEach { storeAndEmitEvent(it) }
        if (owner != null && !ownsAdmission(owner)) {
            closeAgentLeftOpenByCurrentTurn()
            return@withLock false
        }
        true
    }

    // -------------------------------------------------------------------------
    // Main execution loop
    // -------------------------------------------------------------------------

    /** An explicit authorized selection bypasses legacy mention/default resolution. */
    fun addAddressedMessage(actor: Actor, content: List<MessageContent>, sessionContext: Map<String, Any?>?, selection: AgentSelectedEvent,
        owner: Admission? = null): Boolean = turnBoundaryLock.withLock {
        if (owner != null && !ownsAdmission(owner)) return@withLock false
        storeAndEmitEvent(MessageEvent(caseId = id, namespaceId = namespaceId, actor = actor,
            content = content, sessionContext = sessionContext))
        if (owner != null && !ownsAdmission(owner)) return@withLock false
        storeAndEmitEvent(selection.copy(timestamp = Instant.now()))
        owner == null || ownsAdmission(owner)
    }

    /** Persist and broadcast team discussion without changing execution state. */
    fun addHumanMessage(actor: Actor, content: List<MessageContent>, sessionContext: Map<String, Any?>? = null) {
        storeAndEmitEvent(
            MessageEvent(caseId = id, namespaceId = namespaceId, actor = actor, content = content,
                sessionContext = sessionContext, startsAgentTurn = false),
        )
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
     */
    suspend fun run(owner: Admission? = null) {
        val context = currentCoroutineContext()
        val claimed =
            synchronized(this) {
                // A launch admitted by a CaseLaunchGate can be cancelled by Stop or Kill before it
                // starts. Claiming the runtime and resetting the stop request must be atomic with that.
                context.ensureActive()
                if (owner != null && !ownsAdmission(owner)) return
                if (!runInFlight.compareAndSet(false, true)) {
                    false
                } else {
                    if (launchedRestart?.owner === owner) launchedRestart = null
                    stopRequest.set(StopRequest.NOT_REQUESTED)
                    true
                }
            }
        if (!claimed) {
            logger.debug { "[CaseRuntime $id] run() already in-flight, skipping" }
            return
        }

        try {
            // The turn runs in its own child job so a stop cancels the turn, not run()'s caller.
            // Undispatched: the body always starts, so even a turn stopped at once publishes its status.
            // The log context is attached to the launch itself (no cancellation check on entry), so every
            // log line of the turn, on whatever thread, carries the case identity.
            coroutineScope {
                val logContext = LogContext.mdcContext(LogContext.CASE_ID to id, LogContext.NAMESPACE_ID to namespaceId)
                val turn = launch(logContext, start = CoroutineStart.UNDISPATCHED) { executeTurn() }
                turnJob.set(turn)
                // A stop requested between the claim and the line above found no job to cancel.
                if (isStopRequested()) {
                    turn.cancel(CancellationException("Case $id stopped before its turn started"))
                }
            }
        } finally {
            turnJob.set(null)
            toolsInFlight.clear()
            runInFlight.set(false)
            synchronized(this) {
                if (owner != null && admission === owner && !admissionWriting) admission = null
            }
        }
    }

    /**
     * Body of [run], executed in [turnJob]. On cancellation (Stop, Kill, shutdown stop or cancelled caller),
     * closes the open turn and publishes the final status before rethrowing, so the case is never
     * left [CaseStatus.RUNNING] with a dangling [AgentRunningEvent].
     */
    private suspend fun executeTurn() {
        logger.info { "[CaseRuntime $id] run() started" }
        val statusUpdateStartedAtNanos = if (logger.isDebugEnabled) System.nanoTime() else 0L
        updateStatus(CaseStatus.RUNNING)
        if (statusUpdateStartedAtNanos != 0L) {
            logger.debug {
                "[CaseRuntime $id] RUNNING status persistence and publication completed in " +
                    "${(System.nanoTime() - statusUpdateStartedAtNanos) / 1_000_000}ms"
            }
        }
        iterationCount = 0

        try {
            // Pre-flight: resume an agent whose run was terminated by AwaitAnswer and
            // whose question has since been answered. Must come AFTER the runInFlight
            // guard (above) to avoid double execution on concurrent callers, and BEFORE
            // runTurns() so the AgentSelectedEvent is in the history before the loop
            // starts scanning backward.
            pendingQuestionResumptions.clear()
            findQuestionsToResume(conversation()).let { questions ->
                questions.firstOrNull()?.let(::resumeQuestion)
                questions.drop(1).forEach(pendingQuestionResumptions::addLast)
            }

            val finalStatus = runTurns()
            logger.info { "[CaseRuntime $id] Exited loop → $finalStatus, iterations: $iterationCount" }
            if (finalStatus != CaseStatus.IDLE) commandQueue.clear()
            updateStatus(finalStatus)
            logResponseFinished(finalStatus)
        } catch (e: CancellationException) {
            // Cancelled by a Stop, a Kill, a shutdown stop or a cancelled caller: close the turn before
            // rethrowing, so the case is never left RUNNING with a dangling AgentRunningEvent.
            withContext(NonCancellable) {
                commandQueue.clear()
                pendingQuestionResumptions.clear()
                val status = stoppedStatus()
                logger.info { "[CaseRuntime $id] Turn cancelled → $status" }
                // Emit the AgentFinishedEvent the agent could not emit (otherwise a rehydration would
                // restart it from its AgentRunningEvent). Each step is best-effort: a store failure
                // must not replace the cancellation.
                runCatching { closeAgentLeftOpenByCurrentTurn() }
                    .onFailure { err -> logger.error(err) { "[CaseRuntime $id] Could not close the cancelled turn" } }
                runCatching { updateStatus(status) }
                    .onFailure { err -> logger.error(err) { "[CaseRuntime $id] Could not publish status $status" } }
                logResponseFinished(status)
            }
            throw e
        } catch (e: Exception) {
            logger.error(e) { "[CaseRuntime $id] Unexpected error during execution" }
            commandQueue.clear()
            updateStatus(CaseStatus.ERROR)
            logResponseFinished(CaseStatus.ERROR)
        }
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

    /**
     * Emits the [AgentFinishedEvent] that an interrupted turn could not emit itself, so that the history
     * is consistent and a rehydration does not restart the agent from its [AgentRunningEvent].
     *
     * The agent is left open when the latest orchestration event since the last user message is an
     * [AgentRunningEvent] or an [AgentSelectedEvent] (selected, but not yet started or not yet finished).
     * Otherwise there is nothing to close and no event is emitted: either the turn has no orchestration
     * event at all, or its latest one is already an [AgentFinishedEvent]. Emitting that one again would
     * duplicate it in the history and on the SSE flow.
     */
    private fun closeAgentLeftOpenByCurrentTurn() {
        val events = conversation()
        val lastUserMessageIndex = events.indexOfLast { it is MessageEvent && it.actor.role == ActorRole.USER && it.startsAgentTurn }
        val lastOrchestration =
            events
                .drop(lastUserMessageIndex + 1)
                .lastOrNull { it is AgentFinishedEvent || it is AgentRunningEvent || it is AgentSelectedEvent }
        when (lastOrchestration) {
            is AgentRunningEvent -> closeAgent(lastOrchestration.agentId, lastOrchestration.agentName)
            is AgentSelectedEvent -> closeAgent(lastOrchestration.agentId, lastOrchestration.agentName)
            else -> Unit // no agent in this turn, or already closed by an AgentFinishedEvent
        }
    }

    private fun closeAgent(
        agentId: UUID,
        agentName: String,
    ) {
        storeAndEmitEvent(AgentFinishedEvent(namespaceId = namespaceId, caseId = id, agentId = agentId, agentName = agentName))
    }

    /**
     * Runs agent turns until a terminal condition is reached.
     *
     * Each call to [processNextStep] returns a [StepResult]:
     * - [StepResult.CONTINUE]: agent is mid-turn, keep stepping.
     * - [StepResult.AGENT_FINISHED]: agent completed its turn; drain the command queue.
     * - [StepResult.STOP]: kill or unrecoverable error; exit immediately.
     *
     * @return the target [CaseStatus] to transition to.
     */
    private suspend fun runTurns(): CaseStatus {
        while (iterationCount < maxIterations) {
            if (isStopRequested()) return stoppedStatus()
            logger.debug { "[CaseRuntime $id] Processing iteration $iterationCount" }
            when (processNextStep()) {
                StepResult.CONTINUE -> iterationCount++
                StepResult.STOP -> return CaseStatus.KILLED
                StepResult.AGENT_FINISHED -> {
                    if (isStopRequested()) return stoppedStatus()

                    // A pre-flight may have found several independently answered
                    // questions. Resume them in QuestionEvent history order, strictly
                    // one agent turn at a time; runInFlight remains held throughout.
                    val nextQuestion = pendingQuestionResumptions.removeFirstOrNull()
                    if (nextQuestion != null) {
                        resumeQuestion(nextQuestion)
                        iterationCount = 0
                        continue
                    }

                    val nextCommand = commandQueue.poll()
                        ?: return CaseStatus.IDLE
                    logger.info {
                        "[CaseRuntime $id] Draining command queue, ${commandQueue.size} command(s) remaining"
                    }
                    val actor =
                        resolveLastUserActor(conversation())
                            ?: return CaseStatus.ERROR
                    addUserMessage(actor, nextCommand.content)
                    iterationCount = 0
                }
            }
        }
        logger.error { "[CaseRuntime $id] Maximum iterations ($maxIterations) reached" }
        return CaseStatus.ERROR
    }

    private fun updateStatus(caseStatus: CaseStatus) {
        // _statusFlow is updated first so reactive watchers (e.g. eviction watcher)
        // see the new status immediately, before the persistence round-trip completes.
        _statusFlow.value = caseStatus
        updateStatusCallback(id, caseStatus)
    }

    /**
     * Run [agentName] on the current conversation. Its flow has completed when this returns, so a tool call it left
     * unanswered (a tool whose cancellation escaped the agent) never will be: it no longer counts as running.
     */
    private suspend fun runAgentOnConversation(
        agentName: String,
        userId: UUID?,
    ) {
        try {
            runAgent(agentName, conversation(), { conversation() }, userId) { agentMayContinue() }
        } finally {
            toolsInFlight.clear()
        }
    }

    /**
     * Inspects the event history and executes the next logical step.
     *
     * Scans backward from the most recent event, skipping orchestration events that
     * belong to prior turns. Returns:
     * - [StepResult.CONTINUE] after running the agent (more steps may follow in this turn).
     * - [StepResult.AGENT_FINISHED] when [AgentFinishedEvent] is found (turn is complete).
     * - [StepResult.STOP] when a kill is requested or no agent can be found.
     */
    private suspend fun processNextStep(): StepResult {
        val events = conversation()
        logger.debug { "[CaseRuntime $id] processNextStep - total events: ${events.size}" }

        val lastUserMessageIndex = events.indexOfLast { it is MessageEvent && it.actor.role == ActorRole.USER && it.startsAgentTurn }

        for (i in events.lastIndex downTo 0) {
            val event = events[i]

            // Skip orchestration events that predate the most recent user message:
            // they belong to a previous turn and must not re-trigger execution.
            if (i < lastUserMessageIndex &&
                (event is AgentFinishedEvent || event is AgentRunningEvent || event is AgentSelectedEvent)
            ) {
                logger.debug {
                    "[CaseRuntime $id] Skipping prior-turn ${event::class.simpleName} at index $i (lastUserMsg=$lastUserMessageIndex)"
                }
                continue
            }

            when (event) {
                is AgentFinishedEvent -> {
                    logger.info { "[CaseRuntime $id] Agent finished turn, yielding until next user message" }
                    return StepResult.AGENT_FINISHED
                }

                is AgentRunningEvent -> {
                    // Rehydration: agent was running when the case crashed.
                    logger.info { "[CaseRuntime $id] Rehydrating from AgentRunningEvent for agent: ${event.agentName}" }
                    runAgentOnConversation(event.agentName, resolveUserId(events))
                    return StepResult.CONTINUE
                }

                is AgentSelectedEvent -> {
                    logger.info { "[CaseRuntime $id] Found AgentSelectedEvent for agent: ${event.agentName}" }

                    // ── Anti-redirect-loop guard ─────────────────────────────────────────────
                    // Count how many AgentSelectedEvents for this agent name exist in the
                    // current turn (strictly after the last user MessageEvent). The current
                    // event is included in the slice — intentional, see spec.
                    val sliceStart = (lastUserMessageIndex + 1).coerceAtLeast(0)
                    val sameAgentSelectionCount =
                        events
                            .subList(sliceStart, events.size)
                            .count { it is AgentSelectedEvent && it.agentName == event.agentName }

                    if (sameAgentSelectionCount >= MAX_SAME_AGENT_SELECTIONS_PER_TURN) {
                        logger.warn {
                            "[CaseRuntime $id] Redirect loop detected for agent '${event.agentName}': " +
                                "$sameAgentSelectionCount selection(s) this turn (threshold=$MAX_SAME_AGENT_SELECTIONS_PER_TURN)"
                        }
                        storeAndEmitEvent(
                            WarnEvent(
                                namespaceId = namespaceId,
                                caseId = id,
                                message =
                                    "Agent ${event.agentName} could not complete the task, " +
                                        "try rephrasing, precising or addressing another agent.",
                            ),
                        )
                        storeAndEmitEvent(
                            AgentFinishedEvent(
                                namespaceId = namespaceId,
                                caseId = id,
                                agentId = event.agentId,
                                agentName = event.agentName,
                            ),
                        )
                        return StepResult.AGENT_FINISHED
                    }
                    // ────────────────────────────────────────────────────────────────────────

                    val userId = resolveUserId(events)
                    if (!isAgentAuthorized(event.agentName, userId)) {
                        logger.warn {
                            "[CaseRuntime $id] Agent '${event.agentName}' is not accessible " +
                                "to user $userId — redirect blocked"
                        }
                        storeAndEmitEvent(
                            WarnEvent(
                                namespaceId = namespaceId,
                                caseId = id,
                                message = "Agent '${event.agentName}' is not accessible to the current user",
                            ),
                        )
                        return StepResult.STOP
                    }
                    runAgentOnConversation(event.agentName, userId)
                    return if (isKillRequested()) StepResult.STOP else StepResult.CONTINUE
                }

                else -> { // keep scanning
                }
            }
        }

        // No AgentSelectedEvent found after the last user message.
        // selectAgent stored only a WarnEvent — stop cleanly, return to IDLE.
        logger.warn { "[CaseRuntime $id] No agent selection found in history, stopping" }
        return StepResult.AGENT_FINISHED
    }

    private fun resumeQuestion(question: QuestionEvent) {
        logger.info { "[CaseRuntime $id] Resuming agent '${question.agentName}' after user answer" }
        // Persist the per-question correlation with the selection itself. On replay,
        // this prevents exactly this question (not merely this agent) from re-running.
        storeAndEmitEvent(
            AgentSelectedEvent(
                namespaceId = namespaceId,
                caseId = id,
                agentId = question.agentId,
                agentName = question.agentName,
                questionId = question.id,
            ),
        )
    }

    /**
     * Returns every [QuestionEvent] that should trigger an agent wake-up, in their
     * deterministic event-history order.
     *
     * The caller schedules the returned questions sequentially, never concurrently.
     */
    private fun findQuestionsToResume(events: List<CaseEvent>): List<QuestionEvent> =
        events.filterIsInstance<QuestionEvent>().filter { question ->
            findLegitimateAnswerIndex(question, events) >= 0
        }

    /**
     * Returns the index of the legitimate answer for [question], or -1 when that
     * question must remain pending (or was already handled).
     */
    private fun findLegitimateAnswerIndex(question: QuestionEvent, events: List<CaseEvent>): Int {
        // Find the first LEGITIMATE answer: paired by questionId AND from the right recipient.
        // The recipient check is intentionally inside this predicate — see KDoc for why moving
        // it outside causes a permanent-deadlock bug on shared cases.
        val legitimateAnswerIndex = events.indexOfFirst { event ->
            if (event !is AnswerEvent || event.questionId != question.id) return@indexOfFirst false
            val targetUserId = question.userId
                ?: return@indexOfFirst true // unaddressed question: any respondent qualifies
            val respondentId = runCatching { UUID.fromString(event.actor.id) }.getOrElse {
                logger.debug {
                    "[CaseRuntime $id] AnswerEvent actor id '${event.actor.id}' is not a UUID — " +
                        "does not qualify as a legitimate answer for question ${question.id}"
                }
                return@indexOfFirst false
            }
            respondentId == targetUserId
        }
        if (legitimateAnswerIndex < 0) return -1

        // A durable per-question claim means this exact question was already
        // scheduled. Unlike AgentSelectedEvent, it remains unambiguous when one agent
        // has several outstanding questions.
        if (events.any { it is AgentSelectedEvent && it.questionId == question.id }) return -1

        // OAuth questions are answered inside the still-running OAuth flow; they must
        // never schedule an AwaitAnswer resumption. QuestionType is a durable, explicit
        // delivery-mode signal, unlike an AgentFinishedEvent whose ownership cannot be
        // inferred reliably when several questions are interleaved.
        return when (question.questionType) {
            QuestionType.OAUTH_AUTHORIZE -> -1
            else -> legitimateAnswerIndex
        }
    }

    /**
     * Returns the [QuestionEvent] that should trigger an agent wake-up, or null when
     * no wake-up is warranted.
     *
     * A wake-up is warranted when ALL of the following hold:
     * 1. There is at least one [QuestionEvent] in the history.
     * 2. A **legitimate** [AnswerEvent] exists for that question (see below).
     * 3. The question is not an OAuth authorization question. OAuth waits inside its
     *    existing agent run; its durable [QuestionEvent.questionType] explicitly carries
     *    that delivery mode, so it must not schedule an AwaitAnswer resumption.
     *
     * ## Legitimate answer — recipient check
     *
     * When [QuestionEvent.userId] is **null** the question is unaddressed: any
     * [AnswerEvent] paired by [AnswerEvent.questionId] qualifies.
     *
     * When [QuestionEvent.userId] is **non-null** the question is directed at a specific
     * user: the [AnswerEvent] qualifies only when `actor.id` parses as a [UUID] that
     * equals `question.userId`. If the actor id cannot be parsed (system actor, external
     * identifier), the answer does **not** qualify and the agent is not woken up; a debug
     * log is emitted for diagnosability.
     *
     * ## Why the recipient check is inside indexOfFirst — DO NOT move it out
     *
     * Using `indexOfFirst { pairedById }` and then testing the recipient afterward
     * introduces a permanent-deadlock bug on shared cases:
     *   1. Bob answers a question directed at Alice.
     *   2. `indexOfFirst` finds Bob's answer (first paired by questionId).
     *   3. The recipient check fails → return null.
     *   4. Alice answers later.
     *   5. `indexOfFirst` STILL finds Bob's answer first → stuck forever.
     *
     * The recipient predicate must therefore be part of the `indexOfFirst` call so that
     * only a legitimate answer can anchor the search.
     *
     * ## OAuth delivery mode — condition 3, do not remove
     *
     * OAuth is distinguished by [io.whozoss.agentos.sdk.caseEvent.QuestionType.OAUTH_AUTHORIZE],
     * persisted on the question itself. The OAuth flow remains alive while the user authorizes
     * and completes without an AwaitAnswer wake-up. Looking for a later [AgentFinishedEvent]
     * is not sound: with several questions, a finish cannot be assigned unambiguously from
     * event position or agent id (OAuth and AwaitAnswer ids differ). The explicit question
     * type remains correct after replay and arbitrary event interleavings.
     *
     * Multiple answered questions are evaluated independently. Their resumption
     * order is the ascending [QuestionEvent] history order, and each is completed
     * before the next is selected.
     */

    /**
     * Scans the event history backward and returns the UUID of the last user actor,
     * or null if no user message is found or the actor id is not a valid UUID.
     */
    private fun resolveUserId(events: List<CaseEvent>): UUID? =
        resolveLastUserActor(events)
            ?.id
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    /**
     * Scans the event history backward and returns the last user [Actor],
     * or null if no user message is found.
     */
    private fun resolveLastUserActor(events: List<CaseEvent>): Actor? =
        events
            .filterIsInstance<MessageEvent>()
            .lastOrNull { it.actor.role == ActorRole.USER && it.startsAgentTurn }
            ?.actor

    companion object : KLogging() {
        /**
         * Number of selections of the same agent within a single user turn above which
         * the redirect chain becomes suspicious.
         * Reserved for future use (early non-blocking warning); today it is the base
         * for computing [MAX_SAME_AGENT_SELECTIONS_PER_TURN].
         */
        internal const val REDIRECT_SUSPICION_THRESHOLD = 3

        /** Multiplier applied to [REDIRECT_SUSPICION_THRESHOLD] to derive the hard stop. */
        private const val REDIRECT_FORCE_STOP_FACTOR = 3

        /**
         * Maximum number of times the same agent may be selected within a single user turn.
         * When this count is reached the turn is closed with [CaseStatus.IDLE] — the case
         * remains alive and the user can reformulate.
         * Calibrated generously to never interrupt a legitimate orchestration chain.
         */
        internal const val MAX_SAME_AGENT_SELECTIONS_PER_TURN =
            REDIRECT_SUSPICION_THRESHOLD * REDIRECT_FORCE_STOP_FACTOR
    }
}
