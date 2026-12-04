package io.whozoss.factory.adapter.agentos

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class VerdictDeriverTest {

    private val context = VerdictDeriver.DerivationContext(caseId = "case-1")

    private fun status(id: String, status: String) = CaseEventView(
        eventId = id,
        type = CaseEventView.CASE_STATUS_EVENT,
        caseId = "case-1",
        timestamp = "2026-01-01T00:00:0${id.last()}Z",
        raw = mapOf("id" to id, "type" to "CaseStatusEvent", "status" to status),
    )

    private fun agentMessage(id: String, text: String) = CaseEventView(
        eventId = id,
        type = CaseEventView.MESSAGE_EVENT,
        caseId = "case-1",
        timestamp = "2026-01-01T00:00:0${id.last()}Z",
        raw = mapOf(
            "id" to id,
            "type" to "MessageEvent",
            "actor" to mapOf("role" to "AGENT"),
            "content" to listOf(mapOf("content" to text)),
        ),
    )

    private fun question(id: String, text: String) = CaseEventView(
        eventId = id,
        type = CaseEventView.QUESTION_EVENT,
        caseId = "case-1",
        timestamp = "2026-01-01T00:00:00Z",
        raw = mapOf("id" to id, "type" to "QuestionEvent", "question" to text),
    )

    private fun answer(id: String, questionId: String) = CaseEventView(
        eventId = id,
        type = CaseEventView.ANSWER_EVENT,
        caseId = "case-1",
        timestamp = "2026-01-01T00:00:01Z",
        raw = mapOf("id" to id, "type" to "AnswerEvent", "questionId" to questionId),
    )

    private fun errorEvent(id: String, code: String?, status: Int?, message: String = "provider refused") =
        CaseEventView(id, "ErrorEvent", "case-1", null, mapOf("errorCode" to code, "httpStatus" to status, "message" to message))

    @Test
    fun `provider errors in the current turn fail with bounded evidence`() {
        val running = status("e1", "RUNNING")
        val idle = status("e2", "IDLE")
        val error = errorEvent("err", "CONTEXT_TOO_LARGE", 400)
        val finished = CaseEventView("f1", "AgentFinishedEvent", "case-1", null, emptyMap())
        val events = listOf(running, error, finished, idle)
        val verdict = VerdictDeriver.derive(events, context) as AgentOsExecutionVerdict.Failed
        assertThat(verdict.code).isEqualTo("CONTEXT_TOO_LARGE")
        assertThat(verdict.message).isEqualTo("provider refused")
        assertThat(verdict.evidence).containsEntry("providerErrorCode", "CONTEXT_TOO_LARGE")
            .containsEntry("httpStatus", 400).containsEntry("errorEventId", "err").containsEntry("caseStatus", "IDLE")
        val proof = VerdictDeriver.deriveWithProof(events, context, "attempt", HighWaterMark(null, null))
        assertThat(proof.verdict).isEqualTo(verdict)
        assertThat(proof.runtimeProof?.eventId).isEqualTo("e2")
        listOf("PROVIDER_CLIENT_ERROR" to 401, "PROVIDER_SERVER_ERROR" to 503).forEach { (code, status) ->
            val other = VerdictDeriver.derive(listOf(running, errorEvent("err", code, status), idle), context) as AgentOsExecutionVerdict.Failed
            assertThat(other.code).isEqualTo("AGENT_PROVIDER_ERROR")
            assertThat(other.message).isEqualTo("provider refused")
        }
        val long = VerdictDeriver.derive(listOf(running, errorEvent("err", "PROVIDER_CLIENT_ERROR", 400, "x".repeat(2000)), idle), context) as AgentOsExecutionVerdict.Failed
        assertThat(long.message).isEqualTo("x".repeat(500) + "…")
    }

    @Test
    fun `legacy and earlier errors do not fail a later turn and terminal statuses retain precedence`() {
        val running = status("e1", "RUNNING")
        val idle = status("e2", "IDLE")
        assertNoStructuredResult(VerdictDeriver.derive(listOf(running, errorEvent("err", null, 400), idle), context))
        assertNoStructuredResult(VerdictDeriver.derive(listOf(running, errorEvent("err", "UNKNOWN", 400), idle), context))
        val old = listOf(running, errorEvent("err", "CONTEXT_TOO_LARGE", 400), idle, userMessage("u1"), status("e3", "RUNNING"), agentMessage("m1", "done"), status("e4", "IDLE"))
        assertNoStructuredResult(VerdictDeriver.derive(old, context))
        val failure = errorEvent("err", "CONTEXT_TOO_LARGE", 400)
        assertThat((VerdictDeriver.derive(listOf(running, failure, status("e2", "KILLED")), context) as AgentOsExecutionVerdict.Failed).code).isEqualTo("AGENT_CASE_KILLED")
        assertThat(VerdictDeriver.derive(listOf(running, failure, status("e2", "KILLED")), context.copy(interruptRequested = true))).isInstanceOf(AgentOsExecutionVerdict.Interrupted::class.java)
        assertThat((VerdictDeriver.derive(listOf(running, failure, status("e2", "ERROR")), context) as AgentOsExecutionVerdict.Failed).code).isEqualTo("AGENT_CASE_ERROR")
    }

    @Test
    fun `iteration limit and confirmation derive human waits`() {
        val limit = CaseEventView("limit", "AgentFinishedEvent", "case-1", null,
            mapOf("maxIterationsReached" to 50, "agentName" to "Builder"))
        val pending = CaseEventView("pending", "PendingConfirmationEvent", "case-1", null, mapOf("toolName" to "tool"))
        val idle = status("e2", "IDLE")
        val limitVerdict = VerdictDeriver.derive(listOf(limit, idle), context) as AgentOsExecutionVerdict.WaitingHuman
        assertThat(limitVerdict.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        assertThat(limitVerdict.questionRef).isEqualTo("limit")
        assertThat(limitVerdict.evidence["maxIterationsReached"]).isEqualTo(50)
        val confirmation = VerdictDeriver.derive(listOf(limit, pending, idle), context) as AgentOsExecutionVerdict.WaitingHuman
        assertThat(confirmation.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
        assertThat(confirmation.questionRef).isEqualTo("pending")
    }

    @Test
    fun `resume makes old idle stale and timed out pause can be parked`() {
        val limit = CaseEventView("limit", "AgentFinishedEvent", "case-1", null, mapOf("maxIterationsReached" to 50))
        val idle = status("e2", "IDLE")
        val resume = CaseEventView("resume", "MessageEvent", "case-1", null, mapOf("actor" to mapOf("role" to "USER")))
        val events = listOf(limit, idle, resume)
        assertThat(VerdictDeriver.derive(events, context)).isNull()
        assertThat(VerdictDeriver.resumeOf(events, "limit", VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)).isEqualTo(resume)
        val timeout = AgentOsExecutionVerdict.Indeterminate(VerdictDeriver.HUMAN_WAIT_TIMEOUT,
            mapOf("questionRef" to "limit", "waitKind" to VerdictDeriver.WAIT_KIND_MAX_ITERATIONS))
        assertThat(VerdictDeriver.parkedPause(timeout)?.evidence?.get("humanWaitTimedOut")).isEqualTo(true)
    }

    @Test
    fun `no events derives no verdict`() {
        assertThat(VerdictDeriver.derive(emptyList(), context)).isNull()
    }

    @Test
    fun `RUNNING proves only that the execution started - never a verdict`() {
        assertThat(VerdictDeriver.derive(listOf(status("e1", "RUNNING")), context)).isNull()
        assertThat(VerdictDeriver.derive(listOf(status("e1", "PENDING")), context)).isNull()
    }

    @Test
    fun `IDLE with an unanswered question is WaitingHuman with the question id as ref`() {
        val verdict = VerdictDeriver.derive(
            listOf(status("e1", "RUNNING"), question("q1", "Which branch?"), status("e2", "IDLE")),
            context,
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.WaitingHuman::class.java)
        verdict as AgentOsExecutionVerdict.WaitingHuman
        assertThat(verdict.questionRef).isEqualTo("q1")
        assertThat(verdict.questionText).isEqualTo("Which branch?")
        assertThat(verdict.evidence["caseStatus"]).isEqualTo("IDLE")
    }

    @Test
    fun `IDLE with an answered question and an agent message is Indeterminate - free text is not a result`() {
        val verdict = VerdictDeriver.derive(
            listOf(
                question("q1", "Which branch?"),
                answer("a1", "q1"),
                agentMessage("m1", "done on main"),
                status("e2", "IDLE"),
            ),
            context,
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).reason)
            .isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
    }

    @Test
    fun `IDLE with a free-text agent message is Indeterminate - never an authoritative Succeeded`() {
        val verdict = VerdictDeriver.derive(
            listOf(status("e1", "RUNNING"), agentMessage("m1", "all good"), status("e2", "IDLE")),
            context,
        )

        // A raw agent message is observation evidence only: the authoritative
        // success of an agent step comes exclusively from a structured
        // submission through the capability channel.
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
        assertThat(verdict.evidence).containsEntry("caseId", "case-1")
        assertThat(verdict.evidence).containsEntry("caseStatus", "IDLE")
        assertThat(verdict.evidence).containsEntry("summary", "all good")
    }

    @Test
    fun `IDLE without question and without structured output is Indeterminate - never Succeeded`() {
        val verdict = VerdictDeriver.derive(
            listOf(status("e1", "RUNNING"), status("e2", "IDLE")),
            context,
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).reason)
            .isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
    }

    @Test
    fun `ERROR is Failed and never Succeeded`() {
        val verdict = VerdictDeriver.derive(
            listOf(status("e1", "RUNNING"), status("e2", "ERROR")),
            context,
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Failed::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Failed).code).isEqualTo("AGENT_CASE_ERROR")
    }

    @Test
    fun `KILLED is Failed and never Succeeded`() {
        val verdict = VerdictDeriver.derive(
            listOf(status("e1", "RUNNING"), status("e2", "KILLED")),
            context,
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Failed::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Failed).code).isEqualTo("AGENT_CASE_KILLED")
    }

    @Test
    fun `KILLED after a caller-initiated interrupt is Interrupted`() {
        val verdict = VerdictDeriver.derive(
            listOf(status("e1", "RUNNING"), status("e2", "KILLED")),
            context.copy(interruptRequested = true, interruptReason = "budget exceeded"),
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Interrupted::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Interrupted).reason).isEqualTo("budget exceeded")
    }

    @Test
    fun `transient events never feed the verdict`() {
        val thinking = CaseEventView(
            eventId = "t1",
            type = "ThinkingEvent",
            caseId = "case-1",
            timestamp = "2026-01-01T00:00:00Z",
            raw = mapOf("id" to "t1", "type" to "ThinkingEvent"),
        )
        // IDLE + only a transient event besides → still Indeterminate, not Succeeded
        val verdict = VerdictDeriver.derive(listOf(thinking, status("e2", "IDLE")), context)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
    }

    @Test
    fun `evidence carries the turn facts even when the verdict is not authoritative`() {
        val toolResponse = CaseEventView(
            eventId = "tr1",
            type = "ToolResponseEvent",
            caseId = "case-1",
            timestamp = "2026-01-01T00:00:01Z",
            raw = mapOf("id" to "tr1", "type" to "ToolResponseEvent"),
        )
        val agentFinished = CaseEventView(
            eventId = "af1",
            type = "AgentFinishedEvent",
            caseId = "case-1",
            timestamp = "2026-01-01T00:00:02Z",
            raw = mapOf("id" to "af1", "type" to "AgentFinishedEvent"),
        )

        val verdict = VerdictDeriver.derive(
            listOf(toolResponse, agentFinished, agentMessage("m1", "done"), status("e3", "IDLE")),
            context,
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        val evidence = (verdict as AgentOsExecutionVerdict.Indeterminate).evidence
        assertThat(evidence["agentTurns"]).isEqualTo(1)
        assertThat(evidence["toolCalls"]).isEqualTo(1)
        assertThat(evidence["modifiedFiles"]).isEqualTo(emptyList<String>())
    }

    // ---- pauses (iteration limit / tool confirmation) ----

    private fun event(id: String, type: String, fields: Map<String, Any?> = emptyMap()) = CaseEventView(
        eventId = id,
        type = type,
        caseId = "case-1",
        timestamp = null,
        raw = mapOf<String, Any?>("id" to id, "type" to type, "caseId" to "case-1") + fields,
    )

    private fun limit(id: String, agent: String = "Builder", max: Int = 50) = event(
        id,
        CaseEventView.AGENT_FINISHED_EVENT,
        mapOf("agentName" to agent, "maxIterationsReached" to max),
    )

    private fun finished(id: String, agent: String) =
        event(id, CaseEventView.AGENT_FINISHED_EVENT, mapOf("agentName" to agent))

    private fun running(id: String, agent: String) =
        event(id, CaseEventView.AGENT_RUNNING_EVENT, mapOf("agentName" to agent))

    private fun selected(id: String, agent: String) =
        event(id, CaseEventView.AGENT_SELECTED_EVENT, mapOf("agentName" to agent))

    private fun pending(id: String, tool: String = "deploy") =
        event(id, CaseEventView.PENDING_CONFIRMATION_EVENT, mapOf("toolName" to tool))

    private fun resolved(id: String, pendingId: String) =
        event(id, CaseEventView.CONFIRMATION_RESOLVED_EVENT, mapOf("pendingEventId" to pendingId))

    private fun userMessage(id: String, startsAgentTurn: Boolean? = null): CaseEventView {
        val fields = mutableMapOf<String, Any?>("actor" to mapOf("role" to "USER"), "content" to "Continue")
        if (startsAgentTurn != null) fields["startsAgentTurn"] = startsAgentTurn
        return event(id, CaseEventView.MESSAGE_EVENT, fields)
    }

    private fun derive(events: List<CaseEventView>) = VerdictDeriver.derive(events, context)

    private fun waiting(events: List<CaseEventView>) = derive(events) as AgentOsExecutionVerdict.WaitingHuman

    private fun assertNoStructuredResult(verdict: AgentOsExecutionVerdict?) {
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).reason)
            .isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
    }

    @Test
    fun `IDLE after an iteration limit is a max-iterations WaitingHuman with the agent facts`() {
        val verdict = waiting(
            listOf(
                status("e1", "RUNNING"),
                agentMessage("m1", "partial work"),
                limit("limit", agent = "Builder", max = 50),
                status("e2", "IDLE"),
            ),
        )

        assertThat(verdict.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        assertThat(verdict.questionRef).isEqualTo("limit")
        assertThat(verdict.questionText).isEqualTo("partial work")
        assertThat(verdict.evidence).containsEntry("questionRef", "limit")
        assertThat(verdict.evidence).containsEntry("waitKind", VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        assertThat(verdict.evidence).containsEntry("agentName", "Builder")
        assertThat(verdict.evidence).containsEntry("maxIterationsReached", 50)
        assertThat(verdict.evidence).containsEntry("summary", "partial work")
        assertThat(verdict.evidence).containsEntry("caseStatus", "IDLE")
    }

    @Test
    fun `IDLE after an unresolved tool confirmation is a confirmation WaitingHuman owned by the running agent`() {
        val verdict = waiting(
            listOf(
                status("e1", "RUNNING"),
                running("r1", "Reviewer"),
                // another agent finished earlier: it must never become the owner of the confirmation
                finished("f0", "Other"),
                agentMessage("m1", "about to deploy"),
                pending("p1", tool = "deploy"),
                status("e2", "IDLE"),
            ),
        )

        assertThat(verdict.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
        assertThat(verdict.questionRef).isEqualTo("p1")
        assertThat(verdict.evidence).containsEntry("questionRef", "p1")
        assertThat(verdict.evidence).containsEntry("waitKind", VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
        assertThat(verdict.evidence).containsEntry("agentName", "Reviewer")
        assertThat(verdict.evidence).containsEntry("toolName", "deploy")
        assertThat(verdict.evidence).containsEntry("summary", "about to deploy")
    }

    @Test
    fun `AC8 - the question wins over the confirmation which wins over the iteration limit`() {
        val base = listOf(
            status("e1", "RUNNING"),
            running("r1", "Builder"),
            limit("limit"),
            pending("p1"),
            question("q1", "Which branch?"),
        )
        val idle = status("e2", "IDLE")

        val all = waiting(base + idle)
        assertThat(all.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_QUESTION)
        assertThat(all.questionRef).isEqualTo("q1")
        assertThat(all.evidence).containsEntry("waitKind", VerdictDeriver.WAIT_KIND_QUESTION)

        val questionAnswered = waiting(base + answer("a1", "q1") + idle)
        assertThat(questionAnswered.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
        assertThat(questionAnswered.questionRef).isEqualTo("p1")

        val confirmationResolved = waiting(base + answer("a1", "q1") + resolved("c1", "p1") + idle)
        assertThat(confirmationResolved.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        assertThat(confirmationResolved.questionRef).isEqualTo("limit")
    }

    @Test
    fun `an iteration limit followed by a turn-starting user message then a normal finish is Indeterminate`() {
        val verdict = derive(
            listOf(
                status("e1", "RUNNING"),
                limit("limit"),
                status("e2", "IDLE"),
                userMessage("u1"),
                status("e3", "RUNNING"),
                agentMessage("m1", "all done"),
                finished("f1", "Builder"),
                status("e4", "IDLE"),
            ),
        )

        assertNoStructuredResult(verdict)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).evidence).containsEntry("summary", "all done")
    }

    @Test
    fun `an iteration limit followed by a user message that does not start a turn is still a WaitingHuman`() {
        val beforeIdle = waiting(
            listOf(status("e1", "RUNNING"), limit("limit"), userMessage("u1", startsAgentTurn = false), status("e2", "IDLE")),
        )
        assertThat(beforeIdle.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        assertThat(beforeIdle.questionRef).isEqualTo("limit")

        // after the IDLE it does not resume anything either: the IDLE is not stale
        val afterIdle = waiting(
            listOf(status("e1", "RUNNING"), limit("limit"), status("e2", "IDLE"), userMessage("u1", startsAgentTurn = false)),
        )
        assertThat(afterIdle.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        assertThat(afterIdle.questionRef).isEqualTo("limit")
    }

    @Test
    fun `a resolved tool confirmation is Indeterminate`() {
        val verdict = derive(
            listOf(
                status("e1", "RUNNING"),
                running("r1", "Reviewer"),
                pending("p1"),
                resolved("c1", "p1"),
                status("e2", "IDLE"),
            ),
        )

        assertNoStructuredResult(verdict)
    }

    @Test
    fun `AMBIGUOUS confirmation - the same pending is waited on again after the new IDLE`() {
        val firstRound = listOf(
            status("e1", "RUNNING"),
            running("r1", "Reviewer"),
            pending("p1"),
            status("e2", "IDLE"),
        )
        assertThat(waiting(firstRound).questionRef).isEqualTo("p1")

        // the ambiguous answer is a turn-starting user message: the first IDLE is stale until the case pauses again
        val answered = firstRound + userMessage("u1")
        assertThat(derive(answered)).isNull()

        val secondRound = answered + listOf(
            status("e3", "RUNNING"),
            agentMessage("m1", "please answer yes or no"),
            status("e4", "IDLE"),
        )
        val verdict = waiting(secondRound)
        assertThat(verdict.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
        assertThat(verdict.questionRef).isEqualTo("p1")
        assertThat(verdict.evidence).containsEntry("agentName", "Reviewer")
        assertThat(verdict.evidence).containsEntry("summary", "please answer yes or no")
    }

    @Test
    fun `AC5 scope - a confirmation abandoned for another agent does not turn a plain IDLE into a wait`() {
        val abandonedBySelection = derive(
            listOf(
                status("e1", "RUNNING"),
                running("r1", "AgentA"),
                pending("p1"),
                selected("s1", "AgentB"),
                status("e2", "IDLE"),
            ),
        )
        assertNoStructuredResult(abandonedBySelection)

        val abandonedByRunning = derive(
            listOf(
                status("e1", "RUNNING"),
                running("r1", "AgentA"),
                pending("p1"),
                running("r2", "AgentB"),
                status("e2", "IDLE"),
            ),
        )
        assertNoStructuredResult(abandonedByRunning)
    }

    @Test
    fun `AC5 scope - the same agent running again keeps its confirmation pending`() {
        val verdict = waiting(
            listOf(
                status("e1", "RUNNING"),
                running("r1", "AgentA"),
                pending("p1"),
                running("r2", "AgentA"),
                status("e2", "IDLE"),
            ),
        )

        assertThat(verdict.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
        assertThat(verdict.questionRef).isEqualTo("p1")
        assertThat(verdict.evidence).containsEntry("agentName", "AgentA")
    }

    @Test
    fun `AC12 - a question followed by IDLE and a turn-starting user message is still the question wait`() {
        val withoutMessage = listOf(status("e1", "RUNNING"), question("q1", "Which branch?"), status("e2", "IDLE"))
        val withMessage = withoutMessage + userMessage("u1")

        val verdict = waiting(withMessage)

        assertThat(verdict.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_QUESTION)
        assertThat(verdict.questionRef).isEqualTo("q1")
        assertThat(verdict.questionText).isEqualTo("Which branch?")
        assertThat(verdict).isEqualTo(waiting(withoutMessage))
    }

    @Test
    fun `resume guard - a pause then IDLE then a turn-starting user message derives no verdict`() {
        assertThat(VerdictDeriver.pausedThenResumed(listOf(limit("limit"), status("e1", "IDLE"), userMessage("u1")))).isTrue()
        assertThat(derive(listOf(status("e0", "RUNNING"), limit("limit"), status("e1", "IDLE"), userMessage("u1")))).isNull()
    }

    @Test
    fun `resume guard - a confirmation resolved after the IDLE derives no verdict`() {
        val events = listOf(
            status("e0", "RUNNING"),
            running("r1", "Reviewer"),
            pending("p1"),
            status("e1", "IDLE"),
            resolved("c1", "p1"),
        )

        assertThat(VerdictDeriver.pausedThenResumed(events)).isTrue()
        assertThat(derive(events)).isNull()
    }

    @Test
    fun `resume guard - is off for a question, for an unresumed pause and for a non-starting message`() {
        val questionThenMessage = listOf(question("q1", "Which branch?"), status("e1", "IDLE"), userMessage("u1"))
        assertThat(VerdictDeriver.pausedThenResumed(questionThenMessage)).isFalse()

        val unresumed = listOf(limit("limit"), status("e1", "IDLE"))
        assertThat(VerdictDeriver.pausedThenResumed(unresumed)).isFalse()

        val notStarting = listOf(limit("limit"), status("e1", "IDLE"), userMessage("u1", startsAgentTurn = false))
        assertThat(VerdictDeriver.pausedThenResumed(notStarting)).isFalse()

        // a RUNNING status after the IDLE is the newest status: the IDLE is no longer the latest, nothing is stale
        val newerStatus = listOf(limit("limit"), status("e1", "IDLE"), status("e2", "RUNNING"))
        assertThat(VerdictDeriver.pausedThenResumed(newerStatus)).isFalse()
    }

    @Test
    fun `isResumeEvent follows the pause kind and never resumes a question`() {
        val user = userMessage("u1")
        val notStarting = userMessage("u2", startsAgentTurn = false)
        val runningStatus = status("e1", "RUNNING")
        val resolvedOwn = resolved("c1", "p1")
        val resolvedOther = resolved("c2", "p2")
        val limitKind = VerdictDeriver.WAIT_KIND_MAX_ITERATIONS
        val confirmationKind = VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION

        assertThat(VerdictDeriver.isResumeEvent(user, "limit", limitKind)).isTrue()
        assertThat(VerdictDeriver.isResumeEvent(runningStatus, "limit", limitKind)).isTrue()
        assertThat(VerdictDeriver.isResumeEvent(notStarting, "limit", limitKind)).isFalse()
        // a confirmation resolution only resumes a confirmation, and only its own pending
        assertThat(VerdictDeriver.isResumeEvent(resolvedOwn, "p1", confirmationKind)).isTrue()
        assertThat(VerdictDeriver.isResumeEvent(resolvedOther, "p1", confirmationKind)).isFalse()
        assertThat(VerdictDeriver.isResumeEvent(resolvedOwn, "p1", limitKind)).isFalse()
        // a question is resumed by its answer, never by these events
        assertThat(VerdictDeriver.isResumeEvent(user, "q1", VerdictDeriver.WAIT_KIND_QUESTION)).isFalse()
        assertThat(VerdictDeriver.isResumeEvent(runningStatus, "q1", VerdictDeriver.WAIT_KIND_QUESTION)).isFalse()
    }

    @Test
    fun `resumeOf returns the last resume candidate and one generation per AMBIGUOUS round`() {
        val confirmation = VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION
        val firstRound = listOf(
            running("r1", "Reviewer"),
            pending("p1"),
            status("e1", "IDLE"),
            userMessage("u1"),
            status("e2", "RUNNING"),
        )
        val secondRound = listOf(
            status("e3", "IDLE"),
            userMessage("u2"),
            status("e4", "RUNNING"),
            agentMessage("m1", "still ambiguous"),
            status("e5", "IDLE"),
        )
        val events = firstRound + secondRound

        val first = VerdictDeriver.resumeOf(firstRound, "p1", confirmation)
        val second = VerdictDeriver.resumeOf(events, "p1", confirmation)

        assertThat(first?.eventId).isEqualTo("u1")
        assertThat(second?.eventId).isEqualTo("u2")
        val firstGeneration = VerdictDeriver.pauseGeneration("p1", confirmation, first!!)
        val secondGeneration = VerdictDeriver.pauseGeneration("p1", confirmation, second!!)
        assertThat(firstGeneration).isEqualTo("u1")
        assertThat(secondGeneration).isEqualTo("u2")
        assertThat(firstGeneration).isNotEqualTo(secondGeneration)
    }

    @Test
    fun `resumeOf is armed by an IDLE and a RUNNING status resumes when no message does`() {
        val limitKind = VerdictDeriver.WAIT_KIND_MAX_ITERATIONS
        val resumedByStatus = listOf(limit("limit"), status("e1", "IDLE"), status("e2", "RUNNING"))
        assertThat(VerdictDeriver.resumeOf(resumedByStatus, "limit", limitKind)?.eventId).isEqualTo("e2")

        // a message before any IDLE is not a resume: the scan is not armed yet
        val messageBeforeIdle = listOf(limit("limit"), userMessage("u1"), status("e1", "IDLE"))
        assertThat(VerdictDeriver.resumeOf(messageBeforeIdle, "limit", limitKind)).isNull()

        val resolvedByConfirmation = listOf(
            running("r1", "Reviewer"),
            pending("p1"),
            status("e1", "IDLE"),
            resolved("c1", "p1"),
        )
        val confirmationKind = VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION
        val resume = VerdictDeriver.resumeOf(resolvedByConfirmation, "p1", confirmationKind)
        assertThat(resume?.eventId).isEqualTo("c1")
        assertThat(VerdictDeriver.pauseGeneration("p1", confirmationKind, resume!!)).isEqualTo("c1")

        assertThat(VerdictDeriver.resumeOf(resumedByStatus, "unknown", limitKind)).isNull()
        assertThat(VerdictDeriver.resumeOf(resumedByStatus, "limit", VerdictDeriver.WAIT_KIND_QUESTION)).isNull()
    }

    @Test
    fun `lastResumedPause finds the latest resumed pause and its generation`() {
        val limited = listOf(
            status("e0", "RUNNING"),
            limit("limit"),
            status("e1", "IDLE"),
            userMessage("u1"),
            status("e2", "RUNNING"),
        )
        val limitResume = VerdictDeriver.lastResumedPause(limited)
        assertThat(limitResume?.ref).isEqualTo("limit")
        assertThat(limitResume?.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        assertThat(limitResume?.resumeEvent?.eventId).isEqualTo("u1")
        // an iteration limit is resumed at most once: its generation is the pause ref
        assertThat(VerdictDeriver.pauseGeneration(limitResume!!.ref, limitResume.waitKind, limitResume.resumeEvent))
            .isEqualTo("limit")

        val ambiguous = listOf(
            running("r1", "Reviewer"),
            pending("p1"),
            status("e1", "IDLE"),
            userMessage("u1"),
            status("e2", "RUNNING"),
            status("e3", "IDLE"),
            userMessage("u2"),
        )
        val confirmationResume = VerdictDeriver.lastResumedPause(ambiguous)
        assertThat(confirmationResume?.ref).isEqualTo("p1")
        assertThat(confirmationResume?.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
        assertThat(confirmationResume?.resumeEvent?.eventId).isEqualTo("u2")
        assertThat(
            VerdictDeriver.pauseGeneration(confirmationResume!!.ref, confirmationResume.waitKind, confirmationResume.resumeEvent),
        ).isEqualTo("u2")
    }

    @Test
    fun `lastResumedPause is null when no pause was resumed`() {
        assertThat(VerdictDeriver.lastResumedPause(emptyList())).isNull()
        assertThat(VerdictDeriver.lastResumedPause(listOf(limit("limit"), status("e1", "IDLE")))).isNull()
        assertThat(
            VerdictDeriver.lastResumedPause(listOf(question("q1", "Which branch?"), status("e1", "IDLE"), answer("a1", "q1"))),
        ).isNull()
    }

    @Test
    fun `parkedPause turns a timed out pause into a WaitingHuman flagged as timed out`() {
        val limitTimeout = AgentOsExecutionVerdict.Indeterminate(
            VerdictDeriver.HUMAN_WAIT_TIMEOUT,
            mapOf("questionRef" to "limit", "waitKind" to VerdictDeriver.WAIT_KIND_MAX_ITERATIONS, "caseId" to "case-1"),
        )
        val parkedLimit = VerdictDeriver.parkedPause(limitTimeout)!!
        assertThat(parkedLimit.questionRef).isEqualTo("limit")
        assertThat(parkedLimit.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        assertThat(parkedLimit.evidence).containsEntry("humanWaitTimedOut", true)
        assertThat(parkedLimit.evidence).containsEntry("caseId", "case-1")

        val confirmationTimeout = AgentOsExecutionVerdict.Indeterminate(
            VerdictDeriver.HUMAN_WAIT_TIMEOUT,
            mapOf("questionRef" to "p1", "waitKind" to VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION),
        )
        val parkedConfirmation = VerdictDeriver.parkedPause(confirmationTimeout)!!
        assertThat(parkedConfirmation.questionRef).isEqualTo("p1")
        assertThat(parkedConfirmation.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
    }

    @Test
    fun `parkedPause is null for a question timeout, a missing kind, a missing ref or another verdict`() {
        val questionTimeout = AgentOsExecutionVerdict.Indeterminate(
            VerdictDeriver.HUMAN_WAIT_TIMEOUT,
            mapOf("questionRef" to "q1", "waitKind" to VerdictDeriver.WAIT_KIND_QUESTION),
        )
        assertThat(VerdictDeriver.parkedPause(questionTimeout)).isNull()

        val noKind = AgentOsExecutionVerdict.Indeterminate(VerdictDeriver.HUMAN_WAIT_TIMEOUT, mapOf("questionRef" to "q1"))
        assertThat(VerdictDeriver.parkedPause(noKind)).isNull()

        val noRef = AgentOsExecutionVerdict.Indeterminate(
            VerdictDeriver.HUMAN_WAIT_TIMEOUT,
            mapOf("waitKind" to VerdictDeriver.WAIT_KIND_MAX_ITERATIONS),
        )
        assertThat(VerdictDeriver.parkedPause(noRef)).isNull()

        val otherReason = AgentOsExecutionVerdict.Indeterminate(
            VerdictDeriver.OBSERVATION_TIMEOUT,
            mapOf("questionRef" to "limit", "waitKind" to VerdictDeriver.WAIT_KIND_MAX_ITERATIONS),
        )
        assertThat(VerdictDeriver.parkedPause(otherReason)).isNull()

        val notIndeterminate = AgentOsExecutionVerdict.Failed("AGENT_CASE_ERROR", "error")
        assertThat(VerdictDeriver.parkedPause(notIndeterminate)).isNull()
    }
}
