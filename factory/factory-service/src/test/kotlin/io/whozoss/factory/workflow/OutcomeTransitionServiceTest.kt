package io.whozoss.factory.workflow

import io.mockk.*
import io.whozoss.factory.agentattempt.domain.*
import io.whozoss.factory.agentattempt.service.AgentStepResultService
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.*
import io.whozoss.factory.workflow.persistence.*
import io.whozoss.factory.workflow.service.*
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class OutcomeTransitionServiceTest {
    private val repository = mockk<WorkflowRepository>(relaxed = true)
    private val evidence = mockk<WorkflowEvidenceRepository>(relaxed = true)
    private val interactions = mockk<HumanInteractionRepository>(relaxed = true)
    private val attempts = mockk<DurableAgentAttemptService>(relaxed = true)
    private val results = mockk<AgentStepResultService>(relaxed = true)
    private val submissions = mockk<SessionRunSubmissionService>(relaxed = true)
    private val service = OutcomeTransitionService(repository, evidence, interactions, attempts, results, submissions)
    private val scope = TenantScope("org", "stream")
    private val step = WorkflowStepDefinition("review", "Review", WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Reviewer"), emptyList(),
        outcomeTransitions = OutcomeTransitions(fail = OutcomeAction("return", "review")))
    private val execution = mapOf("executionId" to "exec", "stepId" to "review", "executionNumber" to 1,
        "cycleNumber" to 0, "status" to "failed", "attemptId" to "attempt")
    private var instance = WorkflowInstanceRecord("ns", "wf", 1, "active", null,
        mapOf("status" to "running", "definitionVersion" to "1.0.0", "definitionHash" to "hash"),
        mapOf("schemaVersion" to "2", "steps" to listOf(mapOf("id" to "review", "status" to "failed")), "stepExecutions" to listOf(execution)))

    private fun fixture(code: String = "FACTORY_STEP_RESULT_FAILED", status: AgentStepResultStatus = AgentStepResultStatus.FAIL) {
        every { repository.findInstance(scope, "ns", "wf") } answers { instance }
        every { repository.findStepStates(scope, "ns", "wf") } returns listOf(WorkflowStepStateRecord("ns", "wf", "review", 1, "failed", mapOf("execution" to execution)))
        val envelope = AttemptContextEnvelope(organizationId = "org", workstreamId = "stream", namespaceId = "ns",
            workflowId = "wf", stepId = "review", attemptNumber = 1, agentName = "Reviewer", briefHash = "brief",
            inputs = mapOf("stepExecutionId" to "exec")).toJson()
        val attempt = DurableAgentAttempt("attempt", "case", "ns", "wf", "review", 1, "Reviewer", status = AgentAttemptStatus.FAILED,
            failureCode = code, contextEnvelope = envelope)
        every { attempts.findLatestForStep(scope, "ns", "wf", "review") } returns attempt
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns listOf(attempt)
        every { results.acceptedResult(scope, "ns", "wf", "review", "attempt") } returns AgentStepResultSubmitted(
            "result-submitted", "result", "attempt", "wf", "review", "ns", "case", "Reviewer", "brief", status,
            "Rejected", emptyList(), AgentStepResultClaim(emptyList()), emptyList(), "2026-01-01T00:00:00Z", "hash")
        every { repository.updateInstance(scope, "ns", "wf", any(), any()) } answers { instance = arg(4); true }
        every { repository.publishProjection(any(), any(), any()) } answers { ProjectionPublishResult.Changed(arg(1)) }
        every { evidence.append(any(), any(), any(), any()) } answers { EvidenceAppendResult.Created(arg(3)) }
    }

    @Test
    fun `accepted finalized FAIL creates exactly one cycle and durable wakeup`() {
        fixture()
        assertThat(service.advance(scope, "ns", "wf", listOf(step), "/repo", null)).isTrue()
        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["cycleNumber"]).isEqualTo(1)
        val history = instance.projection["stepExecutions"] as List<*>
        assertThat(history).hasSize(2)
        assertThat((history.last() as Map<*, *>)["executionId"]).isNotEqualTo("exec")
        // AC1/AC2: the run stays active (ready), the rejected execution keeps its FAIL and attempt, the replay is pending.
        assertThat(instance.instance["status"]).isEqualTo("ready")
        assertThat(instance.projection["status"]).isEqualTo("ready")
        val triggering = history.first() as Map<*, *>
        assertThat(triggering["executionId"]).isEqualTo("exec")
        assertThat(triggering["status"]).isEqualTo("failed")
        assertThat(triggering["attemptId"]).isEqualTo("attempt")
        assertThat((history.last() as Map<*, *>)["status"]).isEqualTo("pending")
        assertThat(service.advance(scope, "ns", "wf", listOf(step), "/repo", null)).isFalse()
        verify(exactly = 1) { submissions.submit(scope, "ns", "wf", "/repo", any(), null) }
    }

    @Test
    fun `technical failures and a NEEDS_RESEARCH result cannot consume fail return budget`() {
        for ((code, status) in listOf("AGENT_INDETERMINATE" to AgentStepResultStatus.FAIL,
            "RUNTIME_CLOSED" to AgentStepResultStatus.FAIL, "FACTORY_STEP_RESULT_FAILED" to AgentStepResultStatus.NEEDS_RESEARCH)) {
            fixture(code, status)
            assertThat(service.advance(scope, "ns", "wf", listOf(step), "/repo", null)).isFalse()
        }
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    // ------------------------------------------------------------------------------------------------
    // needsResearch.return (#1929)
    // ------------------------------------------------------------------------------------------------

    private val design = WorkflowStepDefinition("design", "Design", WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Architect"), emptyList())
    private val researchReturn = OutcomeTransitions(needsResearch = OutcomeAction("return", "design", 2))
    private fun builder(transitions: OutcomeTransitions?) = WorkflowStepDefinition(
        "builder", "Builder", WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Builder"), listOf("design"),
        outcomeTransitions = transitions,
    )
    private val review = WorkflowStepDefinition(
        "review", "Review", WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Reviewer"), listOf("builder"),
    )
    private fun regionKey(vararg ids: String) = CanonicalHash.sha256Hex(ids.toList().sorted().joinToString("\n"))

    /**
     * Outcome-managed run where `builder` ended with an accepted NEEDS_RESEARCH result pinned to its current execution.
     * [statuses] maps every step id to its durable status; [counts] seeds the region correction counters.
     */
    private fun researchFixture(
        statuses: Map<String, String>,
        counts: Map<String, Int> = emptyMap(),
        attemptStatus: AgentAttemptStatus = AgentAttemptStatus.INDETERMINATE,
        failureCode: String = "AGENT_NEEDS_RESEARCH",
        resultStatus: AgentStepResultStatus = AgentStepResultStatus.NEEDS_RESEARCH,
        pinnedExecution: String = "exec-builder",
    ) {
        val executions = statuses.map { (id, status) ->
            buildMap<String, Any?> {
                put("executionId", "exec-$id"); put("stepId", id); put("executionNumber", 1)
                put("cycleNumber", 0); put("status", status)
                if (id == "builder") put("attemptId", "attempt-b")
            }
        }
        instance = WorkflowInstanceRecord("ns", "wf", 1, "active", null,
            mapOf("status" to "running", "definitionVersion" to "1.0.0", "definitionHash" to "hash"),
            mapOf("schemaVersion" to "2", "steps" to statuses.map { (id, status) -> mapOf("id" to id, "status" to status) },
                "stepExecutions" to executions) + if (counts.isEmpty()) emptyMap() else mapOf("correctionCounts" to counts))
        every { repository.findInstance(scope, "ns", "wf") } answers { instance }
        every { repository.findStepStates(scope, "ns", "wf") } returns statuses.map { (id, status) ->
            WorkflowStepStateRecord("ns", "wf", id, 1, status, mapOf("execution" to executions.single { it["stepId"] == id }))
        }
        val envelope = AttemptContextEnvelope(organizationId = "org", workstreamId = "stream", namespaceId = "ns",
            workflowId = "wf", stepId = "builder", attemptNumber = 1, agentName = "Builder", briefHash = "brief",
            inputs = mapOf("stepExecutionId" to pinnedExecution)).toJson()
        val attempt = DurableAgentAttempt("attempt-b", "case", "ns", "wf", "builder", 1, "Builder", status = attemptStatus,
            failureCode = failureCode, contextEnvelope = envelope)
        every { attempts.findLatestForStep(scope, "ns", "wf", "builder") } returns attempt
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns listOf(attempt)
        every { results.acceptedResult(scope, "ns", "wf", "builder", "attempt-b") } returns AgentStepResultSubmitted(
            "result-submitted", "research-result", "attempt-b", "wf", "builder", "ns", "case", "Builder", "brief", resultStatus,
            "The plan misses the persistence contract",
            listOf(AgentStepResultArtifact("report", "markdown", "# questions")),
            AgentStepResultClaim(emptyList()),
            listOf(AgentStepResultFinding("blocking", "PLAN_GAP", "Which store owns the entity?")),
            "2026-01-01T00:00:00Z", "hash")
        every { repository.updateInstance(scope, "ns", "wf", any(), any()) } answers { instance = arg(4); true }
        every { repository.publishProjection(any(), any(), any()) } answers { ProjectionPublishResult.Changed(arg(1)) }
        every { evidence.append(any(), any(), any(), any()) } answers { EvidenceAppendResult.Created(arg(3)) }
    }

    private val researchSteps get() = listOf(design, builder(researchReturn))

    @Test
    fun `accepted NEEDS_RESEARCH with needsResearch return replays the target region with its correction context`() {
        researchFixture(mapOf("design" to "completed", "builder" to "needs_research"))

        assertThat(service.advance(scope, "ns", "wf", researchSteps, "/repo", null)).isTrue()

        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["cycleNumber"]).isEqualTo(1)
        assertThat(correction["status"]).isEqualTo("active")
        assertThat(correction["triggeringStepId"]).isEqualTo("builder")
        assertThat(correction["returnTargetStepId"]).isEqualTo("design")
        assertThat(correction["resultId"]).isEqualTo("research-result")
        assertThat((instance.projection["correctionCounts"] as Map<*, *>)[regionKey("design", "builder")]).isEqualTo(1)

        // The triggering execution keeps the status that triggered the return, then both region steps are replayed.
        val history = instance.projection["stepExecutions"] as List<*>
        assertThat(history).hasSize(4)
        val triggering = history.map { it as Map<*, *> }.single { it["executionId"] == "exec-builder" }
        assertThat(triggering["status"]).isEqualTo("needs_research")
        assertThat(triggering["attemptId"]).isEqualTo("attempt-b")
        val replayed = history.takeLast(2).map { it as Map<*, *> }
        assertThat(replayed.map { it["stepId"] }).containsExactlyInAnyOrder("design", "builder")
        assertThat(replayed.map { it["status"] }).containsOnly("pending")
        assertThat(replayed.map { it["cycleNumber"] }).containsOnly(1)
        assertThat(instance.projection["status"]).isEqualTo("ready")

        val context = instance.projection["correctionContext"] as Map<*, *>
        assertThat(context["rejectedResultId"]).isEqualTo("research-result")
        assertThat(context["rejectedAttemptId"]).isEqualTo("attempt-b")
        assertThat(context["summary"]).isEqualTo("The plan misses the persistence contract")
        assertThat((context["findings"] as List<*>).single().toString()).contains("PLAN_GAP")
        assertThat((context["artifacts"] as List<*>).single().toString()).contains("# questions")
        assertThat(context["instruction"] as String)
            .contains("research questions or plan discrepancies reported by 'builder'")
            .contains("do not initialize a new branch or duplicate the PR")
            .doesNotContain("rejected work")

        // The decision is durable and idempotent: a second pass opens no second cycle and queues no second wakeup.
        assertThat(service.advance(scope, "ns", "wf", researchSteps, "/repo", null)).isFalse()
        verify(exactly = 1) { submissions.submit(scope, "ns", "wf", "/repo", match { it.startsWith("outcome-cycle:") }, null) }
        verify(exactly = 1) { evidence.append(scope, "ns", "wf", match { it.kind == "outcome-transition" && it.outcome == "active" }) }
    }

    @Test
    fun `needsResearch return and fail return share one region budget`() {
        // One cycle was already consumed by a fail.return of the same region: this NEEDS_RESEARCH takes the second and last one.
        researchFixture(mapOf("design" to "completed", "builder" to "needs_research"),
            counts = mapOf(regionKey("design", "builder") to 1))
        assertThat(service.advance(scope, "ns", "wf", researchSteps, "/repo", null)).isTrue()
        assertThat((instance.projection["correction"] as Map<*, *>)["cycleNumber"]).isEqualTo(2)
        assertThat((instance.projection["correctionCounts"] as Map<*, *>)[regionKey("design", "builder")]).isEqualTo(2)
        verify(exactly = 1) { submissions.submit(any(), any(), any(), any(), any(), any()) }

        // The budget is now spent: the next trigger of the region escalates to a human and replays nothing.
        clearMocks(submissions, answers = false, recordedCalls = true)
        researchFixture(mapOf("design" to "completed", "builder" to "needs_research"),
            counts = mapOf(regionKey("design", "builder") to 2))
        assertThat(service.advance(scope, "ns", "wf", researchSteps, "/repo", null)).isTrue()
        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["status"]).isEqualTo("waiting_human")
        assertThat(correction["maxCycles"]).isEqualTo(2)
        assertThat(instance.projection["status"]).isEqualTo("waiting_human")
        assertThat(instance.instance["status"]).isEqualTo("waiting_human")
        assertThat(instance.projection["stepExecutions"] as List<*>).hasSize(2)
        verify(exactly = 1) { interactions.insert(scope, match { it.interactionType == "correction_exhausted" && it.stepId == "builder" }) }
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `another step parked in the replay scope still blocks a needsResearch return`() {
        for (other in listOf("needs_research", "waiting_external", "waiting_human", "running")) {
            researchFixture(mapOf("design" to "completed", "builder" to "needs_research", "review" to other))
            assertThatThrownBy { service.advance(scope, "ns", "wf", researchSteps + review, "/repo", null) }
                .describedAs(other)
                .hasMessageContaining("CORRECTION_SCOPE_ACTIVE")
        }
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `NEEDS_RESEARCH without a needsResearch return parks the step and never replays`() {
        val parked = listOf(
            researchSteps.map { if (it.id == "builder") builder(null) else it },
            researchSteps.map { if (it.id == "builder") builder(OutcomeTransitions(needsResearch = OutcomeAction("block"))) else it },
            // fail.return alone never reacts to NEEDS_RESEARCH.
            researchSteps.map { if (it.id == "builder") builder(OutcomeTransitions(fail = OutcomeAction("return", "design"))) else it },
        )
        for (steps in parked) {
            researchFixture(mapOf("design" to "completed", "builder" to "needs_research"))
            assertThat(service.advance(scope, "ns", "wf", steps, "/repo", null)).isFalse()
        }
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { interactions.insert(any(), any()) }
    }

    @Test
    fun `a NEEDS_RESEARCH that is not the accepted finalized verdict of the current execution never replays`() {
        val notEligible = listOf(
            { researchFixture(mapOf("design" to "completed", "builder" to "needs_research"), failureCode = "AGENT_INDETERMINATE") },
            { researchFixture(mapOf("design" to "completed", "builder" to "needs_research"), attemptStatus = AgentAttemptStatus.FAILED) },
            { researchFixture(mapOf("design" to "completed", "builder" to "needs_research"), resultStatus = AgentStepResultStatus.FAIL) },
            { researchFixture(mapOf("design" to "completed", "builder" to "needs_research"), pinnedExecution = "old-execution") },
        )
        for (arrange in notEligible) {
            arrange()
            assertThat(service.advance(scope, "ns", "wf", researchSteps, "/repo", null)).isFalse()
        }
        // A step that is merely failed never takes the needsResearch route either.
        researchFixture(mapOf("design" to "completed", "builder" to "failed"))
        assertThat(service.advance(scope, "ns", "wf", researchSteps, "/repo", null)).isFalse()
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `two completed correction cycles escalate without creating a third`() {
        fixture()
        instance = instance.copy(projection = instance.projection + mapOf(
            "correction" to mapOf("cycleNumber" to 2, "status" to "active"),
            "correctionCounts" to mapOf(CanonicalHash.sha256Hex("review") to 2)))
        assertThat(service.advance(scope, "ns", "wf", listOf(step), "/repo", null)).isTrue()
        assertThat((instance.projection["correction"] as Map<*, *>)["status"]).isEqualTo("waiting_human")
        assertThat(instance.instance["status"]).isEqualTo("waiting_human")
        verify(exactly = 1) { interactions.insert(scope, match { it.interactionType == "correction_exhausted" }) }
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `exhaustion advertises decisions and effective budget metadata`() {
        fixture()
        val region = CanonicalHash.sha256Hex("review")
        instance = instance.copy(projection = instance.projection + mapOf(
            "correctionCounts" to mapOf(region to 3), "correctionBudgetExtensions" to mapOf(region to 1)))
        assertThat(service.advance(scope, "ns", "wf", listOf(step), "/repo", null)).isTrue()
        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["baseMaxCycles"]).isEqualTo(2)
        assertThat(correction["budgetExtensions"]).isEqualTo(1)
        assertThat(correction["regionKey"]).isEqualTo(region)
        assertThat(correction["maxCycles"]).isEqualTo(3)
        assertThat(correction).containsKey("triggeringResultEvidenceId")
        verify(exactly = 1) { interactions.insert(scope, match {
            val actions = it.payload["actions"] as? List<*>
            actions?.mapNotNull { action -> (action as? Map<*, *>)?.get("id") } ==
                listOf("continue_correction", "stop_correction")
        }) }
    }

    @Test
    fun `continue extends exhausted budget and carries human guidance`() {
        fixture()
        val region = CanonicalHash.sha256Hex("review")
        instance = instance.copy(projection = instance.projection + mapOf(
            "correctionCounts" to mapOf(region to 2), "correction" to mapOf("status" to "waiting_human",
                "cycleId" to "cycle", "cycleNumber" to 2, "maxCycles" to 2, "triggeringStepId" to "review",
                "returnTargetStepId" to "review", "resultId" to "result"),
            "correctionContext" to mapOf("instruction" to "Fix it")))
        every { interactions.update(any(), any(), any(), any(), any(), any()) } returns true
        val interaction = HumanInteractionRecord("i", "ns", "wf", "review", "correction_exhausted", "waiting", 1,
            mapOf("executionId" to "exec", "correction" to mapOf("cycleId" to "cycle")))
        service.decide(scope, "ns", "wf", listOf(step), interaction, OutcomeTransitionService.CorrectionDecision.CONTINUE,
            "focus on X", "alice", "/repo", null)
        assertThat((instance.projection["correctionCounts"] as Map<*, *>)[region]).isEqualTo(3)
        assertThat((instance.projection["correctionBudgetExtensions"] as Map<*, *>)[region]).isEqualTo(1)
        assertThat((instance.projection["correction"] as Map<*, *>)["maxCycles"]).isEqualTo(3)
        val context = instance.projection["correctionContext"] as Map<*, *>
        assertThat((context["humanGuidance"] as Map<*, *>)["text"]).isEqualTo("focus on X")
        assertThat(context["instruction"].toString()).contains("focus on X")
        verify(exactly = 1) { submissions.submit(scope, "ns", "wf", "/repo", "correction-continue:i", null) }
        verify(exactly = 1) { interactions.update(scope, "ns", "wf", "i", 1, match { it.status == "closed" }) }
    }

    @Test
    fun `stopped correction never advances`() {
        fixture()
        instance = instance.copy(projection = instance.projection + ("correction" to mapOf("status" to "stopped")))
        assertThat(service.advance(scope, "ns", "wf", listOf(step), "/repo", null)).isFalse()
        verify(exactly = 0) { interactions.insert(any(), any()) }
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `accepted failure from another execution never starts correction`() {
        fixture()
        val latest = attempts.findLatestForStep(scope, "ns", "wf", "review")!!
        val envelope = AttemptContextEnvelope.fromJson(latest.contextEnvelope!!)
            .copy(inputs = mapOf("stepExecutionId" to "old-execution"))
        every { attempts.findLatestForStep(scope, "ns", "wf", "review") } returns latest.copy(contextEnvelope = envelope.toJson())
        assertThat(service.advance(scope, "ns", "wf", listOf(step), "/repo", null)).isFalse()
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `stale execution cannot publish into replacement generation`() {
        fixture()
        assertThatThrownBy { service.record(scope, "ns", "wf", "review", "old-exec", "completed") }
            .hasMessageContaining("EXECUTION_GENERATION_FENCED")
        verify(exactly = 0) { repository.updateInstance(any(), any(), any(), any(), any()) }
    }
}
