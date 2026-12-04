package io.whozoss.factory.workflow

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.*
import io.whozoss.factory.agentattempt.domain.IdempotencyKeyCollisionException
import io.whozoss.factory.agentattempt.persistence.IdempotencyRecord
import io.whozoss.factory.agentattempt.persistence.IdempotencyRepository
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.*
import io.whozoss.factory.workflow.persistence.*
import io.whozoss.factory.workflow.service.OutcomeTransitionService
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class WorkflowCorrectionDecisionTest {
    private val scope = TenantScope("org", "stream")
    private val repository = mockk<WorkflowRepository>(relaxed = true)
    private val evidence = mockk<WorkflowEvidenceRepository>(relaxed = true)
    private val interactions = mockk<HumanInteractionRepository>(relaxed = true)
    private val router = mockk<OutcomeTransitionService>(relaxed = true)
    private val idempotency = object : IdempotencyRepository {
        val records = mutableMapOf<String, IdempotencyRecord>()
        override fun find(scope: TenantScope, idempotencyKey: String) = records[idempotencyKey]
        override fun save(scope: TenantScope, idempotencyKey: String, requestHash: String, responsePayload: String) {
            records[idempotencyKey] = IdempotencyRecord(requestHash, responsePayload, "completed")
        }
    }
    private val service = WorkflowService(repository, evidence, interactions, mockk<WorkflowSseHub>(relaxed = true),
        idempotencyRepository = idempotency, objectMapper = jacksonObjectMapper(), outcomeTransitionService = router)
    private val correction = mapOf("cycleId" to "cycle", "status" to "waiting_human", "cycleNumber" to 2,
        "maxCycles" to 2, "triggeringStepId" to "review", "returnTargetStepId" to "review")
    private val instance = WorkflowInstanceRecord("ns", "wf", 7, "active", null,
        mapOf("workflowType" to "type", "definitionVersion" to "1", "definitionHash" to "hash", "status" to "waiting_human"),
        mapOf("schemaVersion" to "2", "status" to "waiting_human", "steps" to emptyList<Any>(),
            "stepExecutions" to emptyList<Any>(), "correction" to correction))
    private val interaction = HumanInteractionRecord("i", "ns", "wf", "review", "correction_exhausted", "waiting", 1,
        mapOf("correction" to correction, "executionId" to "exec"))

    private fun setup() {
        every { repository.findInstance(scope, "ns", "wf") } returns instance
        every { repository.findDefinition(scope, "type", "1") } returns WorkflowDefinitionRecord("type", "1", "hash",
            mapOf("steps" to listOf(mapOf("id" to "review", "name" to "Review", "responsibility" to mapOf("kind" to "agent", "name" to "Reviewer")))))
        every { interactions.find(scope, "ns", "wf", "i") } returns interaction
        every { router.decide(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            OutcomeTransitionService.CorrectionDecisionOutcome(OutcomeTransitionService.CorrectionDecision.STOP, "evidence", "failed", 8, null)
    }

    @Test
    fun `stop is idempotent and a changed request collides`() {
        setup()
        val first = service.decideCorrection(scope, "ns", "wf", "i", 7, "stop_correction", null, "alice", "key")
        val replay = service.decideCorrection(scope, "ns", "wf", "i", 7, "stop_correction", null, "alice", "key")
        assertThat(first.status).isEqualTo(200)
        assertThat((replay.data as Map<*, *>)["idempotent"]).isEqualTo(true)
        verify(exactly = 1) { router.decide(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        assertThatThrownBy { service.decideCorrection(scope, "ns", "wf", "i", 7, "recheck_ci", null, "alice", "key") }
            .isInstanceOf(IdempotencyKeyCollisionException::class.java)
    }

    @Test
    fun `stale revision and invalid guidance do not write`() {
        setup()
        assertThatThrownBy { service.decideCorrection(scope, "ns", "wf", "i", 6, "stop_correction", null, "alice", "a") }
            .isInstanceOf(WorkflowException::class.java)
        assertThatThrownBy { service.decideCorrection(scope, "ns", "wf", "i", 7, "stop_correction", "not allowed", "alice", "b") }
            .isInstanceOf(WorkflowException::class.java)
        assertThat(idempotency.records).isEmpty()
        verify(exactly = 0) { router.decide(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }
}
