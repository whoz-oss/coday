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
 *   - an unanswered `QuestionEvent` (no matching `AnswerEvent.questionId`) →
 *     [AgentOsExecutionVerdict.WaitingHuman] with `questionRef = questionId`;
 *   - else an unresolved tool confirmation or unhandled iteration limit →
 *     [AgentOsExecutionVerdict.WaitingHuman] with the corresponding pause kind;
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
 * The timeout / reconnection-budget [AgentOsExecutionVerdict.Indeterminate]
 * variants are produced by the observing client, not here — see
 * [OBSERVATION_TIMEOUT] / [RECONNECT_BUDGET_EXHAUSTED].
 */
object VerdictDeriver {

    const val WAIT_KIND_QUESTION = "QUESTION"
    const val WAIT_KIND_MAX_ITERATIONS = "MAX_ITERATIONS_REACHED"
    const val WAIT_KIND_TOOL_CONFIRMATION = "TOOL_CONFIRMATION_PENDING"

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
     * Derive a verdict from the durable events of a case, or return null when
     * the case is not yet in a quiescent/terminal status (caller keeps
     * observing).
     */
    fun derive(events: List<CaseEventView>, context: DerivationContext): AgentOsExecutionVerdict? =
        deriveVerdict(events.filter { !it.isTransient() && (it.caseId == null || it.caseId == context.caseId) }, context)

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
        val lastStatus = postBaseline.lastOrNull { it.type == CaseEventView.CASE_STATUS_EVENT }
        val proof = lastStatus?.takeIf {
            it.status in CaseEventView.QUIESCENT_STATUSES && !(it.status == "IDLE" && resumedAfterLastIdle(postBaseline))
        }?.let {
            RuntimeCaseTerminationProof(context.caseId, attemptId, it.eventId, it.status!!)
        }
        return DerivedVerdict(deriveVerdict(postBaseline, context), proof)
    }

    private fun deriveVerdict(durable: List<CaseEventView>, context: DerivationContext): AgentOsExecutionVerdict? {
        val status = durable.lastOrNull { it.type == CaseEventView.CASE_STATUS_EVENT }?.status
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
                if (resumedAfterLastIdle(durable)) return null
                val pending = pendingHumanWait(durable)
                val question = if (pending?.waitKind == WAIT_KIND_QUESTION) lastUnansweredQuestion(durable) else null
                when {
                    pending != null -> AgentOsExecutionVerdict.WaitingHuman(
                        questionRef = pending.ref,
                        questionText = pending.text,
                        evidence = facts + mapOf(
                            "questionRef" to pending.ref,
                            "question" to pending.text,
                            "questionType" to question?.questionType,
                            "options" to (question?.options ?: emptyList<String>()),
                            "waitKind" to pending.waitKind,
                        ) + if (question == null) mapOf(
                            "agentName" to pending.agentName,
                            "maxIterationsReached" to pending.maxIterationsReached,
                            "toolName" to pending.toolName,
                            "summary" to pending.text,
                        ) else emptyMap(),
                        waitKind = pending.waitKind,
                    )
                    else -> {
                        // No pending question: the turn is over, but a raw
                        // agent message is NOT an authoritative result. Only a
                        // structured submission through the capability channel
                        // can make an agent step succeed — this verdict stays
                        // non-authoritative (Indeterminate), carrying the free
                        // text as observation evidence only.
                        val summary = lastAgentMessage(durable)
                        AgentOsExecutionVerdict.Indeterminate(
                            AGENT_NO_STRUCTURED_RESULT,
                            if (summary.isNullOrBlank()) facts else facts + ("summary" to summary),
                        )
                    }
                }
            }
            // Any other status (RUNNING, PENDING, unexpected values) is not a verdict.
            else -> null
        }
    }

    data class PendingHumanWait(
        val ref: String, val waitKind: String, val text: String?, val agentName: String?,
        val maxIterationsReached: Int?, val toolName: String?,
    )

    data class ResumedPause(val ref: String, val waitKind: String, val resumeEvent: CaseEventView)

    fun lastUnresolvedConfirmation(events: List<CaseEventView>): CaseEventView? {
        val resolved = events.mapNotNull { it.resolvedPendingEventId }.toSet()
        return events.lastOrNull { it.type == CaseEventView.PENDING_CONFIRMATION_EVENT && it.eventId !in resolved }
    }

    fun lastUnhandledMaxIterations(events: List<CaseEventView>): CaseEventView? {
        val index = events.indexOfLast { it.type == CaseEventView.AGENT_FINISHED_EVENT }
        if (index < 0) return null
        val event = events[index]
        return event.takeIf { it.maxIterationsReached != null && events.drop(index + 1).none { e -> e.isTurnStartingUserMessage() } }
    }

    fun pendingHumanWait(events: List<CaseEventView>): PendingHumanWait? {
        lastUnansweredQuestion(events)?.let { return PendingHumanWait(it.questionRef, WAIT_KIND_QUESTION, it.questionText, null, null, null) }
        lastUnresolvedConfirmation(events)?.let {
            return PendingHumanWait(it.eventId, WAIT_KIND_TOOL_CONFIRMATION, lastAgentMessage(events),
                events.lastOrNull { e -> e.type == CaseEventView.AGENT_FINISHED_EVENT }?.agentName, null, it.pendingToolName)
        }
        lastUnhandledMaxIterations(events)?.let {
            return PendingHumanWait(it.eventId, WAIT_KIND_MAX_ITERATIONS, lastAgentMessage(events), it.agentName, it.maxIterationsReached, null)
        }
        return null
    }

    fun resumedAfterLastIdle(events: List<CaseEventView>): Boolean {
        val index = events.indexOfLast { it.type == CaseEventView.CASE_STATUS_EVENT && it.status == "IDLE" }
        return index >= 0 && events.drop(index + 1).any {
            it.isTurnStartingUserMessage() || it.type == CaseEventView.CONFIRMATION_RESOLVED_EVENT
        }
    }

    fun isResumeEvent(event: CaseEventView, ref: String, waitKind: String): Boolean {
        if (waitKind == WAIT_KIND_QUESTION) return false
        return event.isTurnStartingUserMessage() ||
            (event.type == CaseEventView.CASE_STATUS_EVENT && event.status == "RUNNING") ||
            (waitKind == WAIT_KIND_TOOL_CONFIRMATION && event.resolvedPendingEventId == ref)
    }

    fun resumeOf(events: List<CaseEventView>, ref: String, waitKind: String): CaseEventView? {
        val index = events.indexOfFirst { it.eventId == ref }
        if (index < 0) return null
        var armed = false
        var candidate: CaseEventView? = null
        for (event in events.drop(index + 1)) {
            if (event.type == CaseEventView.CASE_STATUS_EVENT && event.status == "IDLE") armed = true
            else if (armed && isResumeEvent(event, ref, waitKind)) {
                candidate = event
                armed = false
            }
        }
        return candidate
    }

    fun lastResumedPause(events: List<CaseEventView>): ResumedPause? = events.asReversed().firstNotNullOfOrNull { event ->
        val kind = when {
            event.type == CaseEventView.PENDING_CONFIRMATION_EVENT -> WAIT_KIND_TOOL_CONFIRMATION
            event.maxIterationsReached != null -> WAIT_KIND_MAX_ITERATIONS
            else -> null
        }
        kind?.let { resumeOf(events, event.eventId, it)?.let { resume -> ResumedPause(event.eventId, kind, resume) } }
    }

    fun pauseGeneration(ref: String, waitKind: String, resumeEvent: CaseEventView): String =
        if (waitKind == WAIT_KIND_TOOL_CONFIRMATION) resumeEvent.eventId else ref

    fun parkedPause(verdict: AgentOsExecutionVerdict): AgentOsExecutionVerdict.WaitingHuman? {
        if (verdict !is AgentOsExecutionVerdict.Indeterminate || verdict.reason != HUMAN_WAIT_TIMEOUT) return null
        val kind = verdict.evidence["waitKind"] as? String ?: return null
        if (kind !in setOf(WAIT_KIND_MAX_ITERATIONS, WAIT_KIND_TOOL_CONFIRMATION)) return null
        val ref = verdict.evidence["questionRef"] as? String ?: return null
        return AgentOsExecutionVerdict.WaitingHuman(ref, evidence = verdict.evidence + ("humanWaitTimedOut" to true), waitKind = kind)
    }

    /** The last `QuestionEvent` with no matching `AnswerEvent`, if any. */
    fun lastUnansweredQuestion(events: List<CaseEventView>): PendingQuestion? {
        val answered = events.mapNotNull { it.answeredQuestionId }.toSet()
        return events
            .filter { it.type == CaseEventView.QUESTION_EVENT && it.eventId !in answered }
            .lastOrNull()
            ?.let {
                PendingQuestion(
                    questionRef = it.eventId,
                    questionText = it.questionText,
                    questionType = it.questionType,
                    options = it.questionOptions,
                )
            }
    }

    /** The flattened text of the last agent `MessageEvent`, null when absent/blank-less. */
    fun lastAgentMessage(events: List<CaseEventView>): String? =
        events.lastOrNull { it.isAgentMessage() }?.messageText()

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
