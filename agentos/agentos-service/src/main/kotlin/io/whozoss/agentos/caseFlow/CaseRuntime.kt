package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.caseEvent.DefaultCaseEventEmitter
import io.whozoss.agentos.logging.LogContext
import io.whozoss.agentos.logging.errorSafe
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
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.run.RunOrigin
import io.whozoss.agentos.sdk.run.RunPrincipal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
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

/**
 * A command waiting for its turn, with the author it was posted by: draining it starts a turn for [actor], whoever
 * posted after it. [origin] is why that turn runs (see [RunOrigin]).
 */
private data class QueuedCommand(
    val content: List<MessageContent>,
    val actor: Actor,
    val origin: RunOrigin,
)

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
 *   and pipes each produced event through [storeEvent]. It receives the [RunPrincipal] of the turn: who the run
 *   acts for, fixed when the turn started and identical for every step of that turn (redirects included). The
 *   implementation is responsible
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
    private val isAgentAuthorized: (agentName: String, userId: UUID?) -> Boolean,
    private val runAgent: suspend (
        agentName: String,
        events: List<CaseEvent>,
        eventsProvider: () -> List<CaseEvent>,
        principal: RunPrincipal,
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
    private val maxIterations: Int = 100,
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

    private var iterationCount = 0

    /**
     * Queue of commands to execute sequentially after each agent turn completes.
     * Commands are already fully resolved by [CaseServiceImpl] before being enqueued —
     * they are plain text, never slash-commands.
     */
    private val commandQueue = ConcurrentLinkedQueue<QueuedCommand>()

    /**
     * The principal of the turn in progress: who its runs act for. Derived from the selection that started the step
     * (see [principalOfSelection]) and reused by every later step of the same turn, so that a message another member
     * posts meanwhile never changes the identity of a run that is already going. Read and written only by the thread
     * that holds [runInFlight].
     */
    private var turnPrincipal: RunPrincipal? = null

    /**
     * The principal of each agent selection a message (or a resumed question) produced, by the id of the
     * [AgentSelectedEvent]: the principal is bound to the selection the message made, never to "the last message". A
     * selection found here runs for that principal; one that is not (a redirect written by an agent) keeps the principal
     * of the turn it redirects. So a message another member posts while a run goes on cannot change who that run, or
     * its redirects, act for. After a restart the map is empty and the principal is read back from the history (the
     * [AgentRunningEvent] of a run in progress, else the message that started the turn).
     */
    private val selectionPrincipals = ConcurrentHashMap<UUID, RunPrincipal>()

    /**
     * Why the turn started by a message runs, for the messages that did not start an [RunOrigin.INTERACTIVE] turn.
     * In memory only: a restart between the message and the first [AgentRunningEvent] (which persists the origin)
     * reads such a turn as interactive.
     */
    private val originsByMessage = ConcurrentHashMap<UUID, RunOrigin>()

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
     * [processNextStep] returns: an agent suspended in a tool or an LLM stream is not interrupted by the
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
     * Enqueue a command for sequential execution after the current agent turn, as posted by [actor]: draining it
     * starts a turn acting for [actor], whoever posted since. Used when a prompt resolves to multiple commands.
     */
    fun enqueueCommand(
        content: List<MessageContent>,
        actor: Actor,
        origin: RunOrigin = RunOrigin.INTERACTIVE,
    ) {
        commandQueue.add(QueuedCommand(content, actor, origin))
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
     * dropped, 0 when [eventId] is not in the history.
     *
     * Plain truncation: holds no admission lock and does no I/O. Checking that the case is idle is the
     * caller's job ([CaseServiceImpl.rewindCase]).
     */
    fun rewindFrom(eventId: UUID): Int {
        val removed = eventLog.truncateFrom(eventId)
        if (removed > 0) {
            commandQueue.clear()
            pendingQuestionResumptions.clear()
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
     *
     * The turn this message starts acts for [actor], unless [actingAs] names another user: an answer to a tool
     * confirmation given on behalf of the user the confirmed run acts for, whose identity and credentials the run
     * keeps (see [io.whozoss.agentos.confirmation.ConfirmationAuthority]). [origin] is why the turn runs.
     */
    fun addUserMessage(
        actor: Actor,
        content: List<MessageContent>,
        answerToEventId: UUID? = null,
        sessionContext: Map<String, Any?>? = null,
        rerunOf: UUID? = null,
        origin: RunOrigin = RunOrigin.INTERACTIVE,
        actingAs: UUID? = null,
    ): UUID? {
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
                        return null // answer is passive — waits for agent to process it
                    }
                }
            }
        }

        val message =
            MessageEvent(
                caseId = id,
                namespaceId = namespaceId,
                actor = actor,
                content = content,
                sessionContext = sessionContext,
                rerunOf = rerunOf,
                actingUserId = actingAs,
            )
        if (origin != RunOrigin.INTERACTIVE) originsByMessage[message.id] = origin
        eventLog.storeAndEmit(message)
        // The new message is already in the log: for a re-run, the conversation is cut before the replaced message,
        // so the agent is chosen from what stood before it. Each selection it produces runs for its author (or for the
        // user it acts for), whatever is posted afterwards.
        val principal =
            RunPrincipal(
                userId = actingAs ?: parseUserId(actor.id),
                triggeredByEventId = message.id,
                origin = origin,
            )
        selectAgent(content, conversation()).forEach {
            val saved = eventLog.storeAndEmit(it)
            if (saved is AgentSelectedEvent) selectionPrincipals[saved.id] = principal
        }
        return message.id
    }

    // -------------------------------------------------------------------------
    // Main execution loop
    // -------------------------------------------------------------------------

    /** An explicit authorized selection bypasses legacy mention/default resolution. */
    fun addAddressedMessage(actor: Actor, content: List<MessageContent>, sessionContext: Map<String, Any?>?, selection: AgentSelectedEvent,
        owner: Admission? = null, actingAs: UUID? = null): Boolean {
        val message = eventLog.storeAndEmit(MessageEvent(caseId = id, namespaceId = namespaceId, actor = actor,
            content = content, sessionContext = sessionContext, actingUserId = actingAs))
        if (owner != null && !ownsAdmission(owner)) return false
        val saved = eventLog.storeAndEmit(selection.copy(timestamp = Instant.now()))
        // Bound to the selection this message made: whatever another member posts next cannot change who it runs for.
        selectionPrincipals[saved.id] =
            RunPrincipal(userId = actingAs ?: parseUserId(actor.id), triggeredByEventId = message.id)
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
     * the launch gate drops it. The pre-flight of [executeTurn] only looks at the answers stored before the turn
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
        !isStopRequested() && !eventLog.status.value.isTerminal() && findQuestionsToResume(conversation()).isNotEmpty()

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
                    // A new turn acts for whoever starts it: nothing of the previous one carries over.
                    turnPrincipal = null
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
                val turn = launch(logContext, start = CoroutineStart.UNDISPATCHED) { executeTurn() }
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

    /**
     * Body of [run], executed in [turnJob]. On cancellation (Stop, Kill, shutdown stop or cancelled caller),
     * closes the open turn and publishes the final status before rethrowing, so the case is never
     * left [CaseStatus.RUNNING] with a dangling [AgentRunningEvent].
     */
    private suspend fun executeTurn() {
        // DEBUG: the status change logged by CaseServiceImpl (PENDING -> RUNNING) already marks the start of the turn.
        logger.debug { "[CaseRuntime $id] run() started" }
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
            logger.debug { "[CaseRuntime $id] Exited loop → $finalStatus, iterations: $iterationCount" }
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
                    .onFailure { err -> logger.errorSafe(err) { "[CaseRuntime $id] Could not close the cancelled turn" } }
                runCatching { updateStatus(status) }
                    .onFailure { err -> logger.errorSafe(err) { "[CaseRuntime $id] Could not publish status $status" } }
                logResponseFinished(status)
            }
            throw e
        } catch (e: Exception) {
            // Whatever escaped the agent run: it can come from a provider, a tool or a template and carry their
            // content. Status and class above DEBUG; the status of the case (ERROR) is what the user sees.
            logger.errorSafe(e) { "[CaseRuntime $id] Unexpected error during execution" }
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
        eventLog.storeAndEmit(AgentFinishedEvent(namespaceId = namespaceId, caseId = id, agentId = agentId, agentName = agentName))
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
                    // The command starts a turn of its own, acting for the user who posted it, whoever posted since:
                    // the selection its message produces carries that principal.
                    turnPrincipal = null
                    addUserMessage(nextCommand.actor, nextCommand.content, origin = nextCommand.origin)
                    iterationCount = 0
                }
            }
        }
        logger.error { "[CaseRuntime $id] Maximum iterations ($maxIterations) reached" }
        return CaseStatus.ERROR
    }

    private fun updateStatus(caseStatus: CaseStatus) {
        // The live status is updated first so reactive watchers (e.g. eviction watcher)
        // see the new status immediately, before the persistence round-trip completes.
        eventLog.setStatus(caseStatus)
        updateStatusCallback(id, caseStatus)
    }

    /**
     * Run [agentName] on the current conversation. Its flow has completed when this returns, so a tool call it left
     * unanswered (a tool whose cancellation escaped the agent) never will be: it no longer counts as running.
     */
    private suspend fun runAgentOnConversation(
        agentName: String,
        principal: RunPrincipal,
    ) {
        try {
            runAgent(agentName, conversation(), { conversation() }, principal) { agentMayContinue() }
        } finally {
            eventLog.clearToolsInFlight()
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
                    logger.debug { "[CaseRuntime $id] Agent finished turn, yielding until next user message" }
                    return StepResult.AGENT_FINISHED
                }

                is AgentRunningEvent -> {
                    // Rehydration: agent was running when the case crashed. It keeps the identity it was running
                    // with, read from the event, and not the one of whoever posted last.
                    logger.info { "[CaseRuntime $id] Rehydrating from AgentRunningEvent for agent: ${event.agentName}" }
                    val restored = turnPrincipal ?: principalOfRunning(event, events).also { turnPrincipal = it }
                    runAgentOnConversation(event.agentName, restored)
                    return StepResult.CONTINUE
                }

                is AgentSelectedEvent -> {
                    logger.debug { "[CaseRuntime $id] Found AgentSelectedEvent for agent: ${event.agentName}" }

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
                        eventLog.storeAndEmit(
                            WarnEvent(
                                namespaceId = namespaceId,
                                caseId = id,
                                message =
                                    "Agent ${event.agentName} could not complete the task, " +
                                        "try rephrasing, precising or addressing another agent.",
                            ),
                        )
                        eventLog.storeAndEmit(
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

                    // The principal is fixed for the turn: a selection a message or a resumed question produced carries
                    // its own, a redirect written by an agent keeps the one of the turn, and only a turn nobody gave a
                    // principal to (after a restart) reads it from the history.
                    val principal = principalOfSelection(event, events)
                    val userId = principal.userId
                    if (!isAgentAuthorized(event.agentName, userId)) {
                        logger.warn {
                            "[CaseRuntime $id] Agent '${event.agentName}' is not accessible " +
                                "to user $userId — redirect blocked"
                        }
                        eventLog.storeAndEmit(
                            WarnEvent(
                                namespaceId = namespaceId,
                                caseId = id,
                                message = "Agent '${event.agentName}' is not accessible to the current user",
                            ),
                        )
                        return StepResult.STOP
                    }
                    runAgentOnConversation(event.agentName, principal)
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
        val selection =
            eventLog.storeAndEmit(
                AgentSelectedEvent(
                    namespaceId = namespaceId,
                    caseId = id,
                    agentId = question.agentId,
                    agentName = question.agentName,
                    questionId = question.id,
                ),
            )
        // The resumed run acts for the user the asking run acted for, not for whoever answered or posted last.
        selectionPrincipals[selection.id] = principalOfQuestion(question, conversation())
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
     * The principal a selection runs for: the one stored for the message or question that produced it, else (a redirect
     * written by an agent) the principal of the turn in progress, else (a turn found after a restart, with nothing in
     * memory) the one read back from the history. The result becomes the principal of the turn.
     */
    private fun principalOfSelection(
        selection: AgentSelectedEvent,
        events: List<CaseEvent>,
    ): RunPrincipal =
        (selectionPrincipals[selection.id] ?: turnPrincipal ?: principalOfTurn(events)).also { turnPrincipal = it }

    private fun lastTurnMessage(events: List<CaseEvent>): MessageEvent? =
        events.filterIsInstance<MessageEvent>().lastOrNull { it.actor.role == ActorRole.USER && it.startsAgentTurn }

    /**
     * The principal of a turn that starts from the conversation as it stands: the message that started the last turn.
     * Used for the first step of a turn nobody gave a principal to (a turn started by a posted message); later steps
     * of the same turn reuse [turnPrincipal].
     */
    private fun principalOfTurn(events: List<CaseEvent>): RunPrincipal = principalOfMessage(lastTurnMessage(events))

    /**
     * The principal of the turn a message started: the user it acts for when the message says so (an answer to a tool
     * confirmation given for the run's own principal), else its author.
     */
    private fun principalOfMessage(message: MessageEvent?): RunPrincipal =
        RunPrincipal(
            userId = message?.actingUserId ?: message?.actor?.id?.let(::parseUserId),
            triggeredByEventId = message?.id,
            origin = message?.let { originsByMessage[it.id] } ?: RunOrigin.INTERACTIVE,
        )

    /**
     * The principal of the run a question resumes: the one recorded on the question by the run that asked it. A
     * question recorded before principals existed falls back to the message that started the last turn.
     */
    private fun principalOfQuestion(
        question: QuestionEvent,
        events: List<CaseEvent>,
    ): RunPrincipal {
        val answerId = events.filterIsInstance<AnswerEvent>().firstOrNull { it.questionId == question.id }?.id
        val fromTurn = principalOfTurn(events)
        return RunPrincipal(
            userId = question.actingUserId ?: fromTurn.userId,
            triggeredByEventId = answerId ?: question.id,
            origin = fromTurn.origin,
        )
    }

    /**
     * The principal of a run found open after a restart: the identity and origin persisted on its
     * [AgentRunningEvent], else (an event recorded before they existed) the message that started the turn.
     */
    private fun principalOfRunning(
        running: AgentRunningEvent,
        events: List<CaseEvent>,
    ): RunPrincipal {
        val trigger = running.triggeredByEventId?.let { id -> events.firstOrNull { it.id == id } as? MessageEvent }
        val fallback = if (trigger != null) principalOfMessage(trigger) else principalOfTurn(events)
        return RunPrincipal(
            userId = running.actingUserId ?: fallback.userId,
            triggeredByEventId = running.triggeredByEventId ?: fallback.triggeredByEventId,
            origin = running.runOrigin ?: fallback.origin,
        )
    }

    private fun parseUserId(value: String): UUID? = runCatching { UUID.fromString(value) }.getOrNull()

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
