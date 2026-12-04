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
        every { repository.replaceStepStateIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { repository.blockStepIfUnchanged(any(), any(), any(), any(), any(), any(), any()) } returns true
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
        every { repository.replaceStepStateIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { repository.blockStepIfUnchanged(any(), any(), any(), any(), any(), any(), any()) } returns true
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
        assertThat(correction.containsKey("triggeringResultEvidenceId")).isTrue()
        val inserted = slot<HumanInteractionRecord>()
        verify(exactly = 1) { interactions.insert(scope, capture(inserted)) }
        val actionIds = (inserted.captured.payload["actions"] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.get("id") }
        assertThat(actionIds).isEqualTo(listOf("continue_correction", "stop_correction"))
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
        service.decide(scope, "ns", "wf", listOf(step), interaction, instance.revision,
            OutcomeTransitionService.CorrectionDecision.CONTINUE, "focus on X", "alice", "/repo", null)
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

    // ------------------------------------------------------------------------------------------------
    // Human decision on an exhausted correction budget (WZ-36558)
    // ------------------------------------------------------------------------------------------------

    private val continueDecision = OutcomeTransitionService.CorrectionDecision.CONTINUE
    private val stopDecision = OutcomeTransitionService.CorrectionDecision.STOP
    private val recheckDecision = OutcomeTransitionService.CorrectionDecision.RECHECK_CI
    private val reviewRegion get() = CanonicalHash.sha256Hex("review")

    private fun exhaustedCorrection(target: String = "review") = mapOf(
        "status" to "waiting_human", "cycleId" to "cycle", "cycleNumber" to 2, "maxCycles" to 2,
        "triggeringStepId" to "review", "returnTargetStepId" to target, "resultId" to "result",
    )

    private fun exhaustedInteraction(
        status: String = "waiting",
        cycleId: String = "cycle",
        executionId: String = "exec",
    ) = HumanInteractionRecord(
        "i", "ns", "wf", "review", "correction_exhausted", status, 1,
        mapOf("executionId" to executionId, "correction" to mapOf("cycleId" to cycleId)),
    )

    /** A run exhausted on the single `review` step, correction `waiting_human`, counters at the budget. */
    private fun seedExhausted(region: String = reviewRegion, target: String = "review") {
        fixture()
        instance = instance.copy(
            projection = instance.projection + mapOf(
                "correctionCounts" to mapOf(region to 2),
                "correction" to exhaustedCorrection(target),
                "correctionContext" to mapOf("instruction" to "Fix it"),
            ),
        )
        every { interactions.update(any(), any(), any(), any(), any(), any()) } returns true
    }

    private fun decide(
        decision: OutcomeTransitionService.CorrectionDecision,
        guidance: String = "",
        interaction: HumanInteractionRecord = exhaustedInteraction(),
        revision: Int = instance.revision,
        steps: List<WorkflowStepDefinition> = listOf(step),
    ) = service.decide(scope, "ns", "wf", steps, interaction, revision, decision, guidance, "alice", "/repo", null)

    private fun assertWorkflowError(action: () -> Unit, code: String, status: Int = 409) {
        assertThatThrownBy { action() }
            .isInstanceOf(WorkflowException::class.java)
            .hasFieldOrPropertyWithValue("errorCode", code)
            .hasFieldOrPropertyWithValue("statusCode", status)
    }

    private fun secondFailAttempt(newExecutionId: String): DurableAgentAttempt {
        val envelope = AttemptContextEnvelope(organizationId = "org", workstreamId = "stream", namespaceId = "ns",
            workflowId = "wf", stepId = "review", attemptNumber = 2, agentName = "Reviewer", briefHash = "brief",
            inputs = mapOf("stepExecutionId" to newExecutionId)).toJson()
        return DurableAgentAttempt("attempt-2", "case", "ns", "wf", "review", 2, "Reviewer",
            status = AgentAttemptStatus.FAILED, failureCode = "FACTORY_STEP_RESULT_FAILED", contextEnvelope = envelope)
    }

    @Test
    fun `a second FAIL after a continue exhausts the extended budget again without a new submission`() {
        seedExhausted()
        decide(continueDecision, "focus on X")
        val replayed = (instance.projection["stepExecutions"] as List<*>).map { it as Map<*, *> }.last { it["stepId"] == "review" }
        val second = secondFailAttempt(replayed["executionId"] as String)
        every { repository.findStepStates(scope, "ns", "wf") } returns
            listOf(WorkflowStepStateRecord("ns", "wf", "review", 2, "failed", mapOf("execution" to replayed)))
        every { attempts.findLatestForStep(scope, "ns", "wf", "review") } returns second
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns listOf(second)
        every { results.acceptedResult(scope, "ns", "wf", "review", "attempt-2") } returns AgentStepResultSubmitted(
            "result-submitted", "result-2", "attempt-2", "wf", "review", "ns", "case", "Reviewer", "brief",
            AgentStepResultStatus.FAIL, "Rejected again", emptyList(), AgentStepResultClaim(emptyList()), emptyList(),
            "2026-01-01T00:00:00Z", "hash")
        clearMocks(submissions, interactions, answers = false, recordedCalls = true)

        assertThat(service.advance(scope, "ns", "wf", listOf(step), "/repo", null)).isTrue()

        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["status"]).isEqualTo("waiting_human")
        assertThat(correction["maxCycles"]).isEqualTo(3)
        assertThat(correction["cycleNumber"]).isEqualTo(3)
        assertThat(instance.projection["status"]).isEqualTo("waiting_human")
        verify(exactly = 1) { interactions.insert(scope, match { it.interactionType == "correction_exhausted" }) }
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `continue of legacy exhausted metadata uses the fallbacks`() {
        // exhaustedCorrection() has no baseMaxCycles, triggeringResultEvidenceId nor triggeringCompletedAt.
        seedExhausted()
        decide(continueDecision, "focus on X")
        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["maxCycles"]).isEqualTo(3)
        assertThat(correction["budgetExtensions"]).isEqualTo(1)
        assertThat(correction["status"]).isEqualTo("active")
        val triggering = (instance.projection["stepExecutions"] as List<*>).map { it as Map<*, *> }.first { it["executionId"] == "exec" }
        assertThat(triggering["completedAt"]).isNotNull()
        verify(exactly = 1) { evidence.append(scope, "ns", "wf", match { it.kind == "correction-budget-extended" && it.facts["newMaxCycles"] == 3 }) }
    }

    @Test
    fun `stop on a failed trigger seals the run as failed with audited evidence and no replay`() {
        seedExhausted()
        val outcome = decide(stopDecision)
        val correction = instance.projection["correction"] as Map<*, *>
        assertThat(correction["status"]).isEqualTo("stopped")
        assertThat((correction["humanDecision"] as Map<*, *>)["actorId"]).isEqualTo("alice")
        assertThat(instance.projection["status"]).isEqualTo("failed")
        assertThat(instance.instance["status"]).isEqualTo("failed")
        assertThat(outcome.runStatus).isEqualTo("failed")
        assertThat(outcome.revision).isEqualTo(2)
        verify(exactly = 1) { evidence.append(scope, "ns", "wf", match { it.kind == "correction-stopped" && it.outcome == "accepted" }) }
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
        // A failed trigger is left as it is.
        verify(exactly = 0) { repository.upsertStepState(any(), any()) }
    }

    @Test
    fun `stop on a needs_research trigger fails the step and evidences CORRECTION_STOPPED`() {
        seedExhausted()
        every { repository.findStepStates(scope, "ns", "wf") } returns
            listOf(WorkflowStepStateRecord("ns", "wf", "review", 1, "needs_research", mapOf("execution" to execution)))
        decide(stopDecision)
        verify(exactly = 1) { repository.upsertStepState(scope, match { it.stepId == "review" && it.status == "failed" }) }
        verify(exactly = 1) {
            evidence.append(scope, "ns", "wf", match {
                it.kind == "session-step" && it.facts["code"] == "CORRECTION_STOPPED" && it.facts["executionId"] == "exec"
            })
        }
        val projected = (instance.projection["steps"] as List<*>).map { it as Map<*, *> }.single { it["id"] == "review" }
        assertThat(projected["status"]).isEqualTo("failed")
        val ledger = (instance.projection["stepExecutions"] as List<*>).map { it as Map<*, *> }.single { it["executionId"] == "exec" }
        assertThat(ledger["status"]).isEqualTo("failed")
        assertThat((instance.projection["correction"] as Map<*, *>)["status"]).isEqualTo("stopped")
        assertThat(instance.instance["status"]).isEqualTo("failed")
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a stale interaction is refused as INTERACTION_STALE`() {
        seedExhausted()
        assertWorkflowError({ decide(stopDecision, interaction = exhaustedInteraction(status = "closed")) }, "INTERACTION_STALE")
        assertWorkflowError({ decide(stopDecision, interaction = exhaustedInteraction(cycleId = "other-cycle")) }, "INTERACTION_STALE")
        assertWorkflowError({ decide(stopDecision, interaction = exhaustedInteraction(executionId = "other-exec")) }, "INTERACTION_STALE")
        verify(exactly = 0) { repository.updateInstance(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { evidence.append(any(), any(), any(), any()) }
    }

    @Test
    fun `a stale instance revision is refused as REVISION_CONFLICT before any write`() {
        seedExhausted()
        assertWorkflowError({ decide(stopDecision, revision = instance.revision + 1) }, "REVISION_CONFLICT")
        verify(exactly = 0) { repository.updateInstance(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { evidence.append(any(), any(), any(), any()) }
    }

    @Test
    fun `recheck CI on an agent trigger is refused as ACTION_NOT_ALLOWED`() {
        seedExhausted()
        assertWorkflowError({ decide(recheckDecision) }, "ACTION_NOT_ALLOWED")
        verify(exactly = 0) { evidence.append(any(), any(), any(), any()) }
    }

    @Test
    fun `a lost instance CAS during the decision is a typed REVISION_CONFLICT`() {
        seedExhausted()
        every { repository.updateInstance(scope, "ns", "wf", any(), any()) } returns false
        assertWorkflowError({ decide(stopDecision) }, "REVISION_CONFLICT")
    }

    private val loopDesign = WorkflowStepDefinition("design", "Design", WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Architect"), emptyList())
    private val loopReview = WorkflowStepDefinition("review", "Review", WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Reviewer"),
        listOf("design"), outcomeTransitions = OutcomeTransitions(fail = OutcomeAction("return", "design")))

    /** `design -> review`, `review` exhausted and returning to `design`: the replay scope has two steps. */
    private fun seedLoop(designStatus: String) {
        seedExhausted(region = regionKey("design", "review"), target = "design")
        val designExecution = mapOf("executionId" to "exec-design", "stepId" to "design", "executionNumber" to 1,
            "cycleNumber" to 0, "status" to designStatus)
        every { repository.findStepStates(scope, "ns", "wf") } returns listOf(
            WorkflowStepStateRecord("ns", "wf", "design", 3, designStatus, mapOf("execution" to designExecution)),
            WorkflowStepStateRecord("ns", "wf", "review", 1, "failed", mapOf("execution" to execution)),
        )
        instance = instance.copy(projection = instance.projection + mapOf(
            "stepExecutions" to listOf(designExecution, execution),
            "steps" to listOf(mapOf("id" to "design", "status" to designStatus), mapOf("id" to "review", "status" to "failed")),
        ))
    }

    private val loop get() = listOf(loopDesign, loopReview)

    @Test
    fun `continue is refused with CORRECTION_SCOPE_ACTIVE when another step of the scope is active`() {
        seedLoop("running")
        assertWorkflowError({ decide(continueDecision, steps = loop) }, "CORRECTION_SCOPE_ACTIVE")
        verify(exactly = 0) { evidence.append(any(), any(), any(), any()) }
        verify(exactly = 0) { repository.replaceStepStateIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `continue is refused with CORRECTION_ATTEMPT_ACTIVE when an agent attempt of the scope is live`() {
        seedLoop("completed")
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns listOf(
            DurableAgentAttempt("live", "case", "ns", "wf", "design", 1, "Architect", status = AgentAttemptStatus.RUNNING))
        assertWorkflowError({ decide(continueDecision, steps = loop) }, "CORRECTION_ATTEMPT_ACTIVE")
        verify(exactly = 0) { evidence.append(any(), any(), any(), any()) }
    }

    @Test
    fun `continue is refused with CORRECTION_STEP_CONFLICT when a replayed step moved concurrently`() {
        seedLoop("completed")
        every { repository.replaceStepStateIfUnchanged(any(), any(), any(), any(), any(), any(), any(), any()) } returns false
        assertWorkflowError({ decide(continueDecision, steps = loop) }, "CORRECTION_STEP_CONFLICT")
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `continue replays every step of the scope through the lock-first CAS with the revision it read`() {
        seedLoop("completed")
        decide(continueDecision, steps = loop)
        verify(exactly = 1) {
            repository.replaceStepStateIfUnchanged(scope, "ns", "wf", "design", 3, listOf("completed"), "pending", any())
        }
        verify(exactly = 1) {
            repository.replaceStepStateIfUnchanged(scope, "ns", "wf", "review", 1, listOf("failed"), "pending", any())
        }
        verify(exactly = 0) { repository.upsertStepState(any(), any()) }
    }

    @Test
    fun `an evidence collision during the decision is a typed CORRECTION_DECISION_COLLISION`() {
        seedExhausted()
        every { evidence.append(any(), any(), any(), any()) } returns EvidenceAppendResult.Collision("IDEMPOTENCY_KEY_COLLISION")
        assertWorkflowError({ decide(stopDecision) }, "CORRECTION_DECISION_COLLISION")
        verify(exactly = 0) { repository.updateInstance(any(), any(), any(), any(), any()) }
    }

    // ---- blockRemainingAfterStop ----

    private fun stateOf(id: String, status: String, payload: Map<String, Any?> = emptyMap()) = WorkflowStepStateRecord(
        "ns", "wf", id, 3, status, mapOf("execution" to mapOf("executionId" to "exec-$id", "stepId" to id)) + payload,
    )

    /** Seeds an outcome-managed run whose `review` step is the root of a correction in [correctionStatus]. */
    private fun seedRun(correctionStatus: String, states: List<WorkflowStepStateRecord>) {
        fixture()
        val ledger = states.map {
            mapOf("executionId" to "exec-${it.stepId}", "stepId" to it.stepId, "executionNumber" to 1, "cycleNumber" to 0, "status" to it.status)
        }
        instance = instance.copy(projection = instance.projection + mapOf(
            "stepExecutions" to ledger,
            "steps" to states.map { mapOf("id" to it.stepId, "status" to it.status, "poll" to mapOf("nextPollAt" to "2030-01-01T00:00:00Z")) },
            "correction" to (exhaustedCorrection() + ("status" to correctionStatus)),
        ))
        every { repository.findStepStates(scope, "ns", "wf") } returns states
        every { interactions.update(any(), any(), any(), any(), any(), any()) } returns true
    }

    private val mixedStates get() = listOf(
        stateOf("review", "failed"),
        stateOf("side", "pending"),
        stateOf("ready", "ready"),
        stateOf("ci", "waiting_external", mapOf("poll" to mapOf("nextPollAt" to "2030-01-01T00:00:00Z"))),
        stateOf("run", "running"),
        stateOf("human", "waiting_human"),
        stateOf("done", "completed"),
        stateOf("dep", "blocked", mapOf("cause" to "dependency_non_success", "rootStepId" to "review")),
    )

    private fun captureBlocks(): Map<String, Map<String, Any?>> {
        val blocked = linkedMapOf<String, Map<String, Any?>>()
        every { repository.blockStepIfUnchanged(any(), any(), any(), any(), any(), any(), any()) } answers {
            val payload = arg<Map<String, Any?>>(6)
            blocked[arg<String>(3)] = payload
            true
        }
        return blocked
    }

    @Test
    fun `blockRemainingAfterStop writes nothing when the correction is not stopped`() {
        seedRun("waiting_human", mixedStates)
        val revision = instance.revision
        assertThat(service.blockRemainingAfterStop(scope, "ns", "wf")).isZero()
        verify(exactly = 0) { repository.blockStepIfUnchanged(any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { evidence.append(any(), any(), any(), any()) }
        verify(exactly = 0) { repository.updateInstance(any(), any(), any(), any(), any()) }
        assertThat(instance.revision).isEqualTo(revision)
    }

    @Test
    fun `blockRemainingAfterStop blocks only pending ready and waiting_external steps and keeps the others`() {
        seedRun("stopped", mixedStates)
        val blocked = captureBlocks()

        assertThat(service.blockRemainingAfterStop(scope, "ns", "wf")).isEqualTo(3)

        assertThat(blocked.keys).containsExactlyInAnyOrder("side", "ready", "ci")
        val ci = blocked.getValue("ci")
        assertThat(ci).doesNotContainKey("poll")
        assertThat(ci).containsEntry("cause", "correction_stopped").containsEntry("rootStepId", "review").containsEntry("executed", false)
        verify(exactly = 1) {
            evidence.append(scope, "ns", "wf", match {
                it.stepId == "ci" && it.outcome == "blocked" && it.facts["cause"] == "correction_stopped" &&
                    it.idempotencyKey == "session-step-correction-stopped:wf:ci:exec-ci"
            })
        }
        verify(exactly = 3) { evidence.append(any(), any(), any(), any()) }
        verify(exactly = 1) { repository.updateInstance(any(), any(), any(), any(), any()) }
        val projected = (instance.projection["steps"] as List<*>).map { it as Map<*, *> }.associateBy { it["id"] }
        assertThat(projected.getValue("ci")["status"]).isEqualTo("blocked")
        assertThat(projected.getValue("ci").containsKey("poll")).isFalse()
        listOf("run" to "running", "human" to "waiting_human", "done" to "completed", "dep" to "blocked", "review" to "failed")
            .forEach { (id, status) -> assertThat(projected.getValue(id)["status"]).describedAs(id).isEqualTo(status) }
        val ledger = (instance.projection["stepExecutions"] as List<*>).map { it as Map<*, *> }.associateBy { it["stepId"] }
        assertThat(ledger.getValue("side")["status"]).isEqualTo("blocked")
        assertThat(ledger.getValue("run")["status"]).isEqualTo("running")
    }

    @Test
    fun `blockRemainingAfterStop also releases the step this pass claimed but did not dispatch`() {
        seedRun("stopped", mixedStates)
        val blocked = captureBlocks()
        assertThat(service.blockRemainingAfterStop(scope, "ns", "wf", releaseClaimedStepId = "run")).isEqualTo(4)
        assertThat(blocked.keys).containsExactlyInAnyOrder("side", "ready", "ci", "run")
    }

    @Test
    fun `a second blockRemainingAfterStop returns 0 and appends no evidence`() {
        seedRun("stopped", mixedStates)
        captureBlocks()
        assertThat(service.blockRemainingAfterStop(scope, "ns", "wf")).isEqualTo(3)
        val afterFirst = instance.revision
        every { repository.findStepStates(scope, "ns", "wf") } returns mixedStates.map {
            if (it.stepId in setOf("side", "ready", "ci")) it.copy(status = "blocked") else it
        }
        clearMocks(evidence, answers = false, recordedCalls = true)

        assertThat(service.blockRemainingAfterStop(scope, "ns", "wf")).isZero()
        verify(exactly = 0) { evidence.append(any(), any(), any(), any()) }
        assertThat(instance.revision).isEqualTo(afterFirst)
    }

    @Test
    fun `a step whose CAS fails is skipped without ledger projection or evidence change and the others are blocked`() {
        seedRun("stopped", mixedStates)
        val blocked = captureBlocks()
        every { repository.blockStepIfUnchanged(any(), any(), any(), eq("ci"), any(), any(), any()) } returns false

        assertThat(service.blockRemainingAfterStop(scope, "ns", "wf")).isEqualTo(2)

        assertThat(blocked.keys).containsExactlyInAnyOrder("side", "ready")
        verify(exactly = 0) { evidence.append(any(), any(), any(), match { it.stepId == "ci" }) }
        val projected = (instance.projection["steps"] as List<*>).map { it as Map<*, *> }.associateBy { it["id"] }
        assertThat(projected.getValue("ci")["status"]).isEqualTo("waiting_external")
        assertThat(projected.getValue("ci").containsKey("poll")).isTrue()
        val ledger = (instance.projection["stepExecutions"] as List<*>).map { it as Map<*, *> }.associateBy { it["stepId"] }
        assertThat(ledger.getValue("ci")["status"]).isEqualTo("waiting_external")
    }

    @Test
    fun `decide STOP blocks the remaining steps in the same single save and the decision commits when a CAS fails`() {
        seedRun("waiting_human", listOf(stateOf("review", "failed"), stateOf("side", "pending"), stateOf("ci", "waiting_external")))
        val blocked = captureBlocks()
        every { repository.blockStepIfUnchanged(any(), any(), any(), eq("ci"), any(), any(), any()) } returns false

        val outcome = decide(stopDecision, interaction = exhaustedInteraction(executionId = "exec-review"))

        assertThat(blocked.keys).containsExactly("side")
        verify(exactly = 1) { repository.updateInstance(any(), any(), any(), any(), any()) }
        assertThat(outcome.runStatus).isEqualTo("failed")
        assertThat((instance.projection["correction"] as Map<*, *>)["status"]).isEqualTo("stopped")
        val projected = (instance.projection["steps"] as List<*>).map { it as Map<*, *> }.associateBy { it["id"] }
        assertThat(projected.getValue("side")["status"]).isEqualTo("blocked")
        assertThat(projected.getValue("ci")["status"]).isEqualTo("waiting_external")
        verify(exactly = 0) { submissions.submit(any(), any(), any(), any(), any(), any()) }
    }
}
