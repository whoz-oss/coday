package io.whozoss.factory.workflow

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.CaseEventView
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.IdempotencyKeyCollisionException
import io.whozoss.factory.agentattempt.domain.IssuedCapability
import io.whozoss.factory.agentattempt.persistence.IdempotencyRecord
import io.whozoss.factory.agentattempt.persistence.IdempotencyRepository
import io.whozoss.factory.agentattempt.service.AgentStepResultService
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowException
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.workflowException
import io.whozoss.factory.workflow.domain.workflowStatusCode
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.WorkflowHttpResult
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.web.client.ResourceAccessException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Unit tests of the governed `continueAgent` command (WZ-36492): Continue of an agent paused at its iteration limit.
 *
 * AgentOS is replaced by a fake event list behind a mocked [AgentOsExecutionAdapter]: `persistedTurnEvents` returns the
 * current list and `postContinuation` appends the user message to it, exactly as AgentOS persists the message before
 * answering the POST. That is what lets the tests prove that a concurrent request, a retry after a failed post and a
 * retry after a crash never post a second Continue for the same pause.
 */
class WorkflowAgentContinuationTest {

    private val scope = TenantScope("org", "workstream")
    private val namespace = "00000000-0000-4000-8000-000000000001"
    private val workflowId = "workflow-1"
    private val stepId = "implement"
    private val caseId = "case-p"
    private val attemptId = "attempt-p"
    private val actor = "alice"
    private val pauseId = "fin-1"
    private val mapper = jacksonObjectMapper()

    private val repository = mockk<WorkflowRepository>()
    private val attempts = mockk<DurableAgentAttemptService>()
    private val adapter = mockk<AgentOsExecutionAdapter>()
    private val results = mockk<AgentStepResultService>()
    private val idempotency = InMemoryIdempotency()

    private val service = WorkflowService(
        repository,
        mockk<WorkflowEvidenceRepository>(),
        mockk<HumanInteractionRepository>(),
        mockk<WorkflowSseHub>(relaxed = true),
        durableAgentAttemptService = attempts,
        agentOsExecutionAdapter = adapter,
        agentStepResultService = results,
        idempotencyRepository = idempotency,
        objectMapper = mapper,
    )

    /** Thread-safe store; [failNextSave] simulates a crash between the post and the idempotency save. */
    private class InMemoryIdempotency : IdempotencyRepository {
        val store = ConcurrentHashMap<String, IdempotencyRecord>()

        @Volatile
        var failNextSave = false

        override fun find(scope: TenantScope, idempotencyKey: String) = store[idempotencyKey]

        override fun save(scope: TenantScope, idempotencyKey: String, requestHash: String, responsePayload: String) {
            if (failNextSave) {
                failNextSave = false
                throw IllegalStateException("crash before the idempotency record was saved")
            }
            store[idempotencyKey] = IdempotencyRecord(requestHash, responsePayload, "completed")
        }
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private fun event(id: String, type: String, vararg extra: Pair<String, Any?>) =
        CaseEventView(id, type, caseId, null, mapOf<String, Any?>("id" to id, "type" to type, "caseId" to caseId) + extra)

    private fun status(id: String, value: String) = event(id, CaseEventView.CASE_STATUS_EVENT, "status" to value)

    private fun userMessage(id: String) =
        event(id, CaseEventView.MESSAGE_EVENT, "actor" to mapOf("role" to "USER"), "content" to "Continue")

    private fun agentRunning() = event("run-1", CaseEventView.AGENT_RUNNING_EVENT, "agentName" to "Builder")

    private fun finishedAtLimit() =
        event(pauseId, CaseEventView.AGENT_FINISHED_EVENT, "agentName" to "Builder", "maxIterationsReached" to 50)

    /** History of an agent that stopped at its iteration limit and is idle. */
    private fun limitHistory() = listOf(status("st-1", "RUNNING"), agentRunning(), finishedAtLimit(), status("idle-1", "IDLE"))

    private fun confirmationHistory() = listOf(
        status("st-1", "RUNNING"),
        agentRunning(),
        event("pc-1", CaseEventView.PENDING_CONFIRMATION_EVENT, "toolName" to "bash"),
        status("idle-1", "IDLE"),
    )

    private fun questionHistory() = listOf(
        status("st-1", "RUNNING"),
        event("q-1", CaseEventView.QUESTION_EVENT, "question" to "Which branch?", "questionType" to "FREE_TEXT"),
        status("idle-1", "IDLE"),
    )

    private fun pausedAttempt(
        attemptStatus: AgentAttemptStatus = AgentAttemptStatus.WAITING_HUMAN,
        revision: Int = 4,
    ) = DurableAgentAttempt(
        attemptId = attemptId,
        caseId = caseId,
        namespaceId = namespace,
        workflowId = workflowId,
        stepId = stepId,
        attemptNumber = 1,
        agentName = "Builder",
        capabilityToken = "tok-old",
        status = attemptStatus,
        revision = revision,
    )

    private fun instance(runStatus: String = "running") = WorkflowInstanceRecord(
        namespaceId = namespace,
        workflowId = workflowId,
        revision = 3,
        status = "active",
        creationCommandHash = null,
        instance = mapOf("status" to runStatus),
        projection = emptyMap(),
    )

    /** Contents of every message posted to AgentOS, in order. */
    private val posted = CopyOnWriteArrayList<String>()

    /**
     * Stubs the collaborators for a step paused with [history]. The default `postContinuation` records the message and
     * leaves the history untouched; tests that need AgentOS to persist the message override it.
     */
    private fun stubPause(
        history: List<CaseEventView>? = limitHistory(),
        latest: DurableAgentAttempt? = pausedAttempt(),
        runStatus: String = "running",
    ) {
        every { repository.findInstance(scope, namespace, workflowId) } returns instance(runStatus)
        every { attempts.findLatestForStep(scope, namespace, workflowId, stepId) } returns latest
        every { adapter.persistedTurnEvents(any()) } returns history
        every { adapter.postContinuation(caseId, any(), actor) } answers { posted += arg<String>(1) }
        every { results.resolveCapability(any(), any()) } returns null
        every { results.refresh(any(), any(), any(), any(), any(), any()) } returns IssuedCapability("tok-new", "2099-01-01T00:00:00Z")
        every { attempts.replaceCapability(any(), any(), any(), any(), any()) } returns latest
    }

    private fun continueAgent(
        key: String = "key-1",
        message: String? = null,
        revision: Int = 4,
        pause: String = pauseId,
        actorId: String = actor,
    ): WorkflowHttpResult =
        service.continueAgent(scope, namespace, workflowId, stepId, pause, revision, message, actorId, key)

    @Suppress("UNCHECKED_CAST")
    private fun data(result: WorkflowHttpResult) = result.data as Map<String, Any?>

    private fun failure(block: () -> Unit): WorkflowException {
        val error = catchThrowable { block() }
        assertThat(error).isInstanceOf(WorkflowException::class.java)
        return error as WorkflowException
    }

    private fun scopedKey(key: String) = "agent-continuation:${scope.workstreamId}:$namespace:$workflowId:$stepId:$key"

    // ------------------------------------------------------------------
    // Happy path
    // ------------------------------------------------------------------

    @Test
    fun `a continuation refreshes the capability before posting the message and answers 202 accepted`() {
        stubPause()

        val result = continueAgent()

        assertThat(result.status).isEqualTo(202)
        assertThat(data(result)).containsEntry("workflowId", workflowId)
            .containsEntry("stepId", stepId)
            .containsEntry("attemptId", attemptId)
            .containsEntry("pauseEventId", pauseId)
            .containsEntry("status", "accepted")
            .containsEntry("idempotent", false)
        // The result capability is renewed BEFORE the agent can resume and submit.
        verifyOrder {
            results.refresh(scope, any(), "agentos-primary", "agentos-query-user:$attemptId:$pauseId", any(), any())
            attempts.replaceCapability(scope, any(), "tok-old", "tok-new", any())
            adapter.postContinuation(caseId, "Continue", actor)
        }
        assertThat(posted).containsExactly("Continue")
    }

    @Test
    fun `the idempotency record is saved with the scoped key once the message is posted`() {
        stubPause()

        continueAgent(key = "key-1")

        assertThat(idempotency.store.keys).containsExactly(scopedKey("key-1"))
        val saved = mapper.readValue(idempotency.store.getValue(scopedKey("key-1")).responsePayload, Map::class.java)
        assertThat(saved["status"]).isEqualTo("accepted")
        assertThat(saved["pauseEventId"]).isEqualTo(pauseId)
    }

    @Test
    fun `an absent or blank message posts the default Continue and a given message is trimmed`() {
        stubPause()

        continueAgent(key = "k-null", message = null)
        continueAgent(key = "k-blank", message = "   ")
        continueAgent(key = "k-text", message = "  go on please  ")

        assertThat(posted).containsExactly("Continue", "Continue", "go on please")
    }

    @Test
    fun `a message of 2000 characters is accepted and 2001 is refused before anything is posted`() {
        stubPause()

        assertThat(continueAgent(key = "k-max", message = "x".repeat(2_000)).status).isEqualTo(202)

        val error = failure { continueAgent(key = "k-over", message = "x".repeat(2_001)) }
        assertThat(error.errorCode).isEqualTo(WorkflowErrorCodes.INVALID_AGENT_CONTINUATION)
        assertThat(error.statusCode).isEqualTo(400)
        assertThat(posted).hasSize(1)
    }

    // ------------------------------------------------------------------
    // Idempotency
    // ------------------------------------------------------------------

    @Test
    fun `the same key with the same payload replays the answer with 200 and posts nothing more`() {
        stubPause()
        continueAgent()

        val replay = continueAgent()

        assertThat(replay.status).isEqualTo(200)
        assertThat(data(replay)).containsEntry("idempotent", true).containsEntry("status", "accepted")
        assertThat(posted).hasSize(1)
        verify(exactly = 1) { adapter.postContinuation(any(), any(), any()) }
        verify(exactly = 1) { results.refresh(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `the same key with another message or another revision is an idempotency key collision`() {
        stubPause()
        continueAgent(key = "key-1", message = "first")

        assertThatThrownBy { continueAgent(key = "key-1", message = "second") }
            .isInstanceOf(IdempotencyKeyCollisionException::class.java)
        assertThatThrownBy { continueAgent(key = "key-1", message = "first", revision = 5) }
            .isInstanceOf(IdempotencyKeyCollisionException::class.java)

        assertThat(posted).containsExactly("first")
    }

    // ------------------------------------------------------------------
    // At most one post per pause
    // ------------------------------------------------------------------

    @Test
    fun `two concurrent requests with different keys post exactly once`() {
        val history = CopyOnWriteArrayList(limitHistory())
        stubPause()
        every { adapter.persistedTurnEvents(any()) } answers { history.toList() }
        // AgentOS persists the user message before answering the POST. The pause makes the race window real: without
        // the per-pause lock the second request would read the history before the message was appended and post again.
        every { adapter.postContinuation(caseId, any(), actor) } answers {
            posted += arg<String>(1)
            history += userMessage("user-1")
            Thread.sleep(100)
        }

        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val outcomes = try {
            val futures = listOf("key-a", "key-b").map { key ->
                pool.submit(
                    Callable {
                        start.await()
                        continueAgent(key = key)
                    },
                )
            }
            start.countDown()
            futures.map { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        verify(exactly = 1) { adapter.postContinuation(any(), any(), any()) }
        assertThat(posted).hasSize(1)
        assertThat(outcomes.map { it.status }).containsExactlyInAnyOrder(200, 202)
        val accepted = data(outcomes.single { it.status == 202 })
        assertThat(accepted).containsEntry("status", "accepted").containsEntry("idempotent", false)
        val alreadyContinued = data(outcomes.single { it.status == 200 })
        assertThat(alreadyContinued).containsEntry("status", "already_continued").containsEntry("idempotent", true)
        // Both keys are saved, so a replay of either one is answered without AgentOS.
        assertThat(idempotency.store.keys).containsExactlyInAnyOrder(scopedKey("key-a"), scopedKey("key-b"))
    }

    @Test
    fun `a pause already resumed in the history answers 200 already_continued and posts nothing`() {
        // A user Continue from AgentOS, a Continue of another key, or a Continue that crashed after its post.
        listOf(
            limitHistory() + userMessage("user-1"),
            limitHistory() + status("st-2", "RUNNING"),
        ).forEachIndexed { index, history ->
            stubPause(history)
            val key = "key-$index"

            val result = continueAgent(key = key)

            assertThat(result.status).isEqualTo(200)
            assertThat(data(result)).containsEntry("status", "already_continued")
                .containsEntry("idempotent", true)
                .containsEntry("pauseEventId", pauseId)
            assertThat(idempotency.store).containsKey(scopedKey(key))
        }
        verify(exactly = 0) { adapter.postContinuation(any(), any(), any()) }
        verify(exactly = 0) { results.refresh(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a post that fails after AgentOS persisted the message is not repeated by the retry`() {
        val history = CopyOnWriteArrayList(limitHistory())
        stubPause()
        every { adapter.persistedTurnEvents(any()) } answers { history.toList() }
        every { adapter.postContinuation(caseId, any(), actor) } answers {
            posted += arg<String>(1)
            history += userMessage("user-1")
            throw ResourceAccessException("connection reset after the message was stored")
        }

        val first = failure { continueAgent() }
        assertThat(first.errorCode).isEqualTo(WorkflowErrorCodes.AGENT_CONTINUATION_UNAVAILABLE)
        assertThat(idempotency.store).isEmpty()

        val retry = continueAgent()

        assertThat(retry.status).isEqualTo(200)
        assertThat(data(retry)).containsEntry("status", "already_continued").containsEntry("idempotent", true)
        assertThat(posted).hasSize(1)
        verify(exactly = 1) { adapter.postContinuation(any(), any(), any()) }
    }

    @Test
    fun `a crash between the post and the idempotency save is not repeated by the retry`() {
        val history = CopyOnWriteArrayList(limitHistory())
        stubPause()
        every { adapter.persistedTurnEvents(any()) } answers { history.toList() }
        every { adapter.postContinuation(caseId, any(), actor) } answers {
            posted += arg<String>(1)
            history += userMessage("user-1")
        }
        idempotency.failNextSave = true

        assertThatThrownBy { continueAgent() }.isInstanceOf(IllegalStateException::class.java)
        assertThat(idempotency.store).isEmpty()

        val retry = continueAgent()

        assertThat(retry.status).isEqualTo(200)
        assertThat(data(retry)).containsEntry("status", "already_continued").containsEntry("idempotent", true)
        assertThat(posted).hasSize(1)
        verify(exactly = 1) { adapter.postContinuation(any(), any(), any()) }
    }

    // ------------------------------------------------------------------
    // AgentOS unreachable
    // ------------------------------------------------------------------

    @Test
    fun `an unreachable AgentOS while reading the history is a 503 and nothing is saved`() {
        stubPause()
        every { adapter.persistedTurnEvents(any()) } throws ResourceAccessException("connection refused")

        val error = failure { continueAgent() }

        assertThat(error.errorCode).isEqualTo(WorkflowErrorCodes.AGENT_CONTINUATION_UNAVAILABLE)
        assertThat(error.statusCode).isEqualTo(503)
        assertThat(idempotency.store).isEmpty()
        verify(exactly = 0) { adapter.postContinuation(any(), any(), any()) }
    }

    @Test
    fun `an unreachable AgentOS while posting is a 503 and nothing is saved`() {
        stubPause()
        every { adapter.postContinuation(caseId, any(), actor) } throws ResourceAccessException("connection refused")

        val error = failure { continueAgent() }

        assertThat(error.errorCode).isEqualTo(WorkflowErrorCodes.AGENT_CONTINUATION_UNAVAILABLE)
        assertThat(error.statusCode).isEqualTo(503)
        assertThat(idempotency.store).isEmpty()
    }

    // ------------------------------------------------------------------
    // Refusals
    // ------------------------------------------------------------------

    @Test
    fun `a tool confirmation and a question are both refused with distinct messages`() {
        stubPause(confirmationHistory())
        val confirmation = failure { continueAgent(key = "k-confirmation", pause = "pc-1") }

        stubPause(questionHistory())
        val question = failure { continueAgent(key = "k-question", pause = "q-1") }

        assertThat(confirmation.errorCode).isEqualTo(WorkflowErrorCodes.AGENT_CONTINUATION_NOT_ALLOWED)
        assertThat(confirmation.statusCode).isEqualTo(409)
        assertThat(confirmation.message).isEqualTo("A pending tool confirmation must be reviewed in AgentOS.")
        assertThat(question.errorCode).isEqualTo(WorkflowErrorCodes.AGENT_CONTINUATION_NOT_ALLOWED)
        assertThat(question.statusCode).isEqualTo(409)
        assertThat(question.message).isEqualTo("Answer the agent question instead.")
        assertThat(confirmation.message).isNotEqualTo(question.message)
        verify(exactly = 0) { adapter.postContinuation(any(), any(), any()) }
        verify(exactly = 0) { results.refresh(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a pause ref that is not the active pause is stale`() {
        stubPause()

        val error = failure { continueAgent(pause = "another-pause") }

        assertThat(error.errorCode).isEqualTo(WorkflowErrorCodes.AGENT_CONTINUATION_STALE)
        assertThat(error.statusCode).isEqualTo(409)
        assertThat(error.message).isEqualTo("The agent pause is no longer active.")
        verify(exactly = 0) { adapter.postContinuation(any(), any(), any()) }
    }

    @Test
    fun `an idle agent that is waiting for nothing is stale`() {
        stubPause(listOf(status("st-1", "RUNNING"), agentRunning(), status("idle-1", "IDLE")))

        val error = failure { continueAgent() }

        assertThat(error.errorCode).isEqualTo(WorkflowErrorCodes.AGENT_CONTINUATION_STALE)
        verify(exactly = 0) { adapter.postContinuation(any(), any(), any()) }
    }

    @Test
    fun `a history that cannot be scoped by any captured baseline is stale, fails closed and keeps its reason`() {
        stubPause(history = null)

        val error = failure { continueAgent() }

        assertThat(error.errorCode).isEqualTo(WorkflowErrorCodes.AGENT_CONTINUATION_STALE)
        assertThat(error.statusCode).isEqualTo(409)
        assertThat(error.message).isEqualTo("The agent pause cannot be verified for this attempt.")
        verify(exactly = 0) { adapter.postContinuation(any(), any(), any()) }
    }

    @Test
    fun `an attempt that is not waiting for a human is stale and AgentOS is not called`() {
        listOf(AgentAttemptStatus.RUNNING, AgentAttemptStatus.SUCCEEDED, AgentAttemptStatus.FAILED).forEach { status ->
            stubPause(latest = pausedAttempt(status))

            val error = failure { continueAgent(key = "k-$status") }

            assertThat(error.errorCode).describedAs("attempt $status").isEqualTo(WorkflowErrorCodes.AGENT_CONTINUATION_STALE)
            assertThat(error.statusCode).isEqualTo(409)
        }
        verify(exactly = 0) { adapter.persistedTurnEvents(any()) }
        verify(exactly = 0) { adapter.postContinuation(any(), any(), any()) }
    }

    @Test
    fun `a step without an attempt is a 409 AGENT_ATTEMPT_NOT_FOUND`() {
        stubPause(latest = null)

        val error = failure { continueAgent() }

        assertThat(error.errorCode).isEqualTo(WorkflowErrorCodes.AGENT_ATTEMPT_NOT_FOUND)
        assertThat(error.statusCode).isEqualTo(409)
    }

    @Test
    fun `a wrong expected revision is a revision conflict and nothing is posted`() {
        stubPause()

        val error = failure { continueAgent(revision = 3) }

        assertThat(error.errorCode).isEqualTo(WorkflowErrorCodes.REVISION_CONFLICT)
        assertThat(error.statusCode).isEqualTo(409)
        verify(exactly = 0) { adapter.persistedTurnEvents(any()) }
        verify(exactly = 0) { adapter.postContinuation(any(), any(), any()) }
    }

    @Test
    fun `a blank actor is refused with 401 before anything is read`() {
        stubPause()

        listOf("", "   ").forEach { blank ->
            val error = failure { continueAgent(actorId = blank) }

            assertThat(error.errorCode).isEqualTo(WorkflowErrorCodes.AGENT_ACTOR_REQUIRED)
            assertThat(error.statusCode).isEqualTo(401)
        }
        verify(exactly = 0) { attempts.findLatestForStep(any(), any(), any(), any()) }
        verify(exactly = 0) { adapter.postContinuation(any(), any(), any()) }
    }

    @Test
    fun `a sealed run refuses the continuation`() {
        stubPause(runStatus = "cancelled")

        val error = failure { continueAgent() }

        assertThat(error.errorCode).isEqualTo(WorkflowErrorCodes.WORKFLOW_SEALED)
        verify(exactly = 0) { adapter.postContinuation(any(), any(), any()) }
    }

    // ------------------------------------------------------------------
    // Status mapping of the new error codes
    // ------------------------------------------------------------------

    @Test
    fun `each new error code maps to its documented HTTP status`() {
        val expected = mapOf(
            WorkflowErrorCodes.AGENT_CONTINUATION_STALE to 409,
            WorkflowErrorCodes.AGENT_CONTINUATION_NOT_ALLOWED to 409,
            WorkflowErrorCodes.AGENT_CONTINUATION_UNAVAILABLE to 503,
            WorkflowErrorCodes.AGENT_ATTEMPT_NOT_FOUND to 409,
            WorkflowErrorCodes.AGENT_ACTOR_REQUIRED to 401,
            WorkflowErrorCodes.INVALID_AGENT_CONTINUATION to 400,
        )

        expected.forEach { (code, status) ->
            assertThat(workflowStatusCode(code)).describedAs(code).isEqualTo(status)
            assertThat(workflowException(code).statusCode).describedAs("$code exception").isEqualTo(status)
        }
    }
}
