package io.whozoss.factory.adapter.agentos

/**
 * The strict verdict rules of the AgentOS execution adapter — a pure function
 * over the durable, ordered events of a case.
 *
 * Rules (enforced in this order):
 * - No quiescent/terminal `CaseStatusEvent` seen → returns **null** ("not yet"):
 *   `RUNNING` proves only that the execution started, never a success, and the
 *   caller keeps observing.
 * - `IDLE`:
 *   - a stale `IDLE` of a resumed pause (the pause was resumed after that `IDLE`, see [pausedThenResumed]) →
 *     **null**: the case runs again and the caller keeps observing;
 *   - else a coded provider error in the current turn → [AgentOsExecutionVerdict.Failed];
 *   - else an unanswered `QuestionEvent` (no matching `AnswerEvent.questionId`) →
 *     [AgentOsExecutionVerdict.WaitingHuman] with `questionRef = questionId` and `waitKind = QUESTION`;
 *   - else an unresolved `PendingConfirmationEvent` of the still active agent →
 *     [AgentOsExecutionVerdict.WaitingHuman] with `waitKind = TOOL_CONFIRMATION_PENDING`;
 *   - else an unhandled iteration limit (an `AgentFinishedEvent` with `maxIterationsReached`, no turn-starting user
 *     message after it) → [AgentOsExecutionVerdict.WaitingHuman] with `waitKind = MAX_ITERATIONS_REACHED`;
 *   - else → [AgentOsExecutionVerdict.Indeterminate] with reason
 *     [AGENT_NO_STRUCTURED_RESULT] — **never** [AgentOsExecutionVerdict.Succeeded].
 *     A raw agent `MessageEvent` (free text) is NOT an authoritative result:
 *     the only authoritative success of an agent step is a structured result
 *     submitted through the single-use capability channel
 *     (`POST /api/factory/agent-step-results`). The SSE verdict observes the
 *     lifecycle and explicit failures; it must never promote silence or prose
 *     into a success — no success by silence, no result from free text.
 * - `ERROR` → [AgentOsExecutionVerdict.Failed] (`AGENT_CASE_ERROR`).
 * - `KILLED` → [AgentOsExecutionVerdict.Failed] (`AGENT_CASE_KILLED`), or
 *   [AgentOsExecutionVerdict.Interrupted] when the kill was caller-initiated
 *   (signalled through [DerivationContext.interruptRequested]). Never `Succeeded`.
 * - Transient events never participate (filtered defensively at the top).
 *
 * The pause rules only make sense over the events of the current attempt's turn: callers pass the events after the
 * per-attempt baseline (see [deriveWithProof]); this object never scopes by timestamp.
 *
 * The timeout / reconnection-budget [AgentOsExecutionVerdict.Indeterminate]
 * variants are produced by the observing client, not here — see
 * [OBSERVATION_TIMEOUT] / [RECONNECT_BUDGET_EXHAUSTED].
 */
object VerdictDeriver {

    /** Wait kind of a `queryUser` question. */
    const val WAIT_KIND_QUESTION = "QUESTION"

    /** Wait kind of an agent that stopped at its iteration / tool-round limit (a pause). */
    const val WAIT_KIND_MAX_ITERATIONS = "MAX_ITERATIONS_REACHED"

    /** Wait kind of an agent waiting on a tool confirmation (a pause). */
    const val WAIT_KIND_TOOL_CONFIRMATION = "TOOL_CONFIRMATION_PENDING"

    /** The wait kinds that are pauses (everything but a question). */
    val PAUSE_WAIT_KINDS: Set<String> = setOf(WAIT_KIND_MAX_ITERATIONS, WAIT_KIND_TOOL_CONFIRMATION)

    const val IDLE_WITHOUT_OUTPUT = "Turn reached IDLE without structured output"

    /**
     * Verdict reason of an `IDLE` turn with no pending question and no
     * structured capability-backed result: a raw agent message is never an
     * authoritative success. Kept stable — observability tooling matches on it.
     */
    const val AGENT_NO_STRUCTURED_RESULT = "AGENT_NO_STRUCTURED_RESULT"
    const val OBSERVATION_TIMEOUT = "SSE observation timeout"
    const val HUMAN_WAIT_TIMEOUT = "HUMAN_WAIT_TIMEOUT"
    const val RECONNECT_BUDGET_EXHAUSTED = "SSE reconnection budget exhausted"
    const val NOT_QUIESCENT = "Case has not reached a terminal or quiescent status"

    /**
     * Verdict reason of an observation/reconciliation that could not reach
     * the AgentOS runtime at all (connection refused, DNS failure, reset…):
     * the case state is unknowable, so the verdict stays honestly
     * indeterminate — never `Succeeded`, never a failure proof.
     */
    const val RUNTIME_UNREACHABLE = "RUNTIME_UNREACHABLE"

    const val CONTEXT_TOO_LARGE = "CONTEXT_TOO_LARGE"
    const val AGENT_PROVIDER_ERROR = "AGENT_PROVIDER_ERROR"
    const val MAX_PROVIDER_MESSAGE_CHARS = 500
    val PROVIDER_FAILURE_CODES = setOf(CONTEXT_TOO_LARGE, AGENT_PROVIDER_ERROR)
    private val AGENTOS_PROVIDER_CODES = setOf(CaseEventView.PROVIDER_CONTEXT_TOO_LARGE, CaseEventView.PROVIDER_CLIENT_ERROR, CaseEventView.PROVIDER_SERVER_ERROR)

    const val AGENT_CASE_ERROR = "AGENT_CASE_ERROR"
    const val AGENT_CASE_KILLED = "AGENT_CASE_KILLED"

    /**
     * Prefix of an interruption reason that records a user Stop. An [AgentOsExecutionVerdict.Interrupted] whose
     * reason starts with it is the user's cancellation, not an ordinary interruption failure.
     */
    const val USER_CANCELLED_PREFIX = "USER_CANCELLED"

    data class DerivationContext(
        val caseId: String,
        val interruptRequested: Boolean = false,
        val interruptReason: String? = null,
    )

    data class RuntimeCaseTerminationProof(
        val caseId: String,
        val attemptId: String,
        val eventId: String,
        val status: String,
    )

    data class DerivedVerdict(
        val verdict: AgentOsExecutionVerdict?,
        val runtimeProof: RuntimeCaseTerminationProof?,
    )

    /** A `QuestionEvent` still waiting for its `AnswerEvent`. */
    data class PendingQuestion(
        val questionRef: String,
        val questionText: String?,
        val questionType: String?,
        val options: List<String>,
    )

    /**
     * What the case waits for while it is `IDLE`, in the AC8 order (see [pendingHumanWait]).
     *
     * @property ref id of the event that opened the wait: the `QuestionEvent`, the `PendingConfirmationEvent` or the
     *   `AgentFinishedEvent` that hit the limit.
     * @property waitKind one of [WAIT_KIND_QUESTION], [WAIT_KIND_MAX_ITERATIONS], [WAIT_KIND_TOOL_CONFIRMATION].
     * @property text the question, or the last agent message for a pause.
     * @property agentName the agent that paused; null for a question.
     * @property maxIterationsReached the iteration limit, for [WAIT_KIND_MAX_ITERATIONS] only.
     * @property toolName the tool awaiting confirmation, for [WAIT_KIND_TOOL_CONFIRMATION] only.
     */
    data class PendingHumanWait(
        val ref: String,
        val waitKind: String,
        val text: String?,
        val agentName: String?,
        val maxIterationsReached: Int?,
        val toolName: String?,
    )

    /**
     * A pause that was resumed: the pause [ref] of kind [waitKind], and the [resumeEvent] that resumed it
     * (see [resumeOf]).
     */
    data class ResumedPause(val ref: String, val waitKind: String, val resumeEvent: CaseEventView)

    /**
     * Derive a verdict from the durable events of a case, or return null when
     * the case is not yet in a quiescent/terminal status (caller keeps
     * observing).
     */
    fun derive(events: List<CaseEventView>, context: DerivationContext): AgentOsExecutionVerdict? =
        deriveVerdict(events.filter { !it.isTransient() && (it.caseId == null || it.caseId == context.caseId) }, context)

    /**
     * Derive the verdict of the current attempt's turn together with the runtime termination proof of its latest
     * quiescent status.
     *
     * Only the events after the per-attempt [baseline] are considered (a `null` baseline means no scope, so
     * nothing is derived). The proof of a stale `IDLE` (a pause resumed after it, see [pausedThenResumed]) is
     * dropped; a newer `KILLED` / `ERROR` keeps its proof.
     */
    fun deriveWithProof(
        events: List<CaseEventView>,
        context: DerivationContext,
        attemptId: String,
        baseline: HighWaterMark?,
    ): DerivedVerdict {
        val sameCase = events.filter { !it.isTransient() && it.caseId == context.caseId }
        val postBaseline = if (baseline != null && baseline.isPositioned()) {
            sameCase.filterNot { EventCheckpoint.covers(baseline, it) }
        } else if (baseline != null) {
            // Explicitly captured empty history: every subsequent durable event is fresh.
            sameCase
        } else {
            emptyList()
        }
        val lastStatus = lastStatusIndex(postBaseline, postBaseline.size).let { index ->
            if (index >= 0) postBaseline[index] else null
        }
        val staleIdle = lastStatus?.status == "IDLE" && pausedThenResumed(postBaseline)
        val proof = lastStatus?.takeIf { it.status in CaseEventView.QUIESCENT_STATUSES && !staleIdle }?.let {
            RuntimeCaseTerminationProof(context.caseId, attemptId, it.eventId, it.status!!)
        }
        return DerivedVerdict(deriveVerdict(postBaseline, context), proof)
    }

    private fun deriveVerdict(durable: List<CaseEventView>, context: DerivationContext): AgentOsExecutionVerdict? {
        val statusIndex = lastStatusIndex(durable, durable.size)
        val status = if (statusIndex >= 0) durable[statusIndex].status else null
        if (status !in CaseEventView.QUIESCENT_STATUSES) return null
        val facts = turnFacts(context.caseId, durable, status!!)
        return when (status) {
            "KILLED" -> if (context.interruptRequested) {
                AgentOsExecutionVerdict.Interrupted(
                    context.interruptReason ?: "Interrupted by the Factory.",
                    facts,
                )
            } else {
                AgentOsExecutionVerdict.Failed(
                    AGENT_CASE_KILLED,
                    "Case ${context.caseId} was killed.",
                    facts,
                )
            }
            "ERROR" -> AgentOsExecutionVerdict.Failed(
                AGENT_CASE_ERROR,
                "Case ${context.caseId} ended in ERROR.",
                facts,
            )
            "IDLE" -> {
                if (pausedThenResumed(durable)) return null
                currentTurnProviderError(durable, statusIndex)?.let { return providerFailed(it, facts) }
                val pending = pendingHumanWait(durable)
                if (pending != null) {
                    waitingHuman(pending, durable, facts)
                } else {
                    // No pending wait: the turn is over, but a raw agent message is NOT an authoritative result.
                    // Only a structured submission through the capability channel can make an agent step succeed —
                    // this verdict stays non-authoritative (Indeterminate), carrying the free text as observation
                    // evidence only.
                    val summary = lastAgentMessage(durable)
                    AgentOsExecutionVerdict.Indeterminate(
                        AGENT_NO_STRUCTURED_RESULT,
                        if (summary.isNullOrBlank()) facts else facts + ("summary" to summary),
                    )
                }
            }
            // Any other status (RUNNING, PENDING, unexpected values) is not a verdict.
            else -> null
        }
    }

    private fun currentTurnProviderError(events: List<CaseEventView>, statusIndex: Int): CaseEventView? {
        for (index in statusIndex - 1 downTo 0) {
            val event = events[index]
            if (event.type == CaseEventView.CASE_STATUS_EVENT && event.status == "RUNNING") break
            if (event.errorCode != null && event.errorCode in AGENTOS_PROVIDER_CODES) return event
        }
        return null
    }

    private fun providerFailed(event: CaseEventView, facts: Map<String, Any?>): AgentOsExecutionVerdict.Failed {
        val message = (event.errorMessage ?: "The AI provider rejected the request.").trim()
        val bounded = if (message.length > MAX_PROVIDER_MESSAGE_CHARS) message.take(MAX_PROVIDER_MESSAGE_CHARS) + "…" else message
        return AgentOsExecutionVerdict.Failed(
            if (event.errorCode == CaseEventView.PROVIDER_CONTEXT_TOO_LARGE) CONTEXT_TOO_LARGE else AGENT_PROVIDER_ERROR,
            bounded,
            facts + mapOf("providerErrorCode" to event.errorCode, "httpStatus" to event.errorHttpStatus, "errorEventId" to event.eventId),
        )
    }

    /**
     * The [AgentOsExecutionVerdict.WaitingHuman] of a [pending] wait.
     *
     * A question keeps its historical evidence (plus `waitKind`); a pause carries the facts, the pause identity
     * (`questionRef`, `waitKind`, `agentName`, `maxIterationsReached`, `toolName`) and a `summary`.
     */
    private fun waitingHuman(
        pending: PendingHumanWait,
        durable: List<CaseEventView>,
        facts: Map<String, Any?>,
    ): AgentOsExecutionVerdict.WaitingHuman {
        val evidence = if (pending.waitKind == WAIT_KIND_QUESTION) {
            val question = lastUnansweredQuestion(durable)
            facts + mapOf(
                "questionRef" to pending.ref,
                "question" to pending.text,
                "questionType" to question?.questionType,
                "options" to (question?.options ?: emptyList<String>()),
                "waitKind" to pending.waitKind,
            )
        } else {
            facts + mapOf(
                "questionRef" to pending.ref,
                "waitKind" to pending.waitKind,
                "agentName" to pending.agentName,
                "maxIterationsReached" to pending.maxIterationsReached,
                "toolName" to pending.toolName,
                "summary" to pending.text,
            )
        }
        return AgentOsExecutionVerdict.WaitingHuman(
            questionRef = pending.ref,
            questionText = pending.text,
            evidence = evidence,
            waitKind = pending.waitKind,
        )
    }

    /**
     * The last `PendingConfirmationEvent` that is still open, or null.
     *
     * Open means two things. It has no matching `ConfirmationResolvedEvent`. And its owner agent is still the
     * active agent: the owner is the `agentName` of the last `AgentRunningEvent` / `AgentSelectedEvent` before the
     * pending event. When an `AgentSelectedEvent` / `AgentRunningEvent` of another agent comes after the pending
     * event, the pending event is abandoned (only the same agent resolves it) and is ignored. Together with the
     * turn scope this keeps an older turn, an older attempt or another agent from turning a plain `IDLE` into a
     * wait.
     */
    fun lastUnresolvedConfirmation(events: List<CaseEventView>): CaseEventView? =
        lastUnresolvedConfirmationIndex(events, events.size).let { index -> if (index >= 0) events[index] else null }

    /**
     * Index in `[0, end)` of the last open `PendingConfirmationEvent` (see [lastUnresolvedConfirmation]), or -1.
     */
    private fun lastUnresolvedConfirmationIndex(events: List<CaseEventView>, end: Int): Int {
        var index = end - 1
        while (index >= 0) {
            val event = events[index]
            if (event.type == CaseEventView.PENDING_CONFIRMATION_EVENT && isOpenConfirmation(events, index, end)) {
                return index
            }
            index--
        }
        return -1
    }

    /**
     * True when the pending confirmation at [pendingIndex] is neither resolved nor abandoned within `[0, end)`.
     */
    private fun isOpenConfirmation(events: List<CaseEventView>, pendingIndex: Int, end: Int): Boolean {
        val pendingId = events[pendingIndex].eventId
        val owner = ownerAgentBefore(events, pendingIndex)
        var index = pendingIndex + 1
        while (index < end) {
            val event = events[index]
            if (event.resolvedPendingEventId == pendingId) return false
            if (isAgentActivation(event)) {
                val name = event.agentName
                if (name != null && name != owner) return false
            }
            index++
        }
        return true
    }

    /**
     * The `agentName` of the last `AgentRunningEvent` / `AgentSelectedEvent` strictly before [index], or null.
     */
    private fun ownerAgentBefore(events: List<CaseEventView>, index: Int): String? {
        var cursor = index - 1
        while (cursor >= 0) {
            val event = events[cursor]
            if (isAgentActivation(event)) return event.agentName
            cursor--
        }
        return null
    }

    private fun isAgentActivation(event: CaseEventView): Boolean =
        event.type == CaseEventView.AGENT_RUNNING_EVENT || event.type == CaseEventView.AGENT_SELECTED_EVENT

    /**
     * The last `AgentFinishedEvent` that carries `maxIterationsReached` and has no turn-starting user message after
     * it (nobody continued the agent), or null.
     */
    fun lastUnhandledMaxIterations(events: List<CaseEventView>): CaseEventView? =
        lastUnhandledMaxIterationsIndex(events, events.size).let { index -> if (index >= 0) events[index] else null }

    /**
     * Index in `[0, end)` of the unhandled iteration limit (see [lastUnhandledMaxIterations]), or -1.
     */
    private fun lastUnhandledMaxIterationsIndex(events: List<CaseEventView>, end: Int): Int {
        var limitIndex = end - 1
        while (limitIndex >= 0) {
            val event = events[limitIndex]
            if (event.type == CaseEventView.AGENT_FINISHED_EVENT && event.maxIterationsReached != null) break
            limitIndex--
        }
        if (limitIndex < 0) return -1
        var index = limitIndex + 1
        while (index < end) {
            if (events[index].isTurnStartingUserMessage()) return -1
            index++
        }
        return limitIndex
    }

    /**
     * What the case waits for, in the AC8 order: an unanswered question, then an unresolved confirmation (of the
     * still active agent), then an unhandled iteration limit; null when it waits for nothing.
     */
    fun pendingHumanWait(events: List<CaseEventView>): PendingHumanWait? = pendingHumanWait(events, events.size)

    /**
     * [pendingHumanWait] over the events `[0, end)` only, without copying them.
     */
    private fun pendingHumanWait(events: List<CaseEventView>, end: Int): PendingHumanWait? {
        lastUnansweredQuestion(events, end)?.let {
            return PendingHumanWait(it.questionRef, WAIT_KIND_QUESTION, it.questionText, null, null, null)
        }
        val confirmationIndex = lastUnresolvedConfirmationIndex(events, end)
        if (confirmationIndex >= 0) {
            val confirmation = events[confirmationIndex]
            return PendingHumanWait(
                ref = confirmation.eventId,
                waitKind = WAIT_KIND_TOOL_CONFIRMATION,
                text = lastAgentMessage(events, end),
                agentName = ownerAgentBefore(events, confirmationIndex),
                maxIterationsReached = null,
                toolName = confirmation.pendingToolName,
            )
        }
        val limitIndex = lastUnhandledMaxIterationsIndex(events, end)
        if (limitIndex >= 0) {
            val limit = events[limitIndex]
            return PendingHumanWait(
                ref = limit.eventId,
                waitKind = WAIT_KIND_MAX_ITERATIONS,
                text = lastAgentMessage(events, end),
                agentName = limit.agentName,
                maxIterationsReached = limit.maxIterationsReached,
                toolName = null,
            )
        }
        return null
    }

    /**
     * Resume guard (stale `IDLE`): true when the latest status is `IDLE`, the wait before that `IDLE` is a **pause**
     * (not a question), and a resume event of that pause comes after the `IDLE`.
     *
     * Such an `IDLE` is history: the case runs again. It derives no verdict and carries no termination proof. A
     * question wait is never matched, so a question followed by a user message derives exactly what it always did.
     */
    fun pausedThenResumed(events: List<CaseEventView>): Boolean {
        val idleIndex = lastStatusIndex(events, events.size)
        if (idleIndex < 0 || events[idleIndex].status != "IDLE") return false
        val wait = pendingHumanWait(events, idleIndex + 1)
        if (wait == null || wait.waitKind !in PAUSE_WAIT_KINDS) return false
        var index = idleIndex + 1
        while (index < events.size) {
            if (isResumeEvent(events[index], wait.ref, wait.waitKind)) return true
            index++
        }
        return false
    }

    /**
     * True when [event] resumes the pause [ref] of kind [waitKind]: a turn-starting user message, a `RUNNING`
     * status, or (confirmation only) the `ConfirmationResolvedEvent` of [ref]. Always false for a question, whose
     * resumption is the `AnswerEvent` handled by the answer path.
     */
    fun isResumeEvent(event: CaseEventView, ref: String, waitKind: String): Boolean {
        if (waitKind == WAIT_KIND_QUESTION) return false
        return event.isTurnStartingUserMessage() ||
            (event.type == CaseEventView.CASE_STATUS_EVENT && event.status == "RUNNING") ||
            (waitKind == WAIT_KIND_TOOL_CONFIRMATION && event.resolvedPendingEventId == ref)
    }

    /**
     * The last resume event of the pause [ref] of kind [waitKind], or null when it was never resumed.
     *
     * A single forward scan from the event [ref]: an `IDLE` arms the scan, the first resume event seen while armed
     * becomes the candidate and disarms it. An AMBIGUOUS confirmation (same ref, paused again) therefore yields one
     * candidate per round, and the last one is returned.
     */
    fun resumeOf(events: List<CaseEventView>, ref: String, waitKind: String): CaseEventView? {
        var refIndex = 0
        while (refIndex < events.size && events[refIndex].eventId != ref) refIndex++
        return if (refIndex < events.size) resumeOfFrom(events, refIndex, ref, waitKind) else null
    }

    private fun resumeOfFrom(events: List<CaseEventView>, refIndex: Int, ref: String, waitKind: String): CaseEventView? {
        var armed = false
        var candidate: CaseEventView? = null
        var index = refIndex + 1
        while (index < events.size) {
            val event = events[index]
            if (event.type == CaseEventView.CASE_STATUS_EVENT && event.status == "IDLE") {
                armed = true
            } else if (armed && isResumeEvent(event, ref, waitKind)) {
                candidate = event
                armed = false
            }
            index++
        }
        return candidate
    }

    /**
     * The latest pause that was resumed, or null.
     *
     * A single backward scan over the pause events (limits and confirmations): [resumeOfFrom] is called lazily and
     * the scan stops at the first hit. It reads the whole history, so it is only used outside the per-frame path
     * (recovery, submission).
     */
    fun lastResumedPause(events: List<CaseEventView>): ResumedPause? {
        var index = events.size - 1
        while (index >= 0) {
            val event = events[index]
            val kind = when {
                event.type == CaseEventView.PENDING_CONFIRMATION_EVENT -> WAIT_KIND_TOOL_CONFIRMATION
                event.maxIterationsReached != null -> WAIT_KIND_MAX_ITERATIONS
                else -> null
            }
            if (kind != null) {
                val resume = resumeOfFrom(events, index, event.eventId, kind)
                if (resume != null) return ResumedPause(event.eventId, kind, resume)
            }
            index--
        }
        return null
    }

    /**
     * The refresh generation of a resume: the pause [ref] for an iteration limit (resumed at most once), the
     * [resumeEvent] id for a confirmation (one per AMBIGUOUS round).
     */
    fun pauseGeneration(ref: String, waitKind: String, resumeEvent: CaseEventView): String =
        if (waitKind == WAIT_KIND_TOOL_CONFIRMATION) resumeEvent.eventId else ref

    /**
     * The pause an observation timeout left behind: an [AgentOsExecutionVerdict.Indeterminate] with reason
     * [HUMAN_WAIT_TIMEOUT] whose evidence names a pause `waitKind` and a `questionRef` becomes a
     * [AgentOsExecutionVerdict.WaitingHuman] (evidence plus `humanWaitTimedOut = true`). Anything else gives null,
     * including the timeout of a question wait.
     */
    fun parkedPause(verdict: AgentOsExecutionVerdict): AgentOsExecutionVerdict.WaitingHuman? {
        if (verdict !is AgentOsExecutionVerdict.Indeterminate || verdict.reason != HUMAN_WAIT_TIMEOUT) return null
        val kind = verdict.evidence["waitKind"] as? String ?: return null
        if (kind !in PAUSE_WAIT_KINDS) return null
        val ref = verdict.evidence["questionRef"] as? String ?: return null
        return AgentOsExecutionVerdict.WaitingHuman(
            questionRef = ref,
            evidence = verdict.evidence + ("humanWaitTimedOut" to true),
            waitKind = kind,
        )
    }

    /** The last `QuestionEvent` with no matching `AnswerEvent`, if any. */
    fun lastUnansweredQuestion(events: List<CaseEventView>): PendingQuestion? = lastUnansweredQuestion(events, events.size)

    private fun lastUnansweredQuestion(events: List<CaseEventView>, end: Int): PendingQuestion? {
        val answered = HashSet<String>()
        for (index in 0 until end) events[index].answeredQuestionId?.let(answered::add)
        var index = end - 1
        while (index >= 0) {
            val event = events[index]
            if (event.type == CaseEventView.QUESTION_EVENT && event.eventId !in answered) {
                return PendingQuestion(
                    questionRef = event.eventId,
                    questionText = event.questionText,
                    questionType = event.questionType,
                    options = event.questionOptions,
                )
            }
            index--
        }
        return null
    }

    /** The flattened text of the last agent `MessageEvent`, null when absent/blank-less. */
    fun lastAgentMessage(events: List<CaseEventView>): String? = lastAgentMessage(events, events.size)

    private fun lastAgentMessage(events: List<CaseEventView>, end: Int): String? {
        var index = end - 1
        while (index >= 0) {
            if (events[index].isAgentMessage()) return events[index].messageText()
            index--
        }
        return null
    }

    /** Index in `[0, end)` of the last `CaseStatusEvent`, or -1. */
    private fun lastStatusIndex(events: List<CaseEventView>, end: Int): Int {
        var index = end - 1
        while (index >= 0) {
            if (events[index].type == CaseEventView.CASE_STATUS_EVENT) return index
            index--
        }
        return -1
    }

    /** Evidence facts — mirrors the `turnFacts` shape of `HttpAgentOsProxyClient`. */
    fun turnFacts(caseId: String, events: List<CaseEventView>, caseStatus: String): Map<String, Any?> = mapOf(
        "caseId" to caseId,
        "caseStatus" to caseStatus,
        "agentTurns" to events.count { it.type == CaseEventView.AGENT_FINISHED_EVENT },
        "toolCalls" to events.count { it.type == CaseEventView.TOOL_RESPONSE_EVENT },
        // AgentOS events do not carry a change list; durable modified-file
        // facts come from the worker's step-result binding.
        "modifiedFiles" to emptyList<String>(),
    )
}
