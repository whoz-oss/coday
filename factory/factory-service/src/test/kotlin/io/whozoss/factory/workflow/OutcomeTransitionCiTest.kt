package io.whozoss.factory.workflow

import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.agentattempt.service.AgentStepResultService
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.*
import io.whozoss.factory.workflow.persistence.*
import io.whozoss.factory.workflow.service.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The `github-pr-checks` code step returns to its target only for a REAL red CI verdict of its current execution. */
class OutcomeTransitionCiTest {
    private val repository = mockk<WorkflowRepository>(relaxed = true)
    private val evidence = mockk<WorkflowEvidenceRepository>(relaxed = true)
    private val interactions = mockk<HumanInteractionRepository>(relaxed = true)
    private val attempts = mockk<DurableAgentAttemptService>(relaxed = true)
    private val results = mockk<AgentStepResultService>(relaxed = true)
    private val submissions = mockk<SessionRunSubmissionService>(relaxed = true)
    private val service = OutcomeTransitionService(repository, evidence, interactions, attempts, results, submissions)
    private val scope = TenantScope("org", "stream")

    private val design = WorkflowStepDefinition("design", "Design", WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Architect"), emptyList())
    private val ci = WorkflowStepDefinition(
        "ci", "CI", WorkflowStepResponsibility(ResponsibilityKind.CODE, "github-pr-checks"), listOf("design"),
        outcomeTransitions = OutcomeTransitions(fail = OutcomeAction("return", "design")),
    )
    private val steps = listOf(design, ci)

    private fun execution(step: String, id: String, status: String) = mapOf(
        "executionId" to id, "stepId" to step, "executionNumber" to 1, "cycleNumber" to 0, "status" to status,
    )

    private var instance = WorkflowInstanceRecord(
        "ns", "wf", 1, "active", null,
        mapOf("status" to "running", "definitionVersion" to "1.0.0", "definitionHash" to "hash"),
        mapOf(
            "schemaVersion" to "2",
            "steps" to listOf(mapOf("id" to "design", "status" to "completed"), mapOf("id" to "ci", "status" to "failed")),
            "stepExecutions" to listOf(execution("design", "exec-design", "completed"), execution("ci", "exec-ci", "failed")),
        ),
    )

    private val checkFailure = mapOf("name" to "validate-jvm", "conclusion" to "failure", "url" to "https://ci/1", "summary" to "2 tests failed", "logExcerpt" to "FAILED SomeTest")

    private val conflictFacts = mapOf(
        "repository" to "acme/widgets", "prNumber" to 7, "prUrl" to "https://github.com/acme/widgets/pull/7",
        "baseRef" to "main", "baseSha" to "1111111122222222", "headRef" to "feat/x", "headSha" to "abcdef0123456789",
        "mergeableState" to "dirty",
    )

    private fun ciEvidence(
        outcome: String = "fail",
        verdict: String = "failed",
        executionId: String = "exec-ci",
        failedChecks: List<Map<String, Any?>> = listOf(checkFailure),
        extra: Map<String, Any?> = emptyMap(),
    ) = WorkflowEvidenceItem(
        "ev-ci", "ns", "wf", "ci", "ci-checks", outcome, mapOf("kind" to "factory-ci-checks"),
        mapOf(
            "stepId" to "ci", "executionId" to executionId, "verdict" to verdict, "prNumber" to 7, "headSha" to "abcdef0123456789",
            "failedChecks" to failedChecks,
        ) + extra,
        null, null,
    )

    private fun fixture(vararg items: WorkflowEvidenceItem) {
        every { repository.findInstance(scope, "ns", "wf") } answers { instance }
        every { repository.findStepStates(scope, "ns", "wf") } returns listOf(
            WorkflowStepStateRecord("ns", "wf", "design", 1, "completed", mapOf("execution" to execution("design", "exec-design", "completed"))),
            WorkflowStepStateRecord("ns", "wf", "ci", 1, "failed", mapOf("execution" to execution("ci", "exec-ci", "failed"))),
        )
        every { evidence.list(any(), any(), any(), any()) } returns items.toList()
        every { evidence.list(any(), any(), any()) } returns items.toList()
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns emptyList()
        every { repository.updateInstance(scope, "ns", "wf", any(), any()) } answers { instance = arg(4); true }
        every { repository.publishProjection(any(), any(), any()) } answers { ProjectionPublishResult.Changed(arg(1)) }
        every { evidence.append(any(), any(), any(), any()) } answers { EvidenceAppendResult.Created(arg(3)) }
        every { repository.replaceStepStateIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
    }

    @Test
    fun `a red CI verdict of the current execution creates one cycle with the failed checks and logs`() {
        fixture(ciEvidence())
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isTrue()

        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["cycleNumber"]).isEqualTo(1)
        assertThat(correction["returnTargetStepId"]).isEqualTo("design")
        assertThat(correction["resultId"]).isEqualTo("ci:ev-ci")
        val context = instance.projection["correctionContext"] as Map<*, *>
        assertThat(context["summary"].toString()).contains("PR #7", "validate-jvm")
        assertThat((context["findings"] as List<*>).single().toString()).contains("CI_CHECK_FAILED")
        val artifact = (context["artifacts"] as List<*>).single() as Map<*, *>
        assertThat(artifact["kind"]).isEqualTo("ci-failure-logs")
        assertThat(artifact["encoding"]).isEqualTo("markdown")
        assertThat(artifact["content"].toString()).contains("FAILED SomeTest", "https://ci/1")
        assertThat(context["instruction"].toString()).contains("CI of the pull request failed")
        // The target and the CI step are replayed as brand-new executions.
        assertThat((instance.projection["stepExecutions"] as List<*>)).hasSize(4)
        verify(exactly = 1) { submissions.submit(scope, "ns", "wf", "/repo", any(), null) }
        // Replay of the same advance never opens a second cycle for the same verdict.
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isFalse()
    }

    @Test
    fun `a confirmed merge conflict of the current execution creates one cycle with the references to merge the base branch`() {
        fixture(ciEvidence(failedChecks = emptyList(), extra = mapOf("failureReasons" to listOf("merge_conflict"), "conflict" to conflictFacts)))
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isTrue()

        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["cycleNumber"]).isEqualTo(1)
        assertThat(correction["returnTargetStepId"]).isEqualTo("design")
        assertThat(correction["resultId"]).isEqualTo("ci:ev-ci")
        val context = instance.projection["correctionContext"] as Map<*, *>
        assertThat(context["summary"].toString()).isEqualTo("Merge conflict on PR #7 with main")
        val finding = (context["findings"] as List<*>).single().toString()
        assertThat(finding).contains("PR_MERGE_CONFLICT", "feat/x@abcdef01", "main@11111111")
        val artifact = (context["artifacts"] as List<*>).single() as Map<*, *>
        assertThat(artifact["kind"]).isEqualTo("pr-merge-conflict")
        assertThat(artifact["encoding"]).isEqualTo("markdown")
        assertThat(artifact["content"].toString()).contains(
            "acme/widgets", "https://github.com/acme/widgets/pull/7", "feat/x", "abcdef0123456789", "main", "1111111122222222", "dirty",
            "Merge `origin/main` into `feat/x`",
        )
        assertThat(context["instruction"].toString())
            .contains("merge the base branch into the pull request branch", "no force push")
            .doesNotContain("CI of the pull request failed")
        verify(exactly = 1) { submissions.submit(scope, "ns", "wf", "/repo", any(), null) }
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isFalse()
    }

    @Test
    fun `a conflict together with a red CI hands both diagnoses to the architect`() {
        fixture(ciEvidence(extra = mapOf("failureReasons" to listOf("merge_conflict", "ci_failed"), "conflict" to conflictFacts)))
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isTrue()

        val context = instance.projection["correctionContext"] as Map<*, *>
        assertThat(context["summary"].toString()).contains("Merge conflict on PR #7 with main", "CI failed: validate-jvm")
        assertThat((context["findings"] as List<*>).map { it.toString() }).anyMatch { it.contains("PR_MERGE_CONFLICT") }
            .anyMatch { it.contains("CI_CHECK_FAILED") }
        assertThat((context["artifacts"] as List<*>).map { (it as Map<*, *>)["kind"] }).containsExactly("pr-merge-conflict", "ci-failure-logs")
        assertThat(context["instruction"].toString()).contains("CI of the pull request failed", "merge the base branch")
    }

    @Test
    fun `legacy CI evidence without failureReasons keeps the red CI behaviour`() {
        fixture(ciEvidence())
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isTrue()
        val context = instance.projection["correctionContext"] as Map<*, *>
        assertThat((context["artifacts"] as List<*>).single().toString()).contains("ci-failure-logs")
        assertThat(context["instruction"].toString()).doesNotContain("conflicts with its base branch")
    }

    @Test
    fun `a conflict verdict of an older execution or an approval wait never returns`() {
        fixture(ciEvidence(executionId = "exec-ci-previous", failedChecks = emptyList(), extra = mapOf("failureReasons" to listOf("merge_conflict"), "conflict" to conflictFacts)))
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isFalse()
        fixture(ciEvidence(outcome = "pending", verdict = "pending", failedChecks = emptyList(), extra = mapOf("category" to "approval_required", "reason" to "PR_APPROVAL_REQUIRED")))
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isFalse()
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an exhausted budget with a merge conflict waits for a human instead of returning`() {
        fixture(ciEvidence(failedChecks = emptyList(), extra = mapOf("failureReasons" to listOf("merge_conflict"), "conflict" to conflictFacts)))
        val region = CanonicalHash.sha256Hex(listOf("ci", "design").sorted().joinToString("\n"))
        instance = instance.copy(projection = instance.projection + ("correctionCounts" to mapOf(region to 2)))
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isTrue()
        assertThat((instance.projection["correction"] as Map<*, *>)["status"]).isEqualTo("waiting_human")
        verify(exactly = 1) { interactions.insert(scope, any()) }
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an exhausted budget waits for a human instead of returning`() {
        fixture(ciEvidence())
        val region = CanonicalHash.sha256Hex(listOf("ci", "design").sorted().joinToString("\n"))
        instance = instance.copy(projection = instance.projection + ("correctionCounts" to mapOf(region to 2)))
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isTrue()
        assertThat((instance.projection["correction"] as Map<*, *>)["status"]).isEqualTo("waiting_human")
        val inserted = io.mockk.slot<HumanInteractionRecord>()
        verify(exactly = 1) { interactions.insert(scope, capture(inserted)) }
        assertThat(inserted.captured.interactionType).isEqualTo("correction_exhausted")
        val actionIds = (inserted.captured.payload["actions"] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.get("id") as? String }
        assertThat(actionIds).contains("recheck_ci")
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a timeout or a refusal leaves no CI verdict and never returns`() {
        // POLL_TIMEOUT_EXCEEDED and every refusal (no token, draft PR, no PR, 401) record no failed ci-checks verdict.
        fixture()
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isFalse()
        // A still-pending observation is not a verdict either.
        fixture(ciEvidence(outcome = "pending", verdict = "pending"))
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isFalse()
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a red verdict of an older execution never triggers the current one`() {
        fixture(ciEvidence(executionId = "exec-ci-previous"))
        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isFalse()
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a polling step in the correction scope blocks the replay`() {
        fixture(ciEvidence())
        every { repository.findStepStates(scope, "ns", "wf") } returns listOf(
            WorkflowStepStateRecord("ns", "wf", "design", 1, "waiting_external", mapOf("execution" to execution("design", "exec-design", "waiting_external"))),
            WorkflowStepStateRecord("ns", "wf", "ci", 1, "failed", mapOf("execution" to execution("ci", "exec-ci", "failed"))),
        )
        org.assertj.core.api.Assertions.assertThatThrownBy { service.advance(scope, "ns", "wf", steps, "/repo", null) }
            .hasMessageContaining("CORRECTION_SCOPE_ACTIVE")
    }

    // ------------------------------------------------------------------------------------------------
    // Recheck CI decision (WZ-36558)
    // ------------------------------------------------------------------------------------------------

    private val region = CanonicalHash.sha256Hex(listOf("ci", "design").sorted().joinToString("\n"))

    /** CI exhausted: two cycles consumed, the correction waits for a human. */
    private fun seedExhaustedCi(): HumanInteractionRecord {
        fixture(ciEvidence())
        val correction = mapOf(
            "status" to "waiting_human", "cycleId" to "cycle", "cycleNumber" to 2, "maxCycles" to 2, "baseMaxCycles" to 2,
            "triggeringStepId" to "ci", "returnTargetStepId" to "design", "resultId" to "ci:ev-ci",
            "triggeringResultEvidenceId" to "ev-ci", "triggeringCompletedAt" to "2026-01-01T00:00:00Z",
        )
        instance = instance.copy(
            projection = instance.projection + mapOf(
                "correctionCounts" to mapOf(region to 2),
                "correction" to correction,
                "correctionContext" to mapOf("instruction" to "Fix it"),
                "steps" to listOf(
                    mapOf("id" to "design", "status" to "completed"),
                    mapOf("id" to "ci", "status" to "failed", "poll" to mapOf("executionId" to "exec-ci"), "startedAt" to "x"),
                ),
            ),
        )
        every { interactions.update(any(), any(), any(), any(), any(), any()) } returns true
        return HumanInteractionRecord(
            "i", "ns", "wf", "ci", "correction_exhausted", "waiting", 1,
            mapOf("executionId" to "exec-ci", "correction" to mapOf("cycleId" to "cycle")),
        )
    }

    private fun recheck(interaction: HumanInteractionRecord) = service.decide(
        scope, "ns", "wf", steps, interaction, instance.revision,
        OutcomeTransitionService.CorrectionDecision.RECHECK_CI, "", "alice", "/repo", null,
    )

    @Test
    fun `recheck CI allocates one new CI execution only, restarts its polling window and consumes no cycle`() {
        val interaction = seedExhaustedCi()
        val outcome = recheck(interaction)

        val history = (instance.projection["stepExecutions"] as List<*>).map { it as Map<*, *> }
        assertThat(history).hasSize(3)
        // design is untouched: still its single completed execution.
        assertThat(history.filter { it["stepId"] == "design" }).hasSize(1)
        assertThat(history.single { it["stepId"] == "design" }["status"]).isEqualTo("completed")
        val ciHistory = history.filter { it["stepId"] == "ci" }
        assertThat(ciHistory).hasSize(2)
        assertThat(ciHistory.first()["status"]).isEqualTo("failed")
        assertThat(ciHistory.last()["status"]).isEqualTo("pending")
        assertThat(ciHistory.last()["triggeringExecutionId"]).isEqualTo("exec-ci")

        // The CI step state is READY with the new execution and WITHOUT any poll.
        val upserted = io.mockk.slot<WorkflowStepStateRecord>()
        verify(exactly = 1) { repository.upsertStepState(scope, capture(upserted)) }
        assertThat(upserted.captured.stepId).isEqualTo("ci")
        assertThat(upserted.captured.status).isEqualTo("ready")
        assertThat(upserted.captured.payload.keys).isEqualTo(setOf("execution"))
        assertThat((upserted.captured.payload["execution"] as Map<*, *>)["executionId"]).isEqualTo(ciHistory.last()["executionId"])
        verify(exactly = 0) { repository.replaceStepStateIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any()) }

        // Counters are untouched, only ciRechecks moves, and the run is ready again.
        assertThat((instance.projection["correctionCounts"] as Map<*, *>)[region]).isEqualTo(2)
        assertThat(instance.projection).doesNotContainKey("correctionBudgetExtensions")
        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["status"]).isEqualTo("active")
        assertThat(correction["ciRechecks"]).isEqualTo(1)
        assertThat(correction["maxCycles"]).isEqualTo(2)
        assertThat(instance.projection["status"]).isEqualTo("ready")
        val projectedCi = (instance.projection["steps"] as List<*>).map { it as Map<*, *> }.single { it["id"] == "ci" }
        assertThat(projectedCi["status"]).isEqualTo("ready")
        assertThat(projectedCi.containsKey("poll")).isFalse()
        assertThat(projectedCi.containsKey("startedAt")).isFalse()
        assertThat(projectedCi["executionId"]).isEqualTo(ciHistory.last()["executionId"])

        assertThat(outcome.submission).isNotNull()
        verify(exactly = 1) { submissions.submit(scope, "ns", "wf", "/repo", "correction-recheck-ci:i", null) }
        verify(exactly = 1) { evidence.append(scope, "ns", "wf", match { it.kind == "correction-ci-recheck" }) }
    }

    @Test
    fun `a new red CI verdict of the rechecked execution exhausts the budget again`() {
        val interaction = seedExhaustedCi()
        recheck(interaction)
        val newCi = (instance.projection["stepExecutions"] as List<*>).map { it as Map<*, *> }.last { it["stepId"] == "ci" }
        val newExecutionId = newCi["executionId"] as String
        val failedAgain = newCi + mapOf("status" to "failed")
        every { repository.findStepStates(scope, "ns", "wf") } returns listOf(
            WorkflowStepStateRecord("ns", "wf", "design", 1, "completed", mapOf("execution" to execution("design", "exec-design", "completed"))),
            WorkflowStepStateRecord("ns", "wf", "ci", 3, "failed", mapOf("execution" to failedAgain)),
        )
        val redAgain = ciEvidence(executionId = newExecutionId).copy(evidenceId = "ev-ci-2")
        every { evidence.list(any(), any(), any(), any()) } returns listOf(redAgain)
        every { evidence.list(any(), any(), any()) } returns listOf(redAgain)
        clearMocks(submissions, interactions, answers = false, recordedCalls = true)

        assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isTrue()

        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["status"]).isEqualTo("waiting_human")
        assertThat(correction["resultId"]).isEqualTo("ci:ev-ci-2")
        assertThat(instance.projection["status"]).isEqualTo("waiting_human")
        val insertedAgain = io.mockk.slot<HumanInteractionRecord>()
        verify(exactly = 1) { interactions.insert(scope, capture(insertedAgain)) }
        assertThat(insertedAgain.captured.interactionType).isEqualTo("correction_exhausted")
        val actionIds = (insertedAgain.captured.payload["actions"] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.get("id") as? String }
        assertThat(actionIds).contains("recheck_ci")
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }
}
