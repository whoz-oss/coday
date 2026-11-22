package io.whozoss.factory.agentattempt

import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.agentattempt.service.DrainReport
import io.whozoss.factory.agentattempt.service.OutboxDrainService
import io.whozoss.factory.agentattempt.service.OutboxDrainWorker
import io.whozoss.factory.agentattempt.service.OutboxEvent
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.workflow.service.SessionRunResult
import io.whozoss.factory.workflow.service.SessionRunService
import java.nio.file.Path
import org.junit.jupiter.api.Test

/**
 * Pure unit tests (no Spring, no database) of [OutboxDrainWorker].
 *
 * The drain is mocked so the tests focus on the continuation contract: a
 * `result_submitted` event is mapped to a scoped [SessionRunService.runSession]
 * call, while every other event type is ignored.
 */
class OutboxDrainWorkerTest {

    private val drainService = mockk<OutboxDrainService>()
    private val sessionRunService = mockk<SessionRunService>()
    private val proxy = mockk<AgentOsProxyClient>()
    private val worker = OutboxDrainWorker(drainService, sessionRunService, proxy, ObjectMapper())

    private fun stubDrain(vararg events: OutboxEvent) {
        val queued = mutableListOf<OutboxEvent>()
        every { drainService.enqueueContinuation(any(), any(), any(), any()) } answers {
            val source = secondArg<OutboxEvent>()
            queued.add(source.copy(eventType = "session_continuation", payload = thirdArg()))
            Unit
        }
        every { drainService.dueContinuations(any(), any(), any()) } answers { queued.toList() }
        every { drainService.claimContinuation(any(), any(), any()) } answers {
            queued.firstOrNull { it.id == secondArg<String>() }?.copy(claimToken = "owner")
        }
        every { drainService.completeContinuation(any(), any(), any(), any()) } returns Unit
        every { drainService.deferContinuation(any(), any(), any(), any(), any()) } returns Unit
        every { drainService.submissionContext(any(), any(), any(), any()) } returns null
        every { drainService.releaseContinuation(any(), any(), any()) } returns Unit
        every { drainService.pendingOrganizations() } returns listOf("org-1")
        every { drainService.drainPending(any(), any(), any(), any()) } answers {
            @Suppress("UNCHECKED_CAST")
            val handler = invocation.args[3] as (OutboxEvent) -> Unit
            events.forEach(handler)
            DrainReport(dispatched = events.size, failed = 0)
        }
    }

    private fun stubRunSession() {
        every { sessionRunService.runSession(any(), any(), any(), any(), any()) } returns
            SessionRunResult("ns-1", "wf-1", "completed", emptyList())
    }

    @Test
    fun `a result_submitted event triggers a scoped sequencer continuation`() {
        stubDrain(
            OutboxEvent(
                id = "evt-1",
                eventType = "result_submitted",
                payload = """{"attemptId":"attempt-1","namespaceId":"ns-1","workflowId":"wf-1","stepId":"s1"}""",
                attempts = 0,
                workstreamId = "ws-1",
            ),
        )
        stubRunSession()
        every { proxy.resolveRepoRoot("ns-1", null) } returns "/repo"

        worker.drain()

        verify(exactly = 1) {
            sessionRunService.runSession(TenantScope("org-1", "ws-1"), "ns-1", "wf-1", Path.of("/repo"), null)
        }
    }

    @Test
    fun `the repository root of a continuation is resolved as the run owner, never anonymously`() {
        val repository = mockk<io.whozoss.factory.workflow.persistence.WorkflowRepository>()
        val ownedWorker = OutboxDrainWorker(drainService, sessionRunService, proxy, ObjectMapper(), workflowRepository = repository)
        stubDrain(
            OutboxEvent(
                id = "evt-5",
                eventType = "result_submitted",
                payload = """{"namespaceId":"ns-1","workflowId":"wf-1"}""",
                attempts = 0,
                workstreamId = "ws-1",
            ),
        )
        stubRunSession()
        every { repository.findInstance(TenantScope("org-1", "ws-1"), "ns-1", "wf-1") } returns
            io.whozoss.factory.workflow.domain.WorkflowInstanceRecord(
                namespaceId = "ns-1", workflowId = "wf-1", revision = 1, status = "active", creationCommandHash = "h",
                instance = emptyMap(), projection = emptyMap(), ownerExternalUserId = "owner-1",
            )
        every { proxy.resolveRepoRoot("ns-1", "owner-1") } returns "/repo"

        ownedWorker.drain()

        verify(exactly = 1) { proxy.resolveRepoRoot("ns-1", "owner-1") }
        verify(exactly = 0) { proxy.resolveRepoRoot("ns-1", null) }
    }

    @Test
    fun `a non-result event never triggers a continuation`() {
        stubDrain(OutboxEvent(id = "evt-2", eventType = "other", payload = "{}", attempts = 0, workstreamId = "ws-1"))

        worker.drain()

        verify(exactly = 0) { sessionRunService.runSession(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a continuation without continuation coordinates is ignored`() {
        stubDrain(
            OutboxEvent(
                id = "evt-3",
                eventType = "result_submitted",
                payload = """{"attemptId":"attempt-1"}""",
                attempts = 0,
                workstreamId = "ws-1",
            ),
        )

        worker.drain()

        verify(exactly = 0) { sessionRunService.runSession(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `wrapped interruption retains continuation for restart and stops the drain`() {
        stubDrain(OutboxEvent("interrupted", "session_run_requested",
            """{"namespaceId":"ns-1","workflowId":"wf-1","repoRoot":"/repo"}""", 0, "ws-1"))
        every { sessionRunService.runSession(any(), any(), any(), any(), any()) } throws
            RuntimeException("HTTP interrupted", InterruptedException("shutdown"))
        try {
            worker.drain()
            org.assertj.core.api.Assertions.assertThat(Thread.currentThread().isInterrupted).isTrue()
            verify(exactly = 1) { drainService.releaseContinuation("org-1", "interrupted", "owner") }
            verify(exactly = 0) { drainService.completeContinuation(any(), any(), any(), any()) }
            verify(exactly = 0) { drainService.deferContinuation(any(), any(), any(), any(), any()) }
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `a failing continuation never breaks the worker`() {
        stubDrain(
            OutboxEvent(
                id = "evt-4",
                eventType = "result_submitted",
                payload = """{"namespaceId":"ns-1","workflowId":"wf-1"}""",
                attempts = 0,
                workstreamId = "ws-1",
            ),
        )
        every { proxy.resolveRepoRoot("ns-1", null) } returns "/repo"
        every { sessionRunService.runSession(any(), any(), any(), any(), any()) } throws IllegalStateException("boom")

        worker.drain()

        verify(exactly = 1) { sessionRunService.runSession(any(), any(), any(), any(), any()) }
    }
}
