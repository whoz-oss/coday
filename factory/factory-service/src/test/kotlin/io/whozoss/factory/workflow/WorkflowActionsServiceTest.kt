package io.whozoss.factory.workflow

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AttemptContextEnvelope
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.capability.PREPARE_WORK_BRANCH
import io.whozoss.factory.error.FactoryException
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.proxy.RunCostDto
import io.whozoss.factory.proxy.UsageTrackingUnavailableException
import io.whozoss.factory.workflow.domain.HumanInteractionRecord
import io.whozoss.factory.workflow.domain.WorkflowActionTypes
import io.whozoss.factory.workflow.domain.WorkflowBlockerCodes
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowProjectionRecord
import io.whozoss.factory.workflow.domain.WorkflowStepStateRecord
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * Unit tests of the authoritative `allowedActions` / `blockers` derivation and
 * of the cost-control pass-through, driven by mocked state only.
 *
 * The tests assert that an action is emitted IFF the current state permits it
 * AND the caller is authorized, that every action carries the correct
 * `expectedRevision`, and that a disabled/unavailable usage-tracking surface
 * degrades to a clean 503 instead of a 500.
 */
class WorkflowActionsServiceTest {
    private val scope = TenantScope("org", "workstream")
    private val namespace = "00000000-0000-4000-8000-000000000001"
    private val workflowId = "workflow-1"
    private val reader = "reader-1"

    private val repository = mockk<WorkflowRepository>()
    private val evidenceRepository = mockk<WorkflowEvidenceRepository>()
    private val interactionRepository = mockk<HumanInteractionRepository>()
    private val attempts = mockk<DurableAgentAttemptService>()
    private val proxy = mockk<AgentOsProxyClient>()

    private val service = WorkflowService(
        repository,
        evidenceRepository,
        interactionRepository,
        mockk<WorkflowSseHub>(relaxed = true),
        agentOsProxyClient = proxy,
        durableAgentAttemptService = attempts,
    )

    private fun projectionRecord(revision: Int, steps: List<Map<String, Any?>>): WorkflowProjectionRecord =
        WorkflowProjectionRecord(
            namespaceId = namespace,
            workflowId = workflowId,
            schemaVersion = "2",
            revision = revision,
            projectionHash = "hash",
            status = "ready",
            projection = mapOf(
                "schemaVersion" to "2",
                "workflowId" to workflowId,
                "workflowType" to "wf",
                "title" to "Workflow",
                "status" to "ready",
                "steps" to steps,
            ),
            instance = null,
            governanceMode = null,
            definitionVersion = null,
            definitionHash = null,
            relations = null,
            controllerExecution = null,
            lifecycleState = "active",
        )

    private fun stubBaseline(
        revision: Int = 1,
        steps: List<Map<String, Any?>> = emptyList(),
        interactions: List<HumanInteractionRecord> = emptyList(),
        workflowAttempts: List<DurableAgentAttempt> = emptyList(),
        instance: WorkflowInstanceRecord? = null,
    ) {
        every { repository.findProjection(scope, namespace, workflowId) } returns projectionRecord(revision, steps)
        every { repository.findInstance(scope, namespace, workflowId) } returns instance
        every { interactionRepository.list(scope, namespace, workflowId, true) } returns interactions
        every { evidenceRepository.list(scope, namespace, workflowId) } returns emptyList()
        every { attempts.findByWorkflow(scope, namespace, workflowId) } returns workflowAttempts
    }

    private fun attempt(
        caseId: String,
        status: AgentAttemptStatus = AgentAttemptStatus.PENDING,
        revision: Int = 1,
    ) = DurableAgentAttempt(
        attemptId = "attempt-$caseId",
        caseId = caseId,
        namespaceId = namespace,
        workflowId = workflowId,
        stepId = "step-$caseId",
        attemptNumber = 1,
        agentName = "agent",
        status = status,
        revision = revision,
    )

    private fun runCost(caseId: String, paused: Boolean = false, threshold: Double? = null) =
        RunCostDto(caseId, 0.0, 0L, threshold, paused, false, 0L)

    @Test
    fun `an open interaction yields a reply action fenced on the interaction revision`() {
        stubBaseline(
            revision = 2,
            interactions = listOf(
                HumanInteractionRecord(
                    "int-1", namespace, workflowId, "step-1", "approval", "waiting", 2,
                    mapOf("prompt" to "Approve?"),
                ),
            ),
        )

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        val reply = result.allowedActions.single { it.type == WorkflowActionTypes.REPLY }
        assertThat(reply.interactionId).isEqualTo("int-1")
        assertThat(reply.stepId).isEqualTo("step-1")
        assertThat(reply.expectedRevision).isEqualTo(2)
        assertThat(result.blockers.map { it.code }).contains(WorkflowBlockerCodes.WAITING_HUMAN_INTERACTION)
    }

    @Test
    fun `a reply action is withheld when the caller cannot act as a human but the blocker remains`() {
        stubBaseline(
            interactions = listOf(
                HumanInteractionRecord("int-1", namespace, workflowId, "step-1", "approval", "waiting", 1, emptyMap()),
            ),
        )

        val result = service.workflowActions(scope, namespace, workflowId, canReply = false, actorId = reader)

        assertThat(result.allowedActions.none { it.type == WorkflowActionTypes.REPLY }).isTrue()
        assertThat(result.blockers.map { it.code }).contains(WorkflowBlockerCodes.WAITING_HUMAN_INTERACTION)
    }

    @Test
    fun `retry targets root failure and not blocked descendants`() {
        val agent = mapOf("kind" to "agent", "name" to "builder")
        stubBaseline(
            revision = 4,
            steps = listOf(
                mapOf("id" to "frontend-build", "status" to "failed", "responsibility" to agent),
                mapOf("id" to "frontend-tests", "status" to "blocked", "dependsOn" to listOf("frontend-build"), "responsibility" to agent),
                mapOf("id" to "a11y-audit", "status" to "blocked", "dependsOn" to listOf("frontend-tests"), "responsibility" to agent),
            ),
            // The retry command compares the INSTANCE revision (6 here), not the projection row revision (4).
            instance = WorkflowInstanceRecord(
                namespaceId = namespace, workflowId = workflowId, revision = 6, status = "active",
                creationCommandHash = null, instance = mapOf("status" to "failed"), projection = emptyMap(),
            ),
            workflowAttempts = listOf(
                DurableAgentAttempt(
                    attemptId = "attempt-build", caseId = "case-build", namespaceId = namespace, workflowId = workflowId,
                    stepId = "frontend-build", attemptNumber = 1, agentName = "builder", status = AgentAttemptStatus.FAILED,
                ),
            ),
        )
        every { proxy.getRunCost("case-build", reader) } returns null

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        val retry = result.allowedActions.single { it.type == WorkflowActionTypes.RETRY }
        assertThat(retry.stepId).isEqualTo("frontend-build")
        assertThat(retry.stepKind).isEqualTo("agent")
        assertThat(retry.expectedRevision).isEqualTo(6)
        assertThat(result.allowedActions.none { it.type == WorkflowActionTypes.RETRY && it.stepId != "frontend-build" }).isTrue()
        assertThat(result.blockers.filter { it.code == WorkflowBlockerCodes.STEP_BLOCKED }.map { it.stepId })
            .containsExactlyInAnyOrder("frontend-tests", "a11y-audit")
    }

    @Test
    fun `provider failure blocker carries the code and evidence message while retry remains available`() {
        val failed = attempt("case-a", AgentAttemptStatus.FAILED).copy(failureCode = "AGENT_PROVIDER_ERROR", resultEvidenceId = "ev")
        stubBaseline(steps = listOf(mapOf("id" to failed.stepId, "status" to "failed", "responsibility" to mapOf("kind" to "agent"))),
            workflowAttempts = listOf(failed), instance = runWithStatus("failed"))
        every { proxy.getRunCost(any(), reader) } returns null
        every { evidenceRepository.list(scope, namespace, workflowId) } returns listOf(WorkflowEvidenceItem(
            evidenceId = "ev", namespaceId = namespace, workflowId = workflowId, stepId = failed.stepId,
            kind = "agent-result", outcome = "fail", source = null, facts = mapOf("message" to "context overflow"), idempotencyKey = null, createdAt = null,
        ))
        val result = service.workflowActions(scope, namespace, workflowId, true, reader)
        val blocker = result.blockers.single { it.code == WorkflowBlockerCodes.ATTEMPT_FAILED }
        assertThat(blocker.message).contains("AGENT_PROVIDER_ERROR", "context overflow")
        assertThat(blocker.details).isEqualTo("AGENT_PROVIDER_ERROR")
        assertThat(result.allowedActions.any { it.type == WorkflowActionTypes.RETRY }).isTrue()
    }

    @Test
    fun `sub-case retry is offered only for an eligible overflow with frozen context and no trusted marker`() {
        val failed = attempt("case-a", AgentAttemptStatus.FAILED).copy(
            failureCode = "CONTEXT_TOO_LARGE", rootCaseId = "case-a", brief = "brief", contextEnvelope = "{}",
        )
        val instance = runWithStatus("failed").copy(revision = 7)
        val marker = WorkflowEvidenceItem(
            "recovery", namespace, workflowId, failed.stepId, "sub-case-retry", "accepted",
            mapOf("kind" to "factory-sub-case-retry"), emptyMap(), null, null,
        )
        fun actions(
            from: DurableAgentAttempt = failed,
            workflowInstance: WorkflowInstanceRecord = instance,
            audit: List<WorkflowEvidenceItem> = emptyList(),
        ) = run {
            stubBaseline(
                steps = listOf(mapOf("id" to failed.stepId, "status" to "failed", "responsibility" to mapOf("kind" to "agent"))),
                workflowAttempts = listOf(from), instance = workflowInstance,
            )
            every { proxy.getRunCost(any(), reader) } returns null
            every { evidenceRepository.list(scope, namespace, workflowId) } returns audit
            service.workflowActions(scope, namespace, workflowId, true, reader).allowedActions
        }
        val baseline = actions()
        val retry = baseline.single { it.type == "retry_in_sub_case" }
        assertThat(retry.stepId).isEqualTo(failed.stepId)
        assertThat(retry.attemptId).isEqualTo(failed.attemptId)
        assertThat(retry.caseId).isEqualTo(failed.caseId)
        assertThat(retry.expectedRevision).isEqualTo(7)
        assertThat(baseline).containsExactly(retry)
        assertThat(actions(from = failed.copy(failureCode = "FACTORY_STEP_RESULT_FAILED")).map { it.type })
            .containsExactly(WorkflowActionTypes.RETRY)
        for (ineligible in listOf(
            actions(from = failed.copy(brief = null)),
            actions(from = failed.copy(contextEnvelope = null)),
            actions(audit = listOf(marker)),
        )) {
            assertThat(ineligible.filter { it.stepId == failed.stepId }).isEmpty()
        }
        assertThat(actions(audit = listOf(marker.copy(source = mapOf("kind" to "factory-control-plane"))))).containsExactly(retry)
        for (run in listOf(
            instance.copy(instance = instance.instance + ("runId" to "parent")),
            instance.copy(projection = instance.projection + ("stepExecutions" to emptyList<Any>())),
        )) {
            assertThat(actions(workflowInstance = run).map { it.type }).doesNotContain(WorkflowActionTypes.RETRY, "retry_in_sub_case")
        }
    }

    @Test
    fun `outcome retry actions trust the durable execution instead of the public projection row`() {
        val source = attempt("case-a", AgentAttemptStatus.INDETERMINATE)
        val stepId = source.stepId
        val step = mapOf("id" to stepId, "name" to "Step A", "status" to "failed", "responsibility" to mapOf("kind" to "agent"))
        val definition = WorkflowDefinitionRecord("wf-type", "1", "hash", mapOf("steps" to listOf(step)))
        val first = mapOf("stepId" to stepId, "executionId" to "execution-1")
        val second = first + ("executionId" to "execution-2")
        val classic = runWithStatus("failed").let { it.copy(instance = it.instance + mapOf(
            "workflowType" to "wf-type", "definitionVersion" to "1", "definitionHash" to "hash",
        )) }
        val managed = classic.copy(revision = 7, projection = mapOf("stepExecutions" to listOf(first)))
        val pinned = source.copy(
            brief = "brief", failureCode = "AGENT_INDETERMINATE", resultEvidenceId = "proof", rootCaseId = source.caseId,
            contextEnvelope = AttemptContextEnvelope(
                organizationId = scope.organizationId, workstreamId = scope.workstreamId, namespaceId = namespace,
                workflowId = workflowId, stepId = stepId, attemptNumber = 1, agentName = "agent", briefHash = "hash",
                inputs = mapOf("stepExecutionId" to "execution-1"),
            ).toJson(),
        )
        fun read(current: WorkflowInstanceRecord = managed, latest: DurableAgentAttempt = pinned) = run {
            stubBaseline(steps = listOf(step + ("executionId" to "execution-2")), workflowAttempts = listOf(latest), instance = current)
            every { repository.findDefinition(scope, "wf-type", "1") } returns definition
            every { repository.findStepStates(scope, namespace, workflowId) } returns listOf(
                WorkflowStepStateRecord(namespace, workflowId, stepId, 1, "failed", mapOf("execution" to first)),
            )
            every { evidenceRepository.list(scope, namespace, workflowId) } returns listOf(
                WorkflowEvidenceItem("proof", namespace, workflowId, stepId, "agent-result", "fail", null,
                    mapOf("reason" to "AGENT_NO_STRUCTURED_RESULT"), null, null),
            )
            every { proxy.getRunCost(any(), reader) } returns null
            service.workflowActions(scope, namespace, workflowId, true, reader)
        }
        val technical = read()
        assertThat(technical.allowedActions.single().type).isEqualTo(WorkflowActionTypes.RETRY)
        assertThat(technical.allowedActions.single().expectedRevision).isEqualTo(7)
        val blocker = technical.blockers.single { it.code == WorkflowBlockerCodes.ATTEMPT_FAILED }
        assertThat(blocker.message).contains("failed (AGENT_INDETERMINATE): AGENT_NO_STRUCTURED_RESULT")
        assertThat(blocker.details).isEqualTo("AGENT_INDETERMINATE")
        val overflow = pinned.copy(status = AgentAttemptStatus.FAILED, failureCode = "CONTEXT_TOO_LARGE")
        assertThat(read(latest = overflow).allowedActions.map { it.type }).containsExactly("retry_in_sub_case")
        assertThat(read(latest = overflow.copy(contextEnvelope = "{}")).allowedActions).isEmpty()
        assertThat(read(latest = overflow.copy(brief = null)).allowedActions).isEmpty()
        assertThat(read(latest = pinned.copy(brief = null)).allowedActions).isEmpty()
        assertThat(read(classic, pinned.copy(brief = null)).allowedActions.map { it.type }).containsExactly(WorkflowActionTypes.RETRY)
        assertThat(read(managed.copy(projection = mapOf("stepExecutions" to listOf(first, second)))).allowedActions).isEmpty()
        val exhausted = managed.copy(instance = managed.instance + ("status" to "waiting_human"),
            projection = managed.projection + ("correction" to mapOf("status" to "waiting_human")))
        assertThat(read(exhausted).allowedActions).isEmpty()
        val stopped = managed.copy(projection = managed.projection + ("correction" to mapOf("status" to "stopped")))
        assertThat(read(stopped).allowedActions).isEmpty()
    }

    @Test
    fun `code step retry action is offered for eligible failures and withheld for ineligible or untrusted states`() {
        val ciStep = mapOf(
            "id" to "ci",
            "name" to "CI",
            "status" to "failed",
            "responsibility" to mapOf("kind" to "code", "name" to "github-pr-checks"),
        )
        val baseInstance = WorkflowInstanceRecord(
            namespaceId = namespace,
            workflowId = workflowId,
            revision = 9,
            status = "active",
            creationCommandHash = null,
            instance = mapOf(
                "status" to "failed",
                "workflowType" to "wf-type",
                "definitionVersion" to "1",
                "definitionHash" to "hash",
                "steps" to listOf(mapOf("id" to "ci", "status" to "failed")),
            ),
            projection = mapOf("steps" to listOf(ciStep)),
        )
        fun definitionFor(stepMap: Map<String, Any?> = ciStep) =
            WorkflowDefinitionRecord("wf-type", "1", "hash", mapOf("steps" to listOf(stepMap)))
        fun failureEvidence(
            code: String,
            sourceKind: String = "factory-session-sequencer",
            message: String? = "Timed out waiting for checks",
        ) = WorkflowEvidenceItem(
            "ev-ci", namespace, workflowId, "ci", "session-step", "failed",
            mapOf("kind" to sourceKind),
            buildMap {
                put("code", code)
                if (message != null) put("message", message)
            },
            null, null,
        )
        fun evaluate(
            current: WorkflowInstanceRecord = baseInstance,
            def: WorkflowDefinitionRecord = definitionFor(),
            evidence: List<WorkflowEvidenceItem> = listOf(failureEvidence("POLL_TIMEOUT_EXCEEDED")),
            states: List<WorkflowStepStateRecord> = listOf(WorkflowStepStateRecord(namespace, workflowId, "ci", 1, "failed", emptyMap())),
        ) = run {
            stubBaseline(steps = listOf(ciStep), instance = current)
            every { repository.findDefinition(scope, "wf-type", "1") } returns def
            every { repository.findStepStates(scope, namespace, workflowId) } returns states
            every { evidenceRepository.list(scope, namespace, workflowId) } returns evidence
            service.workflowActions(scope, namespace, workflowId, true, reader)
        }

        // Eligible code failure: offers retry with stepKind = code and instance revision, and blocker details = failure code
        val eligible = evaluate()
        val retry = eligible.allowedActions.single { it.type == WorkflowActionTypes.RETRY }
        assertThat(retry.stepId).isEqualTo("ci")
        assertThat(retry.stepKind).isEqualTo("code")
        assertThat(retry.expectedRevision).isEqualTo(9)
        val blocker = eligible.blockers.single { it.code == WorkflowBlockerCodes.ATTEMPT_FAILED && it.stepId == "ci" }
        assertThat(blocker.details).isEqualTo("POLL_TIMEOUT_EXCEEDED")
        assertThat(blocker.message).contains("POLL_TIMEOUT_EXCEEDED", "Timed out waiting for checks")

        // Withheld for a running run
        assertThat(evaluate(current = baseInstance.copy(instance = baseInstance.instance + ("status" to "running"))).allowedActions).isEmpty()

        // Withheld for a parent Run fragment
        assertThat(evaluate(current = baseInstance.copy(instance = baseInstance.instance + ("runId" to "run-1"))).allowedActions).isEmpty()

        // Withheld for prepare-work-branch
        val branchStep = ciStep + ("responsibility" to mapOf("kind" to "code", "name" to PREPARE_WORK_BRANCH))
        assertThat(evaluate(def = definitionFor(branchStep)).allowedActions).isEmpty()

        // Withheld for red CI under fail.return, but allowed under fail.block
        val returnStep = ciStep + ("outcomeTransitions" to mapOf("fail" to mapOf("action" to "return", "target" to "ci")))
        assertThat(evaluate(def = definitionFor(returnStep), evidence = listOf(failureEvidence("CI_CHECKS_FAILED"))).allowedActions).isEmpty()
        assertThat(evaluate(def = definitionFor(returnStep), evidence = listOf(failureEvidence("PR_MERGE_CONFLICT"))).allowedActions).isEmpty()
        val blockStep = ciStep + ("outcomeTransitions" to mapOf("fail" to mapOf("action" to "block")))
        assertThat(evaluate(def = definitionFor(blockStep), evidence = listOf(failureEvidence("CI_CHECKS_FAILED"))).allowedActions)
            .extracting("stepKind").containsExactly("code")
        assertThat(evaluate(def = definitionFor(blockStep), evidence = listOf(failureEvidence("PR_MERGE_CONFLICT"))).allowedActions)
            .extracting("stepKind").containsExactly("code")

        // Withheld for exhausted correction budget
        val exhausted = baseInstance.copy(projection = baseInstance.projection + ("correction" to mapOf("status" to "waiting_human")))
        assertThat(evaluate(current = exhausted).allowedActions).isEmpty()

        // Withheld for an oracle-gated failure, and its blocker keeps the generic text without details
        for (oracleCode in listOf("VERIFICATION_PASSED", "CI_CHECKS_PASSED")) {
            val oracleGated = evaluate(evidence = listOf(failureEvidence(oracleCode, message = "Oracle failed afterwards")))
            assertThat(oracleGated.allowedActions).isEmpty()
            val genericBlocker = oracleGated.blockers.single { it.code == WorkflowBlockerCodes.ATTEMPT_FAILED && it.stepId == "ci" }
            assertThat(genericBlocker.message).isEqualTo("Step 'ci' failed.")
            assertThat(genericBlocker.details).isNull()
        }

        // Withheld when the failed session-step was posted through the public evidence route (untrusted source)
        val publicEvidence = evaluate(evidence = listOf(failureEvidence("POLL_TIMEOUT_EXCEEDED", sourceKind = "factory-control-plane")))
        assertThat(publicEvidence.allowedActions).isEmpty()
    }

    @Test
    fun `non provider failure retains the generic step blocker`() {
        val failed = attempt("case-a", AgentAttemptStatus.FAILED).copy(failureCode = "FACTORY_STEP_RESULT_FAILED")
        stubBaseline(steps = listOf(mapOf("id" to failed.stepId, "status" to "failed")), workflowAttempts = listOf(failed))
        every { proxy.getRunCost(any(), reader) } returns null
        val blocker = service.workflowActions(scope, namespace, workflowId, true, reader).blockers.single { it.code == WorkflowBlockerCodes.ATTEMPT_FAILED }
        assertThat(blocker.message).isEqualTo("Step '${failed.stepId}' failed.")
        assertThat(blocker.details).isNull()
    }

    @Test
    fun `an active durable attempt yields a cancel action fenced on the attempt revision`() {
        stubBaseline(
            workflowAttempts = listOf(attempt("case-9", AgentAttemptStatus.RUNNING, revision = 7)),
        )
        every { proxy.getRunCost("case-9", reader) } returns null

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        val cancel = result.allowedActions.single { it.type == WorkflowActionTypes.CANCEL_ATTEMPT }
        assertThat(cancel.attemptId).isEqualTo("attempt-case-9")
        assertThat(cancel.stepId).isEqualTo("step-case-9")
        assertThat(cancel.caseId).isEqualTo("case-9")
        assertThat(cancel.expectedRevision).isEqualTo(7)
    }

    @Test
    fun `terminal attempts yield blockers and no cancel action`() {
        stubBaseline(
            workflowAttempts = listOf(
                attempt("case-a", AgentAttemptStatus.FAILED),
                attempt("case-b", AgentAttemptStatus.INDETERMINATE),
            ),
        )
        every { proxy.getRunCost("case-a", reader) } returns null
        every { proxy.getRunCost("case-b", reader) } returns null

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        assertThat(result.allowedActions.none { it.type == WorkflowActionTypes.CANCEL_ATTEMPT }).isTrue()
        assertThat(result.blockers.map { it.code })
            .contains(WorkflowBlockerCodes.ATTEMPT_FAILED, WorkflowBlockerCodes.UNKNOWN_RUNTIME)
    }

    @Test
    fun `a workspace pre-check refusal yields a blocker with its message, remedy and code`() {
        stubBaseline(
            steps = listOf(mapOf("id" to "review", "status" to "failed")),
        )
        every { evidenceRepository.list(scope, namespace, workflowId) } returns listOf(
            precheckEvidence(
                facts = mapOf(
                    "code" to "REQUIRED_AGENTS_MISSING",
                    "message" to "Required agent(s) reviewer are not available.",
                    "remedy" to "Publish/enable the required agents.",
                ),
            ),
        )

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        val blocker = result.blockers.single { it.code == WorkflowBlockerCodes.WORKSPACE_PRECHECK_FAILED }
        assertThat(blocker.stepId).isNull()
        assertThat(blocker.details).isEqualTo("REQUIRED_AGENTS_MISSING")
        assertThat(blocker.message).isEqualTo(
            "Required agent(s) reviewer are not available. Remedy: Publish/enable the required agents.",
        )
    }

    @Test
    fun `no workspace pre-check blocker without the refusal evidence`() {
        stubBaseline(steps = listOf(mapOf("id" to "review", "status" to "failed")))

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        assertThat(result.blockers.none { it.code == WorkflowBlockerCodes.WORKSPACE_PRECHECK_FAILED }).isTrue()
    }

    @Test
    fun `no workspace pre-check blocker once the run is completed`() {
        stubBaseline(
            instance = WorkflowInstanceRecord(
                namespaceId = namespace, workflowId = workflowId, revision = 2, status = "active",
                creationCommandHash = null, instance = mapOf("status" to "completed"), projection = emptyMap(),
            ),
        )
        every { evidenceRepository.list(scope, namespace, workflowId) } returns listOf(
            precheckEvidence(facts = mapOf("code" to "REQUIRED_AGENTS_MISSING", "message" to "x")),
        )

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        assertThat(result.blockers.none { it.code == WorkflowBlockerCodes.WORKSPACE_PRECHECK_FAILED }).isTrue()
    }

    // ------------------------------------------------------------------
    // WZ-36492: a paused agent step (iteration limit / tool confirmation)
    // ------------------------------------------------------------------

    private fun pausedStep(waitingQuestion: Map<String, Any?>?): Map<String, Any?> = buildMap {
        put("id", "implement")
        put("status", "waiting_human")
        if (waitingQuestion != null) put("waitingQuestion", waitingQuestion)
    }

    private fun pausedAttempt(revision: Int = 4) =
        attempt("case-p", AgentAttemptStatus.WAITING_HUMAN, revision).copy(stepId = "implement", agentName = "Builder")

    private fun limitPause(questionRef: String? = "fin-1"): Map<String, Any?> = buildMap {
        put("waitKind", "MAX_ITERATIONS_REACHED")
        if (questionRef != null) put("questionRef", questionRef)
        put("agentName", "Builder")
        put("maxIterationsReached", 50)
    }

    private fun runWithStatus(status: String) = WorkflowInstanceRecord(
        namespaceId = namespace,
        workflowId = workflowId,
        revision = 3,
        status = "active",
        creationCommandHash = null,
        instance = mapOf("status" to status),
        projection = emptyMap(),
    )

    private fun stubPausedStep(waitingQuestion: Map<String, Any?>?, instance: WorkflowInstanceRecord? = null) {
        stubBaseline(
            steps = listOf(pausedStep(waitingQuestion)),
            workflowAttempts = listOf(pausedAttempt()),
            instance = instance,
        )
        every { proxy.getRunCost(any(), reader) } returns null
    }

    @Test
    fun `an iteration-limit pause yields the limit blocker and a continue_agent action fenced on the pause and the attempt revision`() {
        stubPausedStep(limitPause())

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        val blocker = result.blockers.single { it.stepId == "implement" }
        assertThat(blocker.code).isEqualTo(WorkflowBlockerCodes.WAITING_HUMAN_INTERACTION)
        assertThat(blocker.message).isEqualTo(
            "Agent 'Builder' reached its tool-call limit (50 iterations) on step 'implement'. " +
                "Continue execution to let it finish.",
        )
        assertThat(blocker.details).isEqualTo("MAX_ITERATIONS_REACHED")

        val action = result.allowedActions.single { it.type == WorkflowActionTypes.CONTINUE_AGENT }
        assertThat(action.stepId).isEqualTo("implement")
        assertThat(action.attemptId).isEqualTo("attempt-case-p")
        assertThat(action.caseId).isEqualTo("case-p")
        assertThat(action.pauseEventId).isEqualTo("fin-1")
        assertThat(action.expectedRevision).isEqualTo(4)
        assertThat(action.label).isEqualTo("Continue agent 'Builder'")
        // The action never reuses the question field: that one belongs to `reply`.
        assertThat(action.questionEventId).isNull()
    }

    @Test
    fun `a tool-confirmation pause yields the confirmation blocker and no continue_agent action`() {
        stubPausedStep(
            mapOf(
                "waitKind" to "TOOL_CONFIRMATION_PENDING",
                "questionRef" to "pc-1",
                "agentName" to "Builder",
                "toolName" to "bash",
            ),
        )

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        val blocker = result.blockers.single { it.stepId == "implement" }
        assertThat(blocker.code).isEqualTo(WorkflowBlockerCodes.WAITING_HUMAN_INTERACTION)
        assertThat(blocker.message).isEqualTo(
            "Agent 'Builder' is waiting for confirmation to run tool 'bash' on step 'implement'. " +
                "Open the AgentOS case to review and confirm or decline.",
        )
        assertThat(blocker.details).isEqualTo("TOOL_CONFIRMATION_PENDING")
        assertThat(result.allowedActions.none { it.type == WorkflowActionTypes.CONTINUE_AGENT }).isTrue()
    }

    @Test
    fun `a waiting step without a wait kind yields the generic blocker and no continue_agent action`() {
        stubPausedStep(null)

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        val blocker = result.blockers.single { it.stepId == "implement" }
        assertThat(blocker.message).isEqualTo("Waiting for a human decision on step 'implement'.")
        assertThat(blocker.details).isNull()
        assertThat(result.allowedActions.none { it.type == WorkflowActionTypes.CONTINUE_AGENT }).isTrue()
    }

    @Test
    fun `a question wait keeps the generic blocker, reports its kind and offers no continue_agent action`() {
        stubPausedStep(mapOf("waitKind" to "QUESTION", "questionRef" to "q-1"))

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        val blocker = result.blockers.single { it.stepId == "implement" }
        assertThat(blocker.message).isEqualTo("Waiting for a human decision on step 'implement'.")
        assertThat(blocker.details).isEqualTo("QUESTION")
        assertThat(result.allowedActions.none { it.type == WorkflowActionTypes.CONTINUE_AGENT }).isTrue()
    }

    @Test
    fun `a sealed run keeps the limit blocker but never offers continue_agent`() {
        listOf("failed", "cancelled", "completed").forEach { status ->
            stubPausedStep(limitPause(), instance = runWithStatus(status))

            val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

            val blocker = result.blockers.single { it.stepId == "implement" }
            assertThat(blocker.details).describedAs("blocker of a $status run").isEqualTo("MAX_ITERATIONS_REACHED")
            assertThat(blocker.message).contains("reached its tool-call limit (50 iterations)")
            assertThat(result.allowedActions.none { it.type == WorkflowActionTypes.CONTINUE_AGENT })
                .describedAs("continue_agent on a $status run")
                .isTrue()
        }
    }

    private fun precheckEvidence(facts: Map<String, Any?>) = WorkflowEvidenceItem(
        evidenceId = "ev-precheck",
        namespaceId = namespace,
        workflowId = workflowId,
        stepId = null,
        kind = "workspace-precheck",
        outcome = "failed",
        source = mapOf("kind" to "factory-session-sequencer"),
        facts = facts,
        idempotencyKey = null,
        createdAt = null,
    )

    private fun outcomeManagedInstance() = WorkflowInstanceRecord(
        namespaceId = namespace,
        workflowId = workflowId,
        revision = 3,
        status = "active",
        creationCommandHash = null,
        instance = mapOf("status" to "running"),
        projection = mapOf("stepExecutions" to listOf(mapOf("executionId" to "exec-2", "stepId" to "code-review"))),
    )

    private fun pinnedAttempt(stepExecutionId: String?, status: AgentAttemptStatus = AgentAttemptStatus.FAILED) =
        attempt("case-r", status).copy(
            stepId = "code-review",
            failureCode = "FACTORY_STEP_RESULT_FAILED",
            contextEnvelope = stepExecutionId?.let {
                AttemptContextEnvelope(
                    organizationId = "org", workstreamId = "workstream", namespaceId = namespace,
                    workflowId = workflowId, stepId = "code-review", attemptNumber = 1, agentName = "agent",
                    briefHash = "brief", inputs = mapOf("stepExecutionId" to it),
                ).toJson()
            },
        )

    @Test
    fun `a failed attempt pinned to an older execution of an outcome-managed run yields no blocker once the step is replayed`() {
        stubBaseline(
            steps = listOf(mapOf("id" to "code-review", "status" to "pending", "executionId" to "exec-2")),
            workflowAttempts = listOf(pinnedAttempt("exec-1")),
            instance = outcomeManagedInstance(),
        )
        every { proxy.getRunCost(any(), reader) } returns null

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        assertThat(result.blockers.none { it.code == WorkflowBlockerCodes.ATTEMPT_FAILED && it.stepId == "code-review" }).isTrue()
        assertThat(result.allowedActions.none { it.type == WorkflowActionTypes.RETRY }).isTrue()
    }

    @Test
    fun `a failed attempt pinned to the current execution of an outcome-managed run keeps its blocker`() {
        stubBaseline(
            steps = listOf(mapOf("id" to "code-review", "status" to "failed", "executionId" to "exec-2")),
            workflowAttempts = listOf(pinnedAttempt("exec-2")),
            instance = outcomeManagedInstance(),
        )
        every { proxy.getRunCost(any(), reader) } returns null

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        assertThat(result.blockers.any { it.code == WorkflowBlockerCodes.ATTEMPT_FAILED && it.stepId == "code-review" }).isTrue()
    }

    @Test
    fun `a failed attempt without a frozen envelope keeps its blocker on an outcome-managed run`() {
        stubBaseline(
            steps = listOf(mapOf("id" to "code-review", "status" to "pending", "executionId" to "exec-2")),
            workflowAttempts = listOf(pinnedAttempt(null)),
            instance = outcomeManagedInstance(),
        )
        every { proxy.getRunCost(any(), reader) } returns null

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        assertThat(result.blockers.any { it.code == WorkflowBlockerCodes.ATTEMPT_FAILED && it.stepId == "code-review" }).isTrue()
    }

    @Test
    fun `a waiting_external step and its AGENT_IN_PROGRESS attempt are history while polling and yield no blocker`() {
        stubBaseline(
            steps = listOf(mapOf("id" to "code-review", "status" to "waiting_external", "executionId" to "exec-2")),
            workflowAttempts = listOf(
                attempt("case-p", AgentAttemptStatus.INDETERMINATE).copy(stepId = "code-review", failureCode = "AGENT_IN_PROGRESS"),
            ),
            instance = outcomeManagedInstance(),
        )
        every { proxy.getRunCost(any(), reader) } returns null

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        assertThat(result.blockers).isEmpty()
        assertThat(result.allowedActions).isEmpty()
    }

    @Test
    fun `an indeterminate attempt of another kind still blocks as an unknown runtime`() {
        stubBaseline(
            workflowAttempts = listOf(attempt("case-q", AgentAttemptStatus.INDETERMINATE).copy(failureCode = "AGENT_INDETERMINATE")),
        )
        every { proxy.getRunCost(any(), reader) } returns null

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        assertThat(result.blockers.map { it.code }).contains(WorkflowBlockerCodes.UNKNOWN_RUNTIME)
    }

    @Test
    fun `a paused real cost yields continue and stop actions fenced on the workflow revision`() {
        stubBaseline(
            revision = 5,
            workflowAttempts = listOf(attempt("case-1")),
            instance = WorkflowInstanceRecord(
                namespaceId = namespace,
                workflowId = workflowId,
                revision = 5,
                status = "active",
                creationCommandHash = null,
                instance = mapOf("controllerExecution" to mapOf("caseId" to "case-1", "actorId" to "creator-1")),
                projection = emptyMap(),
            ),
        )
        every { proxy.getRunCost("case-1", reader) } returns runCost("case-1", paused = true, threshold = 50.0)

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        verify(exactly = 1) { proxy.getRunCost("case-1", reader) }
        verify(exactly = 0) { proxy.getRunCost(any(), "creator-1") }
        verify(exactly = 0) { proxy.getRunCost(any(), null) }
        assertThat(result.blockers.map { it.code }).contains(WorkflowBlockerCodes.REAL_COST_PAUSED)
        val continueCost = result.allowedActions.single { it.type == WorkflowActionTypes.CONTINUE_COST }
        val stopCost = result.allowedActions.single { it.type == WorkflowActionTypes.STOP_COST }
        assertThat(continueCost.caseId).isEqualTo("case-1")
        assertThat(continueCost.expectedRevision).isEqualTo(5)
        assertThat(stopCost.caseId).isEqualTo("case-1")
        assertThat(stopCost.expectedRevision).isEqualTo(5)
    }

    @Test
    fun `no actions are emitted when the state does not allow them`() {
        stubBaseline(revision = 3, steps = listOf(mapOf("id" to "done", "status" to "completed")))

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        assertThat(result.allowedActions).isEmpty()
        assertThat(result.blockers).isEmpty()
    }

    @Test
    fun `a missing workflow yields a 404 workflow-not-found`() {
        every { repository.findProjection(scope, namespace, workflowId) } returns null
        every { repository.findInstance(scope, namespace, workflowId) } returns null

        assertThatThrownBy { service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader) }
            .isInstanceOf(FactoryException::class.java)
            .extracting { (it as FactoryException).errorCode }
            .isEqualTo("WORKFLOW_NOT_FOUND")
    }

    @Test
    fun `cost continue relays to AgentOS for every bound case`() {
        stubBaseline(revision = 3, workflowAttempts = listOf(attempt("case-1")))
        every { proxy.continueRunCost("case-1", 50.0, "actor-1") } returns true

        val result = service.continueRunCost(scope, namespace, workflowId, "actor-1", null, 50.0, 3)

        assertThat(result["operation"]).isEqualTo("continue")
        assertThat(result["caseIds"]).isEqualTo(listOf("case-1"))
        assertThat(result["updated"]).isEqualTo(1)
        verify(exactly = 1) { proxy.continueRunCost("case-1", 50.0, "actor-1") }
    }

    @Test
    fun `cost continue resolves the threshold from the run cost when omitted`() {
        stubBaseline(workflowAttempts = listOf(attempt("case-1")))
        every { proxy.getRunCost("case-1", "actor-1") } returns runCost("case-1", paused = true, threshold = 42.0)
        every { proxy.continueRunCost("case-1", 42.0, "actor-1") } returns true

        service.continueRunCost(scope, namespace, workflowId, "actor-1", null, null, null)

        verify(exactly = 1) { proxy.continueRunCost("case-1", 42.0, "actor-1") }
    }

    @Test
    fun `cost stop relays to AgentOS`() {
        stubBaseline(workflowAttempts = listOf(attempt("case-2")))
        every { proxy.stopRunCost("case-2", "actor-1") } returns true

        val result = service.stopRunCost(scope, namespace, workflowId, "actor-1", null, null)

        assertThat(result["operation"]).isEqualTo("stop")
        assertThat(result["updated"]).isEqualTo(1)
        verify(exactly = 1) { proxy.stopRunCost("case-2", "actor-1") }
    }

    @Test
    fun `a stale cost-control revision is rejected with REVISION_CONFLICT`() {
        stubBaseline(revision = 3, workflowAttempts = listOf(attempt("case-1")))

        assertThatThrownBy { service.stopRunCost(scope, namespace, workflowId, "actor-1", null, 2) }
            .isInstanceOf(FactoryException::class.java)
            .extracting { (it as FactoryException).errorCode }
            .isEqualTo("REVISION_CONFLICT")
    }

    @Test
    fun `a disabled proxy degrades every cost command to a clean 503`() {
        val disabled = WorkflowService(
            repository,
            evidenceRepository,
            interactionRepository,
            mockk<WorkflowSseHub>(relaxed = true),
        )

        assertThatThrownBy { disabled.continueRunCost(scope, namespace, workflowId, "actor-1", null, 50.0, null) }
            .isInstanceOf(UsageTrackingUnavailableException::class.java)
            .hasMessage("Usage tracking is disabled")
        assertThatThrownBy { disabled.stopRunCost(scope, namespace, workflowId, "actor-1", null, null) }
            .isInstanceOf(UsageTrackingUnavailableException::class.java)
            .hasMessage("Usage tracking is disabled")
    }

    @Test
    fun `an unreachable AgentOS on cost control degrades to a clean 503`() {
        stubBaseline(workflowAttempts = listOf(attempt("case-1")))
        every { proxy.stopRunCost("case-1", "actor-1") } throws
            io.whozoss.factory.proxy.AgentOsUnavailableException("connection refused")

        assertThatThrownBy { service.stopRunCost(scope, namespace, workflowId, "actor-1", null, null) }
            .isInstanceOf(UsageTrackingUnavailableException::class.java)
            .hasMessage("Usage tracking is disabled")
    }

    @Test
    fun `a workflow without a bound case cannot be cost-controlled`() {
        stubBaseline()

        assertThatThrownBy { service.stopRunCost(scope, namespace, workflowId, "actor-1", null, null) }
            .isInstanceOf(FactoryException::class.java)
            .extracting { (it as FactoryException).errorCode }
            .isEqualTo("NO_RUN_CASE")
    }

    // ------------------------------------------------------------------
    // WZ-36558: exhausted correction budget actions & blocker
    // ------------------------------------------------------------------

    private val correctionDefinition = WorkflowDefinitionRecord(
        workflowType = "wf",
        version = "1.0.0",
        definitionHash = "hash",
        definition = mapOf(
            "steps" to listOf(
                mapOf("id" to "design", "name" to "Design", "responsibility" to mapOf("kind" to "agent", "name" to "Architect")),
                mapOf("id" to "review", "name" to "Review", "dependsOn" to listOf("design"), "responsibility" to mapOf("kind" to "agent", "name" to "Reviewer")),
                mapOf("id" to "ci", "name" to "CI", "dependsOn" to listOf("design"), "responsibility" to mapOf("kind" to "code", "name" to "github-pr-checks")),
            ),
        ),
    )

    private fun stubExhausted(
        triggeringStepId: String = "review",
        runStatus: String = "waiting_human",
        correctionStatus: String = "waiting_human",
        interactionCycleId: String = "cycle-1",
    ) {
        val correction = mapOf(
            "cycleId" to "cycle-1",
            "status" to correctionStatus,
            "cycleNumber" to 2,
            "maxCycles" to 2,
            "triggeringStepId" to triggeringStepId,
            "returnTargetStepId" to "design",
        )
        val instance = WorkflowInstanceRecord(
            namespaceId = namespace,
            workflowId = workflowId,
            revision = 9,
            status = "active",
            creationCommandHash = null,
            instance = mapOf(
                "workflowType" to "wf",
                "definitionVersion" to "1.0.0",
                "definitionHash" to "hash",
                "status" to runStatus,
            ),
            projection = mapOf(
                "schemaVersion" to "2",
                "status" to runStatus,
                "steps" to emptyList<Any>(),
                "stepExecutions" to listOf(mapOf("executionId" to "exec-1", "stepId" to triggeringStepId)),
                "correction" to correction,
            ),
        )
        stubBaseline(
            revision = 4,
            interactions = listOf(
                HumanInteractionRecord(
                    "int-exhausted",
                    namespace,
                    workflowId,
                    triggeringStepId,
                    "correction_exhausted",
                    "waiting",
                    1,
                    mapOf("correction" to mapOf("cycleId" to interactionCycleId), "executionId" to "exec-1"),
                ),
            ),
            instance = instance,
        )
        every { repository.findDefinition(scope, "wf", "1.0.0") } returns correctionDefinition
    }

    @Test
    fun `an exhausted correction advertises continue and stop fenced on the instance revision and adds recheck_ci only for github-pr-checks`() {
        stubExhausted(triggeringStepId = "review")
        val agentResult = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)
        assertThat(agentResult.allowedActions.map { it.type })
            .containsExactly(WorkflowActionTypes.CONTINUE_CORRECTION, WorkflowActionTypes.STOP_CORRECTION)
        assertThat(agentResult.allowedActions).allSatisfy {
            assertThat(it.expectedRevision).isEqualTo(9)
            assertThat(it.interactionId).isEqualTo("int-exhausted")
            assertThat(it.stepId).isEqualTo("review")
        }
        val agentBlocker = agentResult.blockers.single { it.code == WorkflowBlockerCodes.WAITING_HUMAN_INTERACTION }
        assertThat(agentBlocker.details).isEqualTo("CORRECTION_EXHAUSTED")
        assertThat(agentBlocker.message).contains("2/2 cycles", "'review'", "returns to 'design'").doesNotContain("re-check CI")

        stubExhausted(triggeringStepId = "ci")
        val ciResult = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)
        assertThat(ciResult.allowedActions.map { it.type }).containsExactly(
            WorkflowActionTypes.CONTINUE_CORRECTION,
            WorkflowActionTypes.STOP_CORRECTION,
            WorkflowActionTypes.RECHECK_CI,
        )
        assertThat(ciResult.blockers.single { it.details == "CORRECTION_EXHAUSTED" }.message).contains("re-check CI")
    }

    @Test
    fun `correction actions are withheld without canReply on a sealed run or on a mismatched cycleId while the blocker remains`() {
        stubExhausted(triggeringStepId = "ci")
        val noReply = service.workflowActions(scope, namespace, workflowId, canReply = false, actorId = reader)
        assertThat(noReply.allowedActions).isEmpty()
        assertThat(noReply.blockers.map { it.details }).contains("CORRECTION_EXHAUSTED")

        stubExhausted(triggeringStepId = "ci", runStatus = "failed")
        assertThat(service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader).allowedActions).isEmpty()

        stubExhausted(triggeringStepId = "ci", interactionCycleId = "stale-cycle")
        assertThat(service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader).allowedActions).isEmpty()
    }

    // ------------------------------------------------------------------
    // #2116: a recorded checkpoint decision that the run has not applied yet
    // ------------------------------------------------------------------

    private val checkpointDefinition = WorkflowDefinitionRecord(
        workflowType = "wf",
        version = "1.0.0",
        definitionHash = "hash",
        definition = mapOf(
            "steps" to listOf(
                mapOf("id" to "plan", "name" to "Plan", "responsibility" to mapOf("kind" to "agent", "name" to "Planner")),
                mapOf(
                    "id" to "review", "name" to "Review", "dependsOn" to listOf("plan"),
                    "responsibility" to mapOf("kind" to "human", "name" to "Owner"),
                    "outcomeTransitions" to mapOf("fail" to mapOf("action" to "return", "target" to "plan")),
                ),
            ),
        ),
    )

    private fun closedGate(actionId: String, executionId: String = "exec-review") = HumanInteractionRecord(
        "gate-1", namespace, workflowId, "review", "checkpoint", "closed", 2,
        mapOf(
            "executionId" to executionId,
            "response" to mapOf("actionId" to actionId, "actorId" to "alice", "decidedAt" to "2026-01-01T10:00:00Z"),
        ),
    )

    /** A run whose `review` gate was answered, while the persisted step state is still `waiting_human`. */
    private fun stubDecided(gate: HumanInteractionRecord?, stepStatus: String = "waiting_human") {
        val instance = WorkflowInstanceRecord(
            namespaceId = namespace, workflowId = workflowId, revision = 5, status = "active", creationCommandHash = null,
            instance = mapOf("workflowType" to "wf", "definitionVersion" to "1.0.0", "definitionHash" to "hash", "status" to "running"),
            projection = mapOf("schemaVersion" to "2", "status" to "running", "steps" to emptyList<Any>()),
        )
        stubBaseline(
            revision = 5,
            steps = listOf(
                mapOf("id" to "plan", "status" to "completed", "responsibility" to mapOf("kind" to "agent", "name" to "Planner")),
                mapOf("id" to "review", "status" to stepStatus, "responsibility" to mapOf("kind" to "human", "name" to "Owner")),
            ),
            instance = instance,
        )
        every { repository.findDefinition(scope, "wf", "1.0.0") } returns checkpointDefinition
        every { repository.findStepStates(scope, namespace, workflowId) } returns listOf(
            WorkflowStepStateRecord(namespace, workflowId, "plan", 1, "completed", mapOf("execution" to mapOf("executionId" to "exec-plan"))),
            WorkflowStepStateRecord(namespace, workflowId, "review", 1, stepStatus, mapOf("execution" to mapOf("executionId" to "exec-review"))),
        )
        every { interactionRepository.list(scope, namespace, workflowId, false) } returns listOfNotNull(gate)
    }

    @Test
    fun `a closed gate whose step is still waiting exposes a read-only processing blocker and no reply action`() {
        stubDecided(closedGate("approve"))

        val result = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)

        assertThat(result.allowedActions.none { it.type == WorkflowActionTypes.REPLY }).isTrue()
        val processing = result.blockers.single { it.code == WorkflowBlockerCodes.PROCESSING_HUMAN_DECISION }
        assertThat(processing.stepId).isEqualTo("review")
        assertThat(processing.decision?.actionId).isEqualTo("approve")
        assertThat(processing.decision?.actorId).isEqualTo("alice")
        assertThat(processing.decision?.decidedAt).isEqualTo("2026-01-01T10:00:00Z")
        assertThat(processing.decision?.targetStepId).isNull()
        // It replaces the generic "waiting for a human" line instead of stacking on it.
        assertThat(result.blockers.none { it.code == WorkflowBlockerCodes.WAITING_HUMAN_INTERACTION }).isTrue()
    }

    @Test
    fun `a Reject on a step that sends work back names the target step`() {
        stubDecided(closedGate("reject"))

        val processing = service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader)
            .blockers.single { it.code == WorkflowBlockerCodes.PROCESSING_HUMAN_DECISION }

        assertThat(processing.decision?.actionId).isEqualTo("reject")
        assertThat(processing.decision?.targetStepId).isEqualTo("plan")
    }

    @Test
    fun `no processing blocker once the step is resolved or when the closed gate belongs to an older execution`() {
        stubDecided(closedGate("approve"), stepStatus = "completed")
        assertThat(service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader).blockers)
            .noneMatch { it.code == WorkflowBlockerCodes.PROCESSING_HUMAN_DECISION }

        // After a send-back the gate runs again: the answer of the previous execution must not show as pending.
        stubDecided(closedGate("reject", executionId = "exec-previous"))
        assertThat(service.workflowActions(scope, namespace, workflowId, canReply = true, actorId = reader).blockers)
            .noneMatch { it.code == WorkflowBlockerCodes.PROCESSING_HUMAN_DECISION }
    }
}
