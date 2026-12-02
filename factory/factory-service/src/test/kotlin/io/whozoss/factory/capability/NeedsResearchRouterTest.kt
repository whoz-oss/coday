package io.whozoss.factory.capability

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.ResponsibilityKind
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import io.whozoss.factory.workflow.domain.WorkflowStepResponsibility
import io.whozoss.factory.workflow.persistence.EvidenceAppendResult
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Pure unit tests of the durable NEEDS_RESEARCH proof preservation ([NeedsResearchRouter.preserveProof]).
 *
 * Factory never spawns an undeclared agent on NEEDS_RESEARCH: the router only persists the append-only
 * `needs-research` evidence that the governed human `resume_research` relies on. No successor attempt is
 * registered and no Searcher step exists.
 */
class NeedsResearchRouterTest {

    private val scope = TenantScope("org", "ws")
    private val namespace = "ns"
    private val workflowId = "wf"
    private val attempts = mockk<DurableAgentAttemptService>()
    private val evidence = mockk<WorkflowEvidenceRepository>()
    private val router = NeedsResearchRouter(attempts, evidence)

    private val step = WorkflowStepDefinition(
        id = "A",
        name = "Implement",
        responsibility = WorkflowStepResponsibility(ResponsibilityKind.AGENT, "architect"),
        dependsOn = emptyList(),
    )

    private val result = CapabilityOutcome.AgentNeedsResearch(
        stepId = "A",
        persona = "architect",
        attemptId = "attempt-1",
        resultId = "result-1",
        summary = "missing upstream contract",
        findings = listOf(mapOf("severity" to "blocking", "code" to "MISSING")),
        artifacts = listOf(mapOf("kind" to "report", "encoding" to "markdown", "content" to "# blocked")),
        claims = mapOf("modifiedFiles" to listOf("libs/a.ts")),
    )

    private fun stubEvidenceAppend(): MutableList<WorkflowEvidenceItem> {
        val captured = mutableListOf<WorkflowEvidenceItem>()
        val slot = slot<WorkflowEvidenceItem>()
        every { evidence.append(scope, namespace, workflowId, capture(slot)) } answers {
            captured.add(slot.captured)
            EvidenceAppendResult.Created(slot.captured)
        }
        return captured
    }

    @Test
    fun `preserves the original proof verbatim and registers neither a Searcher step nor a retry attempt`() {
        val persisted = stubEvidenceAppend()

        val evidenceId = router.preserveProof(scope, namespace, workflowId, step, result)

        assertThat(persisted).hasSize(1)
        val proof = persisted.single()
        assertThat(evidenceId).isEqualTo(proof.evidenceId)
        assertThat(proof.kind).isEqualTo(NeedsResearchRouter.NEEDS_RESEARCH_EVIDENCE_KIND)
        assertThat(proof.outcome).isEqualTo(NeedsResearchRouter.NEEDS_RESEARCH_OUTCOME)
        assertThat(proof.stepId).isEqualTo("A")
        assertThat(proof.idempotencyKey).isEqualTo("needs-research:attempt-1")
        assertThat(proof.source?.get("persona")).isEqualTo("architect")
        assertThat(proof.facts["summary"]).isEqualTo("missing upstream contract")
        assertThat(proof.facts["findings"]).isEqualTo(result.findings)
        assertThat(proof.facts["artifacts"]).isEqualTo(result.artifacts)
        assertThat(proof.facts["claims"]).isEqualTo(result.claims)
        assertThat(proof.facts["resultId"]).isEqualTo("result-1")
        assertThat(proof.facts["attemptId"]).isEqualTo("attempt-1")

        // The mocks are strict: any attempt lookup or registration would have thrown. Be explicit anyway.
        verify(exactly = 0) { attempts.registerRetry(any(), any(), any()) }
        verify(exactly = 0) { attempts.nextAttemptNumber(any(), any(), any(), any()) }
        verify(exactly = 1) { evidence.append(scope, namespace, workflowId, any()) }
    }

    @Test
    fun `an idempotent replay returns the pre-existing evidence id, never the fresh candidate`() {
        val existing = WorkflowEvidenceItem(
            "existing-proof", namespace, workflowId, "A", NeedsResearchRouter.NEEDS_RESEARCH_EVIDENCE_KIND,
            NeedsResearchRouter.NEEDS_RESEARCH_OUTCOME, null, emptyMap(), "needs-research:attempt-1", null,
        )
        every { evidence.append(scope, namespace, workflowId, any()) } returns EvidenceAppendResult.Idempotent(existing)

        val first = router.preserveProof(scope, namespace, workflowId, step, result)
        val second = router.preserveProof(scope, namespace, workflowId, step, result)

        assertThat(first).isEqualTo("existing-proof")
        assertThat(second).isEqualTo("existing-proof")
        verify(exactly = 0) { attempts.registerRetry(any(), any(), any()) }
    }

    @Test
    fun `an evidence collision is surfaced instead of silently replaced`() {
        every { evidence.append(scope, namespace, workflowId, any()) } returns EvidenceAppendResult.Collision("EVIDENCE_COLLISION")

        org.assertj.core.api.Assertions.assertThatThrownBy {
            router.preserveProof(scope, namespace, workflowId, step, result)
        }.isInstanceOf(IllegalStateException::class.java)
    }
}
