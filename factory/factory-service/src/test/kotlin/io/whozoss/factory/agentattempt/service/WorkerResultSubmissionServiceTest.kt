package io.whozoss.factory.agentattempt.service

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.CaseEventView
import io.whozoss.factory.adapter.agentos.TurnToken
import io.whozoss.factory.adapter.agentos.VerdictDeriver
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AgentStepResultObservedIdentity
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.IssuedCapability
import io.whozoss.factory.agentattempt.domain.ResultAttemptNotRefreshableException
import io.whozoss.factory.agentattempt.persistence.ScopedDurableAgentAttempt
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.WorkflowStatuses
import io.whozoss.factory.workflow.domain.WorkflowStepStateRecord
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.web.client.ResourceAccessException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.io.IOException
import java.io.InterruptedIOException

/**
 * Unit tests of the submit-time capability refresh of [WorkerResultSubmissionService] (WZ-36492, B5b).
 *
 * The refresh only applies to a `WAITING_HUMAN` attempt whose step is projected as paused (iteration limit or tool
 * confirmation) and that was resumed outside Factory. Every collaborator is a mock: the behaviour under test is the
 * decision of the service, what it reads and which token [AgentStepResultService.submitTrusted] finally receives.
 *
 * [WorkerResultSubmissionService.RefreshOutcome] is only logged by the service, never returned by `submit`, so the
 * outcome of each scenario is asserted through the private `refreshPausedCapability` (see [refreshOutcome]) once the
 * observable behaviour of `submit` was verified.
 *
 * Pure unit tests: no Spring context, no Neo4j harness.
 */
class WorkerResultSubmissionServiceTest {
    private val scope = TenantScope("org-test", "ws-test")
    private val durableAttempts = mockk<DurableAgentAttemptService>()
    private val results = mockk<AgentStepResultService>()
    private val adapter = mockk<AgentOsExecutionAdapter>()
    private val workflowRepository = mockk<WorkflowRepository>()
    private val service = WorkerResultSubmissionService(durableAttempts, results, adapter, workflowRepository)

    private val submittedAttempt = slot<DurableAgentAttempt>()
    private val refreshKey = slot<String>()
    private val result: JsonNode = ObjectMapper().readTree("""{"status":"PASS"}""")

    init {
        every { results.submitTrusted(any(), capture(submittedAttempt), any(), any(), any(), any()) } returns
            AgentStepResultSubmission("result-1", false, "sha256:result")
    }

    // ---- a resumed pause is refreshed ------------------------------------------------------------------------

    @Test
    fun `a resumed iteration-limit pause is refreshed and submitTrusted receives the attempt with the new token`() {
        val attempt = givenAttempt(AgentAttemptStatus.WAITING_HUMAN, VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        givenTurnEvents(
            listOf(
                iterationLimit("limit-1"),
                status("idle-1", "IDLE"),
                userMessage("resume-1"),
                status("running-1", "RUNNING"),
            ),
        )
        val refreshed = attempt.copy(capabilityToken = NEW_TOKEN, revision = attempt.revision + 1)
        givenCapabilityRotation(rotated = refreshed)

        service.submit(ORGANIZATION, ATTEMPT_ID, result, "key-1")

        // The limit is resumed at most once: its ref is the refresh generation.
        assertThat(refreshKey.captured).isEqualTo("agentos-query-user:$ATTEMPT_ID:limit-1")
        verify(exactly = 1) {
            results.refresh(
                scope,
                AgentStepResultObservedIdentity(ATTEMPT_ID, CASE_ID, AGENT_NAME, NAMESPACE),
                AGENTOS_RUNTIME_ID,
                "agentos-query-user:$ATTEMPT_ID:limit-1",
                any(),
                any(),
            )
        }
        verify(exactly = 1) { durableAttempts.replaceCapability(scope, attempt, OLD_TOKEN, NEW_TOKEN, any()) }
        assertThat(submittedAttempt.captured.capabilityToken).isEqualTo(NEW_TOKEN)
        verify(exactly = 1) { results.submitTrusted(scope, refreshed, result, null, "$ATTEMPT_ID:key-1", any()) }
        assertThat(refreshOutcome(attempt)).isEqualTo(WorkerResultSubmissionService.RefreshOutcome.Refreshed(refreshed))
    }

    @Test
    fun `after two confirmation rounds the refresh key carries the id of the second resume event`() {
        val attempt = givenAttempt(AgentAttemptStatus.WAITING_HUMAN, VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
        // AMBIGUOUS: the same pending confirmation is resolved, pauses again, then is resolved a second time.
        givenTurnEvents(
            listOf(
                event("agent-running", CaseEventView.AGENT_RUNNING_EVENT, mapOf("agentName" to AGENT_NAME)),
                confirmationPending("pending-1"),
                status("idle-1", "IDLE"),
                confirmationResolved("resolved-1", "pending-1"),
                status("running-1", "RUNNING"),
                status("idle-2", "IDLE"),
                confirmationResolved("resolved-2", "pending-1"),
                status("running-2", "RUNNING"),
            ),
        )
        val refreshed = attempt.copy(capabilityToken = NEW_TOKEN, revision = attempt.revision + 1)
        givenCapabilityRotation(rotated = refreshed)

        service.submit(ORGANIZATION, ATTEMPT_ID, result, "key-1")

        assertThat(refreshKey.captured)
            .isEqualTo("agentos-query-user:$ATTEMPT_ID:resolved-2")
            .doesNotContain("resolved-1")
        assertThat(submittedAttempt.captured.capabilityToken).isEqualTo(NEW_TOKEN)
        assertThat(refreshOutcome(attempt)).isInstanceOf(WorkerResultSubmissionService.RefreshOutcome.Refreshed::class.java)
    }

    // ---- nothing to refresh: the submission goes on with the original attempt --------------------------------

    @Test
    fun `a pause that was never resumed is not applicable and submitTrusted receives the original attempt`() {
        val attempt = givenAttempt(AgentAttemptStatus.WAITING_HUMAN, VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        givenTurnEvents(listOf(iterationLimit("limit-1"), status("idle-1", "IDLE")))

        service.submit(ORGANIZATION, ATTEMPT_ID, result, "key-1")

        assertNoRefreshAttempted()
        assertThat(submittedAttempt.captured).isEqualTo(attempt)
        assertThat(refreshOutcome(attempt)).isInstanceOf(WorkerResultSubmissionService.RefreshOutcome.NotApplicable::class.java)
    }

    @Test
    fun `a failing history read is caught and submitTrusted receives the original attempt`() {
        val attempt = givenAttempt(AgentAttemptStatus.WAITING_HUMAN, VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        every { adapter.persistedTurnEvents(TurnToken.unbaselined(CASE_ID, ATTEMPT_ID, scope)) } throws
            ResourceAccessException("AgentOS is down", IOException("connection refused"))

        service.submit(ORGANIZATION, ATTEMPT_ID, result, "key-1")

        assertNoRefreshAttempted()
        assertThat(submittedAttempt.captured).isEqualTo(attempt)
        assertThat(refreshOutcome(attempt)).isInstanceOf(WorkerResultSubmissionService.RefreshOutcome.NotApplicable::class.java)
    }

    @Test
    fun `an interruption of the history read is never swallowed`() {
        givenAttempt(AgentAttemptStatus.WAITING_HUMAN, VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        every { adapter.persistedTurnEvents(TurnToken.unbaselined(CASE_ID, ATTEMPT_ID, scope)) } throws
            ResourceAccessException("interrupted", InterruptedIOException("stopped"))

        try {
            assertThrows(ResourceAccessException::class.java) {
                service.submit(ORGANIZATION, ATTEMPT_ID, result, "key-1")
            }
        } finally {
            // The service restores the flag: clear it so it cannot leak into another test.
            Thread.interrupted()
        }

        verify(exactly = 0) { results.submitTrusted(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a history without a positioned baseline is not applicable and submitTrusted receives the original attempt`() {
        val attempt = givenAttempt(AgentAttemptStatus.WAITING_HUMAN, VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
        givenTurnEvents(null)

        service.submit(ORGANIZATION, ATTEMPT_ID, result, "key-1")

        assertNoRefreshAttempted()
        assertThat(submittedAttempt.captured).isEqualTo(attempt)
        assertThat(refreshOutcome(attempt)).isInstanceOf(WorkerResultSubmissionService.RefreshOutcome.NotApplicable::class.java)
    }

    // ---- a concurrent rotation of the same round: the current token is re-read -------------------------------

    @Test
    fun `a lost replaceCapability race re-reads the attempt and submits with the current token`() {
        val attempt = givenAttempt(AgentAttemptStatus.WAITING_HUMAN, VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        givenTurnEvents(resumedIterationLimit())
        givenCapabilityRotation(rotated = null)
        val winner = attempt.copy(capabilityToken = WINNER_TOKEN, revision = attempt.revision + 1)
        every { durableAttempts.find(scope, NAMESPACE, WORKFLOW_ID, STEP_ID, ATTEMPT_ID) } returns winner

        service.submit(ORGANIZATION, ATTEMPT_ID, result, "key-1")

        verify(exactly = 1) { durableAttempts.replaceCapability(scope, attempt, OLD_TOKEN, NEW_TOKEN, any()) }
        verify(exactly = 1) { durableAttempts.find(scope, NAMESPACE, WORKFLOW_ID, STEP_ID, ATTEMPT_ID) }
        assertThat(submittedAttempt.captured.capabilityToken).isEqualTo(WINNER_TOKEN)
        assertThat(refreshOutcome(attempt)).isEqualTo(WorkerResultSubmissionService.RefreshOutcome.AlreadyCurrent(winner))
    }

    @Test
    fun `a refresh that is no longer applicable re-reads the attempt and submits with the current token`() {
        val attempt = givenAttempt(AgentAttemptStatus.WAITING_HUMAN, VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        givenTurnEvents(resumedIterationLimit())
        every { results.resolveCapability(scope, OLD_TOKEN) } returns null
        every { results.refresh(scope, any(), AGENTOS_RUNTIME_ID, any(), any(), any()) } throws
            ResultAttemptNotRefreshableException()
        val winner = attempt.copy(capabilityToken = WINNER_TOKEN, revision = attempt.revision + 1)
        every { durableAttempts.find(scope, NAMESPACE, WORKFLOW_ID, STEP_ID, ATTEMPT_ID) } returns winner

        service.submit(ORGANIZATION, ATTEMPT_ID, result, "key-1")

        verify(exactly = 0) { durableAttempts.replaceCapability(any(), any(), any(), any(), any()) }
        verify(exactly = 1) { durableAttempts.find(scope, NAMESPACE, WORKFLOW_ID, STEP_ID, ATTEMPT_ID) }
        assertThat(submittedAttempt.captured.capabilityToken).isEqualTo(WINNER_TOKEN)
        assertThat(refreshOutcome(attempt)).isEqualTo(WorkerResultSubmissionService.RefreshOutcome.AlreadyCurrent(winner))
    }

    // ---- only a paused WAITING_HUMAN attempt reads the AgentOS history ---------------------------------------

    @Test
    fun `a RUNNING attempt never reads the AgentOS history`() {
        val attempt = givenAttempt(AgentAttemptStatus.RUNNING, waitKind = null)

        service.submit(ORGANIZATION, ATTEMPT_ID, result, "key-1")

        verify(exactly = 0) { adapter.persistedTurnEvents(any()) }
        assertNoRefreshAttempted()
        assertThat(submittedAttempt.captured).isEqualTo(attempt)
    }

    @Test
    fun `a question wait never reads the AgentOS history`() {
        val attempt = givenAttempt(AgentAttemptStatus.WAITING_HUMAN, VerdictDeriver.WAIT_KIND_QUESTION)

        service.submit(ORGANIZATION, ATTEMPT_ID, result, "key-1")

        verify(exactly = 0) { adapter.persistedTurnEvents(any()) }
        assertNoRefreshAttempted()
        assertThat(submittedAttempt.captured).isEqualTo(attempt)
    }

    @Test
    fun `a waiting attempt whose step has no projected wait kind never reads the AgentOS history`() {
        val attempt = givenAttempt(AgentAttemptStatus.WAITING_HUMAN, waitKind = null)

        service.submit(ORGANIZATION, ATTEMPT_ID, result, "key-1")

        verify(exactly = 0) { adapter.persistedTurnEvents(any()) }
        assertNoRefreshAttempted()
        assertThat(submittedAttempt.captured).isEqualTo(attempt)
    }

    // ---- fixtures --------------------------------------------------------------------------------------------

    /** Registers the attempt of [status] under the organization and projects [waitKind] on its step (null: none). */
    private fun givenAttempt(
        status: AgentAttemptStatus,
        waitKind: String?,
    ): DurableAgentAttempt {
        val attempt =
            DurableAgentAttempt(
                attemptId = ATTEMPT_ID,
                caseId = CASE_ID,
                namespaceId = NAMESPACE,
                workflowId = WORKFLOW_ID,
                stepId = STEP_ID,
                attemptNumber = 1,
                agentName = AGENT_NAME,
                capabilityToken = OLD_TOKEN,
                brief = "frozen brief",
                status = status,
            )
        every { durableAttempts.findByOrganizationAndAttemptId(ORGANIZATION, ATTEMPT_ID) } returns
            listOf(ScopedDurableAgentAttempt(scope, attempt))
        val payload: Map<String, Any?> =
            if (waitKind == null) emptyMap() else mapOf("waitingQuestion" to mapOf("waitKind" to waitKind))
        every { workflowRepository.findStepStates(scope, NAMESPACE, WORKFLOW_ID) } returns
            listOf(
                WorkflowStepStateRecord(
                    NAMESPACE,
                    WORKFLOW_ID,
                    STEP_ID,
                    1,
                    WorkflowStatuses.WAITING_HUMAN,
                    payload,
                ),
            )
        return attempt
    }

    /** The events of the attempt's own turn, as [AgentOsExecutionAdapter.persistedTurnEvents] answers them. */
    private fun givenTurnEvents(events: List<CaseEventView>?) {
        every { adapter.persistedTurnEvents(TurnToken.unbaselined(CASE_ID, ATTEMPT_ID, scope)) } returns events
    }

    /**
     * The compare-and-set operations of a rotation: the capability carries no refresh key yet, `refresh` issues
     * [NEW_TOKEN] (its key is captured in [refreshKey]) and `replaceCapability` answers [rotated] (null: lost race).
     */
    private fun givenCapabilityRotation(rotated: DurableAgentAttempt?) {
        every { results.resolveCapability(scope, OLD_TOKEN) } returns null
        every { results.refresh(scope, any(), AGENTOS_RUNTIME_ID, capture(refreshKey), any(), any()) } returns
            IssuedCapability(NEW_TOKEN, "2026-01-01T02:00:00Z")
        every { durableAttempts.replaceCapability(scope, any(), OLD_TOKEN, NEW_TOKEN, any()) } returns rotated
    }

    private fun resumedIterationLimit(): List<CaseEventView> =
        listOf(
            iterationLimit("limit-1"),
            status("idle-1", "IDLE"),
            userMessage("resume-1"),
            status("running-1", "RUNNING"),
        )

    private fun assertNoRefreshAttempted() {
        verify(exactly = 0) { results.refresh(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { durableAttempts.replaceCapability(any(), any(), any(), any(), any()) }
    }

    /**
     * The outcome of the refresh of [attempt], read through the private `refreshPausedCapability`: the service only
     * logs it. The mocks are stateless, so calling it after `submit` and its verifications is safe.
     */
    private fun refreshOutcome(attempt: DurableAgentAttempt): WorkerResultSubmissionService.RefreshOutcome {
        val method =
            WorkerResultSubmissionService::class.java
                .getDeclaredMethod("refreshPausedCapability", TenantScope::class.java, DurableAgentAttempt::class.java)
        method.trySetAccessible()
        return method.invoke(service, scope, attempt) as WorkerResultSubmissionService.RefreshOutcome
    }

    private fun event(
        id: String,
        type: String,
        extra: Map<String, Any?> = emptyMap(),
    ): CaseEventView =
        CaseEventView(
            eventId = id,
            type = type,
            caseId = CASE_ID,
            timestamp = "2026-01-01T00:00:00Z",
            raw = mapOf<String, Any?>("id" to id, "type" to type, "caseId" to CASE_ID) + extra,
        )

    private fun status(
        id: String,
        status: String,
    ) = event(id, CaseEventView.CASE_STATUS_EVENT, mapOf("status" to status))

    private fun userMessage(id: String) = event(id, CaseEventView.MESSAGE_EVENT, mapOf("actor" to mapOf("role" to "USER")))

    private fun iterationLimit(id: String) =
        event(id, CaseEventView.AGENT_FINISHED_EVENT, mapOf("maxIterationsReached" to 50, "agentName" to AGENT_NAME))

    private fun confirmationPending(id: String) = event(id, CaseEventView.PENDING_CONFIRMATION_EVENT, mapOf("toolName" to "deploy"))

    private fun confirmationResolved(
        id: String,
        pendingEventId: String,
    ) = event(id, CaseEventView.CONFIRMATION_RESOLVED_EVENT, mapOf("pendingEventId" to pendingEventId))

    private companion object {
        const val ORGANIZATION = "org-test"
        const val NAMESPACE = "ns-1"
        const val WORKFLOW_ID = "wf-1"
        const val STEP_ID = "step-1"
        const val ATTEMPT_ID = "attempt-1"
        const val CASE_ID = "case-1"
        const val AGENT_NAME = "Builder"
        const val OLD_TOKEN = "old-token"
        const val NEW_TOKEN = "new-token"
        const val WINNER_TOKEN = "winner-token"
        const val AGENTOS_RUNTIME_ID = "agentos-primary"
    }
}
