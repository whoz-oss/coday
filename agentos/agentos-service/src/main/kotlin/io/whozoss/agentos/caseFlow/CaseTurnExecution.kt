package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.logging.errorSafe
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
import io.whozoss.agentos.util.coRunCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import mu.KLogging
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/** Holds a pending command to be executed sequentially after the current agent turn. */
internal data class PendingCommand(
    val content: List<MessageContent>,
)

/**
 * Executes a single turn of a case against its [CaseEventLog]: pre-flight resumption of answered questions,
 * backward-scan orchestration (redirects, anti-loop guard, authorization), sequential draining of the queued prompt
 * commands, and guaranteed closing of the open agent ([AgentFinishedEvent]) when the turn is cancelled.
 *
 * Single-turn, non-reentrant and lock-free: concurrency and stop requests belong to the caller
 * ([CaseRuntime]), which sees to it that two [execute] calls never overlap. A stop is seen only through the two
 * lambdas given to [execute].
 *
 * @param commandQueue commands to run, one after the other, once the current agent turn is over. Owned by the caller,
 *   which also fills and clears it from other threads.
 * @param isAgentAuthorized defensive check called when an agent emits an [AgentSelectedEvent] (redirect). Returns true
 *   if the target agent is accessible to the user. Called at redirect time, not pre-computed.
 * @param runAgent fetches the named agent, runs it against the current event history, and pipes each produced event
 *   to the log. The implementation decides whether to emit [AgentRunningEvent] and handles the errors of the agent.
 * @param updateStatus publishes a status transition of the case.
 * @param submitQueuedCommand stores a drained command as a new user message of an [Actor] and selects its agent
 *   ([CaseRuntime.addUserMessage]): the turn then goes on with that selection.
 * @param onTurnEnded called once with the final status of the turn, on every exit path.
 * @param maxIterations maximum number of internal steps per user message before the turn ends [CaseStatus.ERROR].
 */
internal class CaseTurnExecution(
    private val eventLog: CaseEventLog,
    private val commandQueue: ConcurrentLinkedQueue<PendingCommand>,
    private val isAgentAuthorized: (agentName: String, userId: UUID?) -> Boolean,
    private val runAgent: suspend (
        agentName: String,
        events: List<CaseEvent>,
        eventsProvider: () -> List<CaseEvent>,
        userId: UUID?,
        shouldContinue: () -> Boolean,
    ) -> Unit,
    private val updateStatus: (CaseStatus) -> Unit,
    private val submitQueuedCommand: (actor: Actor, content: List<MessageContent>) -> Unit,
    private val onTurnEnded: (CaseStatus) -> Unit,
    private val maxIterations: Int,
) {
    /** What [processNextStep] signals back to the run loop. */
    private enum class StepResult { CONTINUE, AGENT_FINISHED, STOP }

    private var iterationCount = 0

    /**
     * Questions found answered during the pre-flight, after the first one has been
     * scheduled. They are deliberately executed one at a time by [runTurns].
     *
     * The turn is single-threaded while the caller holds its in-flight guard: persisting all
     * AgentSelectedEvents up front would make the newest selection hide earlier ones
     * from [processNextStep]'s backwards scan. Keeping this queue lets each completed
     * resumption yield before the next selection is emitted.
     */
    private val pendingQuestionResumptions = ArrayDeque<QuestionEvent>()

    /**
     * The conversation as it effectively stands (see [CaseEventLog.effectiveConversation]): the single door through
     * which the turn reads the history.
     */
    private fun conversation(): List<CaseEvent> = eventLog.effectiveConversation()

    /**
     * Runs one turn. On cancellation (Stop, Kill, shutdown stop or cancelled caller), closes the open agent and
     * publishes the final status before rethrowing, so the case is never left [CaseStatus.RUNNING] with a dangling
     * [AgentRunningEvent].
     *
     * @param shouldContinue what the agent checks between its steps, passed to it as is: it is called from tool
     *   callbacks on other threads, so it must stay a plain read, independent of the coroutine context.
     * @param cancelledStatus the status a stopped turn ends in: only a Kill is terminal ([CaseStatus.KILLED]).
     */
    suspend fun execute(
        shouldContinue: () -> Boolean,
        cancelledStatus: () -> CaseStatus,
    ) {
        // DEBUG: the status change logged by CaseServiceImpl (PENDING -> RUNNING) already marks the start of the turn.
        logger.debug { "[CaseRuntime ${eventLog.id}] run() started" }
        val statusUpdateStartedAtNanos =
            when {
                logger.isDebugEnabled -> System.nanoTime()
                else -> 0L
            }
        updateStatus(CaseStatus.RUNNING)
        when {
            statusUpdateStartedAtNanos != 0L -> {
                logger.debug {
                    "[CaseRuntime ${eventLog.id}] RUNNING status persistence and publication completed in " +
                        "${(System.nanoTime() - statusUpdateStartedAtNanos) / 1_000_000}ms"
                }
            }

            else -> {
                Unit
            }
        }
        iterationCount = 0

        try {
            // Pre-flight: resume an agent whose run was terminated by AwaitAnswer and
            // whose question has since been answered. Must come AFTER the in-flight
            // guard of the caller to avoid double execution on concurrent callers, and BEFORE
            // runTurns() so the AgentSelectedEvent is in the history before the loop
            // starts scanning backward.
            pendingQuestionResumptions.clear()
            findQuestionsToResume(conversation()).let { questions ->
                questions.firstOrNull()?.let(::resumeQuestion)
                questions.drop(1).forEach(pendingQuestionResumptions::addLast)
            }

            val finalStatus = runTurns(shouldContinue, cancelledStatus)
            logger.debug { "[CaseRuntime ${eventLog.id}] Exited loop → $finalStatus, iterations: $iterationCount" }
            when {
                finalStatus != CaseStatus.IDLE -> commandQueue.clear()
                else -> Unit
            }
            updateStatus(finalStatus)
            onTurnEnded(finalStatus)
        } catch (e: CancellationException) {
            // Cancelled by a Stop, a Kill, a shutdown stop or a cancelled caller: close the turn before
            // rethrowing, so the case is never left RUNNING with a dangling AgentRunningEvent.
            withContext(NonCancellable) {
                commandQueue.clear()
                pendingQuestionResumptions.clear()
                val status = cancelledStatus()
                logger.info { "[CaseRuntime ${eventLog.id}] Turn cancelled → $status" }
                // Emit the AgentFinishedEvent the agent could not emit (otherwise a rehydration would
                // restart it from its AgentRunningEvent). Each step is best-effort: a store failure
                // must not replace the cancellation. Plain runCatching on purpose (not coRunCatching):
                // we are already handling a cancellation and rethrow it below, so nothing is swallowed,
                // whereas a stray CancellationException rethrown by the store would skip the status
                // publication and leave the case RUNNING, which is the bug this block prevents.
                runCatching { closeAgentLeftOpenByCurrentTurn() }
                    .onFailure { err -> logger.errorSafe(err) { "[CaseRuntime ${eventLog.id}] Could not close the cancelled turn" } }
                runCatching { updateStatus(status) }
                    .onFailure { err -> logger.errorSafe(err) { "[CaseRuntime ${eventLog.id}] Could not publish status $status" } }
                onTurnEnded(status)
            }
            throw e
        } catch (e: Exception) {
            // Whatever escaped the agent run: it can come from a provider, a tool or a template and carry their
            // content. Status and class above DEBUG; the status of the case (ERROR) is what the user sees.
            logger.errorSafe(e) { "[CaseRuntime ${eventLog.id}] Unexpected error during execution" }
            commandQueue.clear()
            updateStatus(CaseStatus.ERROR)
            onTurnEnded(CaseStatus.ERROR)
        }
    }

    /** Whether an answered question still waits for its resumption in the current conversation. */
    fun hasQuestionToResume(): Boolean = findQuestionsToResume(conversation()).isNotEmpty()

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
        when (val lastOrchestration = latestOrchestrationEvent(events, lastUserMessageIndex(events))) {
            is AgentRunningEvent -> closeAgent(lastOrchestration.agentId, lastOrchestration.agentName)
            is AgentSelectedEvent -> closeAgent(lastOrchestration.agentId, lastOrchestration.agentName)
            else -> Unit // no agent in this turn, or already closed by an AgentFinishedEvent
        }
    }

    private fun closeAgent(
        agentId: UUID,
        agentName: String,
    ) {
        eventLog.storeAndEmit(
            AgentFinishedEvent(namespaceId = eventLog.namespaceId, caseId = eventLog.id, agentId = agentId, agentName = agentName),
        )
    }

    /** Index of the latest user message that starts an agent turn, -1 when there is none. */
    private fun lastUserMessageIndex(events: List<CaseEvent>): Int =
        events.indexOfLast { it is MessageEvent && it.actor.role == ActorRole.USER && it.startsAgentTurn }

    /**
     * The latest orchestration event ([AgentFinishedEvent], [AgentRunningEvent] or [AgentSelectedEvent]) recorded
     * after [lastUserMessageIndex], or null when the current turn has none. The ones before it belong to previous
     * turns and must not re-trigger execution.
     */
    private fun latestOrchestrationEvent(
        events: List<CaseEvent>,
        lastUserMessageIndex: Int,
    ): CaseEvent? =
        events
            .drop(lastUserMessageIndex + 1)
            .lastOrNull { it is AgentFinishedEvent || it is AgentRunningEvent || it is AgentSelectedEvent }

    /**
     * Runs agent turns until a terminal condition is reached.
     *
     * Each call to [processNextStep] returns a [StepResult]:
     * - [StepResult.CONTINUE]: agent is mid-turn, keep stepping.
     * - [StepResult.AGENT_FINISHED]: agent completed its turn; resume the next answered question or drain the command queue.
     * - [StepResult.STOP]: kill or unrecoverable error; exit immediately.
     *
     * @return the target [CaseStatus] to transition to.
     */
    private suspend fun runTurns(
        shouldContinue: () -> Boolean,
        cancelledStatus: () -> CaseStatus,
    ): CaseStatus {
        var outcome: CaseStatus? = null
        while (outcome == null && iterationCount < maxIterations) {
            outcome =
                when {
                    !shouldContinue() -> {
                        cancelledStatus()
                    }

                    else -> {
                        logger.debug { "[CaseRuntime ${eventLog.id}] Processing iteration $iterationCount" }
                        when (processNextStep(shouldContinue, cancelledStatus)) {
                            StepResult.CONTINUE -> {
                                iterationCount++
                                null
                            }

                            StepResult.STOP -> {
                                CaseStatus.KILLED
                            }

                            StepResult.AGENT_FINISHED -> {
                                afterAgentFinished(shouldContinue, cancelledStatus)
                            }
                        }
                    }
                }
        }
        return outcome ?: CaseStatus.ERROR.also {
            logger.error { "[CaseRuntime ${eventLog.id}] Maximum iterations ($maxIterations) reached" }
        }
    }

    /**
     * What follows an agent that finished its turn: the turn ends when a stop was requested meanwhile, otherwise the
     * next answered question is resumed, otherwise the next queued command is drained.
     *
     * @return the final [CaseStatus] when the turn is over, null to keep looping.
     */
    private fun afterAgentFinished(
        shouldContinue: () -> Boolean,
        cancelledStatus: () -> CaseStatus,
    ): CaseStatus? =
        when {
            !shouldContinue() -> {
                cancelledStatus()
            }

            else -> {
                // A pre-flight may have found several independently answered
                // questions. Resume them in QuestionEvent history order, strictly
                // one agent turn at a time; the caller's in-flight guard remains held throughout.
                when (val nextQuestion = pendingQuestionResumptions.removeFirstOrNull()) {
                    null -> {
                        drainNextCommand()
                    }

                    else -> {
                        resumeQuestion(nextQuestion)
                        iterationCount = 0
                        null
                    }
                }
            }
        }

    /**
     * Submits the next queued command as a new user message of the last user.
     *
     * @return [CaseStatus.IDLE] when the queue is empty, [CaseStatus.ERROR] when there is no user to submit it as,
     *   null once the command is submitted (the loop goes on with its agent selection).
     */
    private fun drainNextCommand(): CaseStatus? =
        when (val nextCommand = commandQueue.poll()) {
            null -> {
                CaseStatus.IDLE
            }

            else -> {
                logger.info {
                    "[CaseRuntime ${eventLog.id}] Draining command queue, ${commandQueue.size} command(s) remaining"
                }
                when (val actor = resolveLastUserActor(conversation())) {
                    null -> {
                        CaseStatus.ERROR
                    }

                    else -> {
                        submitQueuedCommand(actor, nextCommand.content)
                        iterationCount = 0
                        null
                    }
                }
            }
        }

    /**
     * Run [agentName] on the current conversation. Its flow has completed when this returns, so a tool call it left
     * unanswered (a tool whose cancellation escaped the agent) never will be: it no longer counts as running.
     *
     * [shouldContinue] is passed through as is, never wrapped in anything that reads the coroutine context: the agents
     * call it from Spring AI tool callbacks running in `runBlocking` on other threads.
     */
    private suspend fun runAgentOnConversation(
        agentName: String,
        userId: UUID?,
        shouldContinue: () -> Boolean,
    ) {
        try {
            runAgent(agentName, conversation(), { conversation() }, userId, shouldContinue)
        } finally {
            eventLog.clearToolsInFlight()
        }
    }

    /**
     * Inspects the event history and executes the next logical step.
     *
     * Looks at the latest orchestration event of the current turn (after the last user message), the ones of
     * previous turns being ignored. Returns:
     * - [StepResult.CONTINUE] after running the agent (more steps may follow in this turn).
     * - [StepResult.AGENT_FINISHED] when [AgentFinishedEvent] is found (turn is complete).
     * - [StepResult.STOP] when a kill is requested or the agent is not accessible.
     */
    private suspend fun processNextStep(
        shouldContinue: () -> Boolean,
        cancelledStatus: () -> CaseStatus,
    ): StepResult {
        val events = conversation()
        logger.debug { "[CaseRuntime ${eventLog.id}] processNextStep - total events: ${events.size}" }

        val lastUserMessageIndex = lastUserMessageIndex(events)
        return when (val current = latestOrchestrationEvent(events, lastUserMessageIndex)) {
            is AgentFinishedEvent -> {
                logger.debug { "[CaseRuntime ${eventLog.id}] Agent finished turn, yielding until next user message" }
                StepResult.AGENT_FINISHED
            }

            is AgentRunningEvent -> {
                // Rehydration: agent was running when the case crashed.
                logger.info { "[CaseRuntime ${eventLog.id}] Rehydrating from AgentRunningEvent for agent: ${current.agentName}" }
                runAgentOnConversation(current.agentName, resolveUserId(events), shouldContinue)
                StepResult.CONTINUE
            }

            is AgentSelectedEvent -> {
                onAgentSelected(current, events, lastUserMessageIndex, shouldContinue, cancelledStatus)
            }

            else -> {
                // No AgentSelectedEvent found after the last user message.
                // selectAgent stored only a WarnEvent — stop cleanly, return to IDLE.
                logger.warn { "[CaseRuntime ${eventLog.id}] No agent selection found in history, stopping" }
                StepResult.AGENT_FINISHED
            }
        }
    }

    /**
     * Handles the [AgentSelectedEvent] [selection] that ends the history of the current turn: the anti-redirect-loop
     * guard first, then the authorization of the agent, then the run of the agent.
     */
    private suspend fun onAgentSelected(
        selection: AgentSelectedEvent,
        events: List<CaseEvent>,
        lastUserMessageIndex: Int,
        shouldContinue: () -> Boolean,
        cancelledStatus: () -> CaseStatus,
    ): StepResult {
        logger.debug { "[CaseRuntime ${eventLog.id}] Found AgentSelectedEvent for agent: ${selection.agentName}" }

        // ── Anti-redirect-loop guard ─────────────────────────────────────────────
        // Count how many AgentSelectedEvents for this agent name exist in the
        // current turn (strictly after the last user MessageEvent). The current
        // event is included in the slice — intentional, see spec.
        val sliceStart = (lastUserMessageIndex + 1).coerceAtLeast(0)
        val sameAgentSelectionCount =
            events
                .subList(sliceStart, events.size)
                .count { it is AgentSelectedEvent && it.agentName == selection.agentName }
        val userId = resolveUserId(events)

        return when {
            sameAgentSelectionCount >= MAX_SAME_AGENT_SELECTIONS_PER_TURN -> {
                logger.warn {
                    "[CaseRuntime ${eventLog.id}] Redirect loop detected for agent '${selection.agentName}': " +
                        "$sameAgentSelectionCount selection(s) this turn (threshold=$MAX_SAME_AGENT_SELECTIONS_PER_TURN)"
                }
                eventLog.storeAndEmit(
                    WarnEvent(
                        namespaceId = eventLog.namespaceId,
                        caseId = eventLog.id,
                        message =
                            "Agent ${selection.agentName} could not complete the task, " +
                                "try rephrasing, precising or addressing another agent.",
                    ),
                )
                eventLog.storeAndEmit(
                    AgentFinishedEvent(
                        namespaceId = eventLog.namespaceId,
                        caseId = eventLog.id,
                        agentId = selection.agentId,
                        agentName = selection.agentName,
                    ),
                )
                StepResult.AGENT_FINISHED
            }

            !isAgentAuthorized(selection.agentName, userId) -> {
                logger.warn {
                    "[CaseRuntime ${eventLog.id}] Agent '${selection.agentName}' is not accessible " +
                        "to user $userId — redirect blocked"
                }
                eventLog.storeAndEmit(
                    WarnEvent(
                        namespaceId = eventLog.namespaceId,
                        caseId = eventLog.id,
                        message = "Agent '${selection.agentName}' is not accessible to the current user",
                    ),
                )
                StepResult.STOP
            }

            else -> {
                runAgentOnConversation(selection.agentName, userId, shouldContinue)
                when (cancelledStatus()) {
                    CaseStatus.KILLED -> StepResult.STOP
                    else -> StepResult.CONTINUE
                }
            }
        }
    }

    private fun resumeQuestion(question: QuestionEvent) {
        logger.info { "[CaseRuntime ${eventLog.id}] Resuming agent '${question.agentName}' after user answer" }
        // Persist the per-question correlation with the selection itself. On replay,
        // this prevents exactly this question (not merely this agent) from re-running.
        eventLog.storeAndEmit(
            AgentSelectedEvent(
                namespaceId = eventLog.namespaceId,
                caseId = eventLog.id,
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
     *
     * A wake-up is warranted for a question when ALL of the following hold:
     * 1. A **legitimate** [AnswerEvent] exists for it (see below).
     * 2. It was not already scheduled: no [AgentSelectedEvent] carries its id as [AgentSelectedEvent.questionId].
     * 3. It is not an OAuth authorization question. OAuth waits inside its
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
     *   3. The recipient check fails → the question is not resumed.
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
    private fun findQuestionsToResume(events: List<CaseEvent>): List<QuestionEvent> =
        events.filterIsInstance<QuestionEvent>().filter { question ->
            findLegitimateAnswerIndex(question, events) >= 0
        }

    /**
     * Returns the index of the legitimate answer for [question], or -1 when that
     * question must remain pending (or was already handled).
     */
    private fun findLegitimateAnswerIndex(
        question: QuestionEvent,
        events: List<CaseEvent>,
    ): Int {
        // Find the first LEGITIMATE answer: paired by questionId AND from the right recipient.
        // The recipient check is intentionally inside this predicate — see the KDoc of
        // findQuestionsToResume for why moving it outside causes a permanent-deadlock bug on shared cases.
        val legitimateAnswerIndex =
            events.indexOfFirst { event ->
                event is AnswerEvent && event.questionId == question.id && isFromRecipient(event, question)
            }

        return when {
            legitimateAnswerIndex < 0 -> {
                -1
            }

            // A durable per-question claim means this exact question was already
            // scheduled. Unlike AgentSelectedEvent, it remains unambiguous when one agent
            // has several outstanding questions.
            events.any { it is AgentSelectedEvent && it.questionId == question.id } -> {
                -1
            }

            // OAuth questions are answered inside the still-running OAuth flow; they must
            // never schedule an AwaitAnswer resumption. QuestionType is a durable, explicit
            // delivery-mode signal, unlike an AgentFinishedEvent whose ownership cannot be
            // inferred reliably when several questions are interleaved.
            question.questionType == QuestionType.OAUTH_AUTHORIZE -> {
                -1
            }

            else -> {
                legitimateAnswerIndex
            }
        }
    }

    /**
     * Whether [answer] comes from the recipient of [question]: always for an unaddressed question (any respondent
     * qualifies), otherwise only when the actor id is the UUID of the addressed user.
     */
    private fun isFromRecipient(
        answer: AnswerEvent,
        question: QuestionEvent,
    ): Boolean =
        when (val recipientId = question.userId) {
            null -> {
                true
            }

            else -> {
                coRunCatching { UUID.fromString(answer.actor.id) }
                    .onFailure {
                        logger.debug {
                            "[CaseRuntime ${eventLog.id}] AnswerEvent actor id '${answer.actor.id}' is not a UUID — " +
                                "does not qualify as a legitimate answer for question ${question.id}"
                        }
                    }.getOrNull() == recipientId
            }
        }

    /**
     * Scans the event history backward and returns the UUID of the last user actor,
     * or null if no user message is found or the actor id is not a valid UUID.
     */
    private fun resolveUserId(events: List<CaseEvent>): UUID? =
        resolveLastUserActor(events)
            ?.id
            ?.let { coRunCatching { UUID.fromString(it) }.getOrNull() }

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
