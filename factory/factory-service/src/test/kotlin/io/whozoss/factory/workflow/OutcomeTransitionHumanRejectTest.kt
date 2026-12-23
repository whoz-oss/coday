package io.whozoss.factory.workflow

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.agentattempt.service.AgentStepResultService
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.CanonicalHash
import io.whozoss.factory.workflow.domain.HumanInteractionRecord
import io.whozoss.factory.workflow.domain.OutcomeAction
import io.whozoss.factory.workflow.domain.OutcomeTransitions
import io.whozoss.factory.workflow.domain.ResponsibilityKind
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import io.whozoss.factory.workflow.domain.WorkflowStepResponsibility
import io.whozoss.factory.workflow.domain.WorkflowStepStateRecord
import io.whozoss.factory.workflow.persistence.EvidenceAppendResult
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.ProjectionPublishResult
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.OutcomeTransitionService
import io.whozoss.factory.workflow.service.SessionRunSubmissionService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * `fail.return` on a `human` step (#2116): a Reject of the gate sends the work back to the declared step, with the
 * reviewer comment as the correction context. Nothing here names an agent, a language or a Git host.
 */
class OutcomeTransitionHumanRejectTest {
    private val repository = mockk<WorkflowRepository>(relaxed = true)
    private val evidence = mockk<WorkflowEvidenceRepository>(relaxed = true)
    private val interactions = mockk<HumanInteractionRepository>(relaxed = true)
    private val attempts = mockk<DurableAgentAttemptService>(relaxed = true)
    private val results = mockk<AgentStepResultService>(relaxed = true)
    private val submissions = mockk<SessionRunSubmissionService>(relaxed = true)
    private val service = OutcomeTransitionService(repository, evidence, interactions, attempts, results, submissions)
    private val scope = TenantScope("org", "stream")

    private val plan = WorkflowStepDefinition("plan", "Plan", WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Planner"), emptyList())
    private fun gate(transitions: OutcomeTransitions?) = WorkflowStepDefinition(
        "review", "Review", WorkflowStepResponsibility(ResponsibilityKind.HUMAN, "Owner"), listOf("plan"),
        outcomeTransitions = transitions,
    )
    private val returning get() = gate(OutcomeTransitions(fail = OutcomeAction("return", "plan", 2)))
    private fun regionKey() = CanonicalHash.sha256Hex(listOf("plan", "review").sorted().joinToString("\n"))

    private var instance = WorkflowInstanceRecord("ns", "wf", 1, "active", null, emptyMap(), emptyMap())

    private fun reply(actionId: String, text: String? = "Please cover the failure cases.", executionId: String = "exec-review") =
        HumanInteractionRecord(
            "gate-1", "ns", "wf", "review", "checkpoint", "closed", 2,
            mapOf(
                "executionId" to executionId,
                "response" to buildMap<String, Any?> {
                    put("actionId", actionId); put("actorId", "alice"); put("decidedAt", "2026-01-01T10:00:00Z")
                    if (text != null) put("text", text)
                },
            ),
        )

    /** Run where `plan` completed and `review` (the human gate) failed because of a Reject. */
    private fun fixture(gateRecord: HumanInteractionRecord?, counts: Map<String, Int> = emptyMap()) {
        val statuses = mapOf("plan" to "completed", "review" to "failed")
        val executions = statuses.map { (id, status) ->
            mapOf<String, Any?>("executionId" to "exec-$id", "stepId" to id, "executionNumber" to 1, "cycleNumber" to 0, "status" to status)
        }
        instance = WorkflowInstanceRecord("ns", "wf", 1, "active", null,
            mapOf("status" to "running", "definitionVersion" to "1.0.0", "definitionHash" to "hash"),
            mapOf("schemaVersion" to "2", "steps" to statuses.map { (id, status) -> mapOf("id" to id, "status" to status) },
                "stepExecutions" to executions) + if (counts.isEmpty()) emptyMap() else mapOf("correctionCounts" to counts))
        every { repository.findInstance(scope, "ns", "wf") } answers { instance }
        every { repository.findStepStates(scope, "ns", "wf") } returns statuses.map { (id, status) ->
            WorkflowStepStateRecord("ns", "wf", id, 1, status, mapOf("execution" to executions.single { it["stepId"] == id }))
        }
        every { interactions.list(scope, "ns", "wf", false) } returns listOfNotNull(gateRecord)
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns emptyList()
        every { repository.updateInstance(scope, "ns", "wf", any(), any()) } answers { instance = arg(4); true }
        every { repository.publishProjection(any(), any(), any()) } answers { ProjectionPublishResult.Changed(arg(1)) }
        every { evidence.append(any(), any(), any(), any()) } answers { EvidenceAppendResult.Created(arg(3)) }
        every { repository.replaceStepStateIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
    }

    @Test
    fun `a Reject replays the target region with the reviewer comment as correction context`() {
        fixture(reply("reject"))

        assertThat(service.advance(scope, "ns", "wf", listOf(plan, returning), "/repo", null)).isTrue()

        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["cycleNumber"]).isEqualTo(1)
        assertThat(correction["triggeringStepId"]).isEqualTo("review")
        assertThat(correction["returnTargetStepId"]).isEqualTo("plan")
        assertThat(correction["resultId"]).isEqualTo("human:gate-1")
        // The gate is in the replayed region: both steps get a new execution, so the gate reopens on the new version.
        val history = (instance.projection["stepExecutions"] as List<*>).map { it as Map<*, *> }
        assertThat(history).hasSize(4)
        assertThat(history.takeLast(2).map { it["stepId"] }).containsExactlyInAnyOrder("plan", "review")
        assertThat(history.takeLast(2).map { it["status"] }).containsOnly("pending")
        assertThat((instance.projection["correctionCounts"] as Map<*, *>)[regionKey()]).isEqualTo(1)

        val context = instance.projection["correctionContext"] as Map<*, *>
        assertThat(context["summary"]).isEqualTo("Please cover the failure cases.")
        assertThat((context["findings"] as List<*>).single().toString()).contains("HUMAN_REJECTION")
        assertThat((context["claims"] as Map<*, *>)["reviewerId"]).isEqualTo("alice")
        assertThat(context["instruction"] as String)
            .contains("The reviewer rejected your previous output")
            .doesNotContain("branch")
            .doesNotContain("PR")
            .doesNotContain("worktree")
        verify(exactly = 1) { submissions.submit(scope, "ns", "wf", "/repo", match { it.startsWith("outcome-cycle:") }, null) }
    }

    @Test
    fun `the same Reject opens one cycle only`() {
        fixture(reply("reject"))
        val steps = listOf(plan, returning)

        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isTrue()
        // The replay is pending now, so the gate is no longer failed: a second pass has nothing to do.
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isFalse()

        verify(exactly = 1) { submissions.submit(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 1) { evidence.append(scope, "ns", "wf", match { it.kind == "outcome-transition" && it.outcome == "active" }) }
        // The decision key is the interaction id, so a restart that replays the failed state cannot reopen it either.
        assertThat(instance.projection["outcomeDecisions"] as List<*>).containsExactly("human:gate-1")
    }

    @Test
    fun `a Reject without a comment still sends the work back`() {
        fixture(reply("reject", text = null))
        assertThat(service.advance(scope, "ns", "wf", listOf(plan, returning), "/repo", null)).isTrue()
        val context = instance.projection["correctionContext"] as Map<*, *>
        assertThat(context["summary"] as String).contains("without a comment")
    }

    @Test
    fun `an exhausted budget opens the correction decision instead of replaying`() {
        fixture(reply("reject"), counts = mapOf(regionKey() to 2))

        assertThat(service.advance(scope, "ns", "wf", listOf(plan, returning), "/repo", null)).isTrue()

        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["status"]).isEqualTo("waiting_human")
        assertThat(instance.projection["stepExecutions"] as List<*>).hasSize(2)
        verify(exactly = 1) { interactions.insert(scope, match { it.interactionType == "correction_exhausted" && it.stepId == "review" }) }
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `fail block, no fail setting, an approval, a stale gate or an open gate never replay`() {
        val blocked = gate(OutcomeTransitions(fail = OutcomeAction("block")))
        val none = gate(null)
        for (steps in listOf(listOf(plan, blocked), listOf(plan, none))) {
            fixture(reply("reject"))
            assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isFalse()
        }
        // An approval is not a rejection (the step would not even be failed, but the router must still ignore it).
        fixture(reply("approve"))
        assertThat(service.advance(scope, "ns", "wf", listOf(plan, returning), "/repo", null)).isFalse()
        // A reject answered for a previous execution of the gate does not count for the current one.
        fixture(reply("reject", executionId = "exec-old"))
        assertThat(service.advance(scope, "ns", "wf", listOf(plan, returning), "/repo", null)).isFalse()
        // A gate still waiting has no answer yet.
        fixture(reply("reject").copy(status = "waiting"))
        assertThat(service.advance(scope, "ns", "wf", listOf(plan, returning), "/repo", null)).isFalse()
        // No gate at all.
        fixture(null)
        assertThat(service.advance(scope, "ns", "wf", listOf(plan, returning), "/repo", null)).isFalse()

        // Across all the cases above, nothing was ever queued.
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }
}
