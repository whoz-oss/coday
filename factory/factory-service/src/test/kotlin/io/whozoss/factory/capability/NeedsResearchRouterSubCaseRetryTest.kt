package io.whozoss.factory.capability

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AgentStepResultCapabilityIdentity
import io.whozoss.factory.agentattempt.domain.AttemptContextEnvelope
import io.whozoss.factory.agentattempt.domain.CanonicalJsonHash
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.IssuedCapability
import io.whozoss.factory.agentattempt.domain.StepQuestionLimits
import io.whozoss.factory.agentattempt.service.AgentStepResultService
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
import tools.jackson.databind.ObjectMapper

class NeedsResearchRouterSubCaseRetryTest {
    private val scope = TenantScope("org", "ws")
    private val attempts = mockk<DurableAgentAttemptService>()
    private val evidence = mockk<WorkflowEvidenceRepository>()
    private val results = mockk<AgentStepResultService>()
    private val router = NeedsResearchRouter(attempts, evidence, results)
    private val step =
        WorkflowStepDefinition(
            "A",
            "Implement",
            WorkflowStepResponsibility(ResponsibilityKind.AGENT, "builder"),
            emptyList(),
        )

    @Test
    fun `entry attempt retries in a fresh child with its own brief capability and trusted evidence`() = assertSubCaseRetry(null)

    @Test
    fun `outcome retry binds the child attempt and trusted evidence to the new execution`() = assertSubCaseRetry("new-execution")

    private fun assertSubCaseRetry(executionId: String?) {
        val brief =
            "Use Factory attemptId 'att-1' and Idempotency-Key 'factory:att-1:result'." +
                if (executionId != null) " Inputs: old-execution" else ""
        val envelope =
            AttemptContextEnvelope(
                organizationId = "org",
                workstreamId = "ws",
                namespaceId = "ns",
                workflowId = "wf",
                stepId = "A",
                attemptNumber = 1,
                agentName = "builder",
                briefHash = CanonicalJsonHash.sha256(brief),
                inputs = if (executionId != null) mapOf("stepExecutionId" to "old-execution") else emptyMap(),
            )
        val predecessor =
            DurableAgentAttempt(
                "att-1",
                "root",
                "ns",
                "wf",
                "A",
                1,
                "builder",
                brief = brief,
                contextEnvelope = envelope.toJson(),
                environmentRef = "env",
                expectedEnvironmentRevision = 2,
                expectedAmendmentSeq = 4L,
                rootCaseId = "root",
                status = AgentAttemptStatus.FAILED,
                failureCode = "CONTEXT_TOO_LARGE",
            )
        val marker = slot<WorkflowEvidenceItem>()
        val identity = slot<AgentStepResultCapabilityIdentity>()
        val registered = slot<DurableAgentAttempt>()
        every { attempts.nextAttemptNumber(scope, "ns", "wf", "A") } returns 2
        every { evidence.append(scope, "ns", "wf", capture(marker)) } answers {
            EvidenceAppendResult.Idempotent(marker.captured.copy(evidenceId = "persisted-marker"))
        }
        every { results.issue(scope, capture(identity), any(), any()) } returns
            IssuedCapability(
                "new-token",
                "2030-01-01T00:00:00Z",
            )
        every {
            attempts.registerSubCaseRetryTransferringOccupancy(
                scope,
                predecessor,
                capture(registered),
                any(),
                any(),
            )
        } answers {
            registered.captured
        }
        val engineerText = "€".repeat(4_000)
        val retry =
            router.retryFailedInSubCase(
                scope,
                "ns",
                "wf",
                step,
                predecessor,
                FailedAttemptSummary("result", "CONTEXT_TOO_LARGE", "Overflow"),
                engineerText,
                "alice",
                executionId,
            )
        val subCase = NeedsResearchRouter.subCaseId("wf", "A", 2)
        val successor = registered.captured
        assertThat(retry).isEqualTo(
            SubCaseRetry(
                CapabilityExecutionService.retryAttemptId("wf", "A", 2),
                subCase,
                "root",
                "root",
            ),
        )
        assertThat(successor.caseId)
            .isEqualTo(subCase)
            .isNotIn("root", CapabilityExecutionService.stableCaseId("wf", "A"))
        assertThat(successor.rootCaseId).isEqualTo("root")
        assertThat(successor.parentCaseId).isEqualTo("root")
        assertThat(successor.environmentRef).isEqualTo("env")
        assertThat(successor.expectedEnvironmentRevision).isEqualTo(2)
        assertThat(successor.expectedAmendmentSeq).isEqualTo(4L)
        assertThat(successor.attemptNumber).isEqualTo(2)
        assertThat(successor.capabilityToken).isEqualTo("new-token")
        assertThat(identity.captured.caseId).isEqualTo(subCase)
        assertThat(successor.brief)
            .contains(
                "## Retry in a new sub-case",
                "same worktree and branch",
                "attemptId '${retry.attemptId}'",
                "factory:${retry.attemptId}:result",
                "Previous result: Overflow",
                "<<<\n$engineerText\n>>>",
            ).doesNotContain("in the same case", "att-1")
        assertThat(AttemptContextEnvelope.fromJson(successor.contextEnvelope!!)).isEqualTo(
            envelope.copy(
                attemptNumber = 2,
                briefHash = CanonicalJsonHash.sha256(successor.brief!!),
                inputs = if (executionId != null) mapOf("stepExecutionId" to executionId) else emptyMap(),
            ),
        )
        assertThat(marker.captured.kind).isEqualTo("sub-case-retry")
        assertThat(marker.captured.source?.get("kind")).isEqualTo("factory-sub-case-retry")
        assertThat(marker.captured.facts)
            .containsEntry("previousCaseId", "root")
            .containsEntry("newCaseId", subCase)
            .containsEntry("previousAttemptId", "att-1")
            .containsEntry("successorAttemptId", retry.attemptId)
        if (executionId != null) {
            assertThat(marker.captured.facts).containsEntry("stepExecutionId", executionId)
            assertThat(successor.brief).contains("Inputs: $executionId").doesNotContain("old-execution")
        } else {
            assertThat(marker.captured.facts).doesNotContainKey("stepExecutionId")
        }
        val context = successor.resumptionContext!!
        val json = ObjectMapper().readTree(context)
        assertThat(json.path("reason").asText()).isEqualTo("SUB_CASE_RETRY")
        assertThat(json.path("retryEvidenceId").asText()).isEqualTo("persisted-marker")
        assertThat(context).doesNotContain("€", "additionalContext")
        assertThat(context.toByteArray().size).isLessThanOrEqualTo(StepQuestionLimits.RESUMPTION_CONTEXT_BYTES)
        verify(exactly = 1) {
            attempts.registerSubCaseRetryTransferringOccupancy(
                scope,
                predecessor,
                successor,
                any(),
                any(),
            )
        }
        verify(exactly = 0) { attempts.registerRetry(any(), any(), any()) }
        verify(exactly = 0) { attempts.registerRetryTransferringOccupancy(any(), any(), any(), any(), any()) }
        verify(exactly = 0) {
            attempts.finalize(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        }
        verify(exactly = 0) { attempts.supersede(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sub-case identity is stable for an attempt and distinct for the next attempt`() {
        val second = NeedsResearchRouter.subCaseId("wf", "A", 2)
        assertThat(second)
            .isEqualTo(NeedsResearchRouter.subCaseId("wf", "A", 2))
            .isNotEqualTo(NeedsResearchRouter.subCaseId("wf", "A", 3))
    }
}
