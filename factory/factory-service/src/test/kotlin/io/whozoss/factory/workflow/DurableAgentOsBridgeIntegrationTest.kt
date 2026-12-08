package io.whozoss.factory.workflow

import io.mockk.every
import io.mockk.mockk
import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.AgentOsExecutionVerdict
import io.whozoss.factory.adapter.agentos.AgentOsObservationResult
import io.whozoss.factory.adapter.agentos.CaseEventView
import io.whozoss.factory.adapter.agentos.CaseHandle
import io.whozoss.factory.adapter.agentos.TurnToken
import io.whozoss.factory.adapter.agentos.VerdictDeriver
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.IdempotencyKeyCollisionException
import io.whozoss.factory.agentattempt.persistence.AgentStepAttemptRepository
import io.whozoss.factory.agentattempt.service.AgentStepResultService
import io.whozoss.factory.agentattempt.service.BridgeRecoveryWorker
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.capability.CapabilityExecutionService
import io.whozoss.factory.capability.CapabilityResolver
import io.whozoss.factory.environment.domain.WorkEnvironment
import io.whozoss.factory.environment.persistence.WorkEnvironmentRepository
import io.whozoss.factory.workflow.domain.ControllerExecutionInput
import io.whozoss.factory.workflow.domain.ControllerRequestInput
import io.whozoss.factory.workflow.domain.ResponsibilityKind
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.WorkflowStartCommand
import io.whozoss.factory.workflow.domain.WorkflowStatuses
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import io.whozoss.factory.workflow.domain.WorkflowStepResponsibility
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.SessionRunService
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.client.ResourceAccessException
import tools.jackson.databind.ObjectMapper
import java.io.IOException
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Integration tests of the durable AgentOS-Factory bridge (Lot C / étapes 3, 6, 7).
 *
 * The bridge is exercised through the REAL Spring beans
 * ([DurableAgentAttemptService], [WorkflowRepository], evidence/interaction
 * repositories, the autowired [PlatformTransactionManager]) and a stateful fake
 * [AgentOsExecutionAdapter], so the whole orchestration — short claim transaction,
 * untransacted remote turn, short finalize transaction — runs exactly as in
 * production.
 *
 * Acceptance criteria validated:
 *  - A blocks/fails/waiting-human ⇒ B never starts;
 *  - A succeeds with an identifiable output ⇒ B starts once, receiving exactly
 *    that durable output (never the last free message);
 *  - two concurrent executions ⇒ one single attempt owns the execution;
 *  - a crash after case creation (before local persistence) recovers and reattaches
 *    the case;
 *  - a crash after the message was accepted (before the HTTP response) never sends
 *    a second turn (idempotence by attemptId);
 *  - a turn longer than the Neo4j transaction timeout runs with no open transaction.
 */
class DurableAgentOsBridgeIntegrationTest : Neo4jDomainIntegrationTest() {
    @Autowired
    private lateinit var workflowService: WorkflowService

    @Autowired
    private lateinit var workflowRepository: WorkflowRepository

    @Autowired
    private lateinit var evidenceRepository: WorkflowEvidenceRepository

    @Autowired
    private lateinit var interactionRepository: HumanInteractionRepository

    @Autowired
    private lateinit var attemptRepository: AgentStepAttemptRepository

    @Autowired
    private lateinit var durableAgentAttemptService: DurableAgentAttemptService

    @Autowired
    private lateinit var workEnvironmentRepository: WorkEnvironmentRepository

    @Autowired
    private lateinit var sseHub: WorkflowSseHub

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var agentStepResultService: AgentStepResultService

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    @TempDir
    lateinit var repoRoot: Path

    private val namespace = "2b6f8d2f-8d1a-4f0e-9b6e-agentos-bridge"

    private fun isolatedWorkflowId(base: String): String = "$base-${UUID.randomUUID()}"

    private fun caseSteps(
        workflowId: String,
        vararg stepIds: String,
    ): Map<String, String> = stepIds.associateBy { CapabilityExecutionService.stableCaseId(workflowId, it) }

    // ----- fixtures ------------------------------------------------------

    private fun stepJson(
        id: String,
        kind: String,
        name: String,
        dependsOn: List<String>,
    ): Map<String, Any?> =
        linkedMapOf(
            "id" to id,
            "name" to "Step $id",
            "responsibility" to mapOf("kind" to kind, "name" to name),
            "dependsOn" to dependsOn,
        )

    private fun startSession(
        workflowType: String,
        workflowId: String,
        steps: List<Map<String, Any?>>,
    ) {
        val raw =
            linkedMapOf<String, Any?>(
                "schemaVersion" to "1",
                "workflowType" to workflowType,
                "version" to "1.0.0",
                "title" to "Session $workflowType",
                "steps" to steps,
            )
        val valid = WorkflowDefinitionValidator.validate(raw) as WorkflowDefinitionValidation.Valid
        workflowService.registerDefinition(
            scope,
            WorkflowDefinitionRecord(
                workflowType = workflowType,
                version = "1.0.0",
                definitionHash = hashWorkflowDefinition(valid.definition),
                definition = valid.definition,
            ),
        )
        workflowService.start(
            scope,
            namespace,
            WorkflowStartCommand(workflowId = workflowId, workflowType = workflowType, title = "Session $workflowType"),
            ControllerExecutionInput(
                runtimeId = "test-runtime",
                kind = "agentos",
                agentId = "runner",
                namespaceId = namespace,
            ),
        )
    }

    private fun statusOf(
        workflowId: String,
        stepId: String,
    ): String = workflowRepository.findStepStates(scope, namespace, workflowId).first { it.stepId == stepId }.status

    @Suppress("UNCHECKED_CAST")
    private fun projectedStep(
        workflowId: String,
        stepId: String,
    ): Map<String, Any?> {
        val projection = workflowService.getProjection(scope, namespace, workflowId)["projection"] as Map<String, Any?>
        return (projection["steps"] as List<Map<String, Any?>>).first { it["id"] == stepId }
    }

    private fun agentStep(
        id: String,
        dependsOn: List<String> = emptyList(),
    ): WorkflowStepDefinition =
        WorkflowStepDefinition(
            id,
            "Step $id",
            WorkflowStepResponsibility(ResponsibilityKind.AGENT, "architect"),
            dependsOn,
        )

    private fun bridgeService(
        adapter: AgentOsExecutionAdapter,
        leaseTtlMs: Long? = 3_600_000L,
        environments: WorkEnvironmentRepository? = null,
        resultService: AgentStepResultService? = null,
    ): CapabilityExecutionService =
        CapabilityExecutionService(
            CapabilityResolver(),
            workflowRepository,
            evidenceRepository,
            interactionRepository,
            attemptRepository,
            agentStepResultService = resultService,
            transactionManager = transactionManager,
            durableAgentAttemptService = durableAgentAttemptService,
            agentOsExecutionAdapter = adapter,
            agentLeaseTtlMs = leaseTtlMs,
            workEnvironmentRepository = environments,
        )

    private fun sessionRunner(
        adapter: AgentOsExecutionAdapter,
        leaseTtlMs: Long? = 3_600_000L,
        resultService: AgentStepResultService? = null,
    ): SessionRunService =
        SessionRunService(
            workflowRepository,
            evidenceRepository,
            interactionRepository,
            bridgeService(adapter, leaseTtlMs, resultService = resultService),
            sseHub,
            oracleDefinitionRegistry = null,
            oracleExecutionService = null,
            transactionManager = transactionManager,
        )

    // ----- fake adapter --------------------------------------------------

    private data class StartTurn(
        val caseId: String,
        val persona: String,
        val brief: String,
        val attemptId: String,
    )

    /**
     * Stateful fake of the AgentOS execution boundary. It records every start
     * turn, remembers the cases it created (so a re-run recovers them), and
     * resolves each deterministic case id through the mapping supplied by the test.
     */
    private open inner class FakeAdapter(
        private val stepByCaseId: Map<String, String>,
        private val verdictFor: (String) -> AgentOsExecutionVerdict,
    ) : AgentOsExecutionAdapter {
        val startTurns = CopyOnWriteArrayList<StartTurn>()
        val createCalls = AtomicInteger()
        val observeCalls = AtomicInteger()
        val reconcileCalls = AtomicInteger()
        val startedInTransaction = AtomicBoolean(false)
        val observedInTransaction = AtomicBoolean(false)
        private val knownCases = ConcurrentHashMap.newKeySet<String>()
        private val recovered = ConcurrentHashMap.newKeySet<String>()

        /** Pre-registers a case as if it had been created by a crashed prior run. */
        fun preSeedCase(caseId: String) {
            knownCases.add(caseId)
        }

        protected fun stepOf(caseId: String): String = requireNotNull(stepByCaseId[caseId]) { "Unknown AgentOS case id: $caseId" }

        override fun createOrRecoverExecution(
            namespaceId: String,
            workflowId: String,
            stepId: String,
            externalUserId: String?,
            attemptId: String,
            capabilityToken: String?,
            caseId: String,
            parentCaseId: String?,
        ): CaseHandle {
            createCalls.incrementAndGet()
            val alreadyKnown = !knownCases.add(caseId)
            if (alreadyKnown) recovered.add(caseId)
            return CaseHandle(caseId = caseId, namespaceId = namespaceId, recovered = alreadyKnown)
        }

        open override fun startTurn(
            caseId: String,
            persona: String,
            brief: String,
            externalUserId: String?,
            attemptId: String,
            capabilityToken: String?,
        ) {
            if (TransactionSynchronizationManager.isActualTransactionActive()) startedInTransaction.set(true)
            startTurns.add(StartTurn(caseId, persona, brief, attemptId))
        }

        override fun observeTurn(
            caseId: String,
            attemptId: String,
            timeoutMs: Long,
        ): AgentOsExecutionVerdict {
            observeCalls.incrementAndGet()
            if (TransactionSynchronizationManager.isActualTransactionActive()) observedInTransaction.set(true)
            return verdictFor(stepOf(caseId))
        }

        override fun observeTurn(
            caseId: String,
            attemptId: String,
            timeoutMs: Long,
            onIntermediateVerdict: (AgentOsExecutionVerdict.WaitingHuman) -> Unit,
            onAnswerObserved: (CaseEventView) -> Unit,
        ): AgentOsExecutionVerdict {
            val verdict = observeTurn(caseId, attemptId, timeoutMs)
            if (verdict is AgentOsExecutionVerdict.WaitingHuman) onIntermediateVerdict(verdict)
            return verdict
        }

        override fun reconcile(caseId: String): AgentOsExecutionVerdict {
            reconcileCalls.incrementAndGet()
            return verdictFor(stepOf(caseId))
        }

        override fun interrupt(
            caseId: String,
            reason: String,
        ) = Unit

        override fun kill(caseId: String) = Unit
    }

    // ----- 1. A fails ⇒ B never starts ----------------------------------

    @Test
    fun `a failed agent step blocks B and B never starts`() {
        val workflowId = isolatedWorkflowId("wf-bridge-fail")
        startSession(
            "bridge-fail",
            workflowId,
            listOf(stepJson("A", "agent", "architect", emptyList()), stepJson("B", "agent", "architect", listOf("A"))),
        )
        val caseB = CapabilityExecutionService.stableCaseId(workflowId, "B")
        val adapter =
            FakeAdapter(caseSteps(workflowId, "A", "B")) { stepId ->
                if (stepId == "A") {
                    AgentOsExecutionVerdict.Failed("AGENT_CASE_ERROR", "boom")
                } else {
                    AgentOsExecutionVerdict.Succeeded(emptyMap())
                }
            }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.FAILED)
        assertThat(statusOf(workflowId, "A")).isEqualTo(WorkflowStatuses.FAILED)
        assertThat(statusOf(workflowId, "B")).isEqualTo(WorkflowStatuses.BLOCKED)
        assertThat(adapter.startTurns.map { it.caseId }).doesNotContain(caseB)
    }

    // ----- 2. A waits human ⇒ B never starts -----------------------------

    @Test
    fun `an agent step waiting for a human suspends the session and B never starts`() {
        val workflowId = isolatedWorkflowId("wf-bridge-human")
        startSession(
            "bridge-human",
            workflowId,
            listOf(stepJson("A", "agent", "architect", emptyList()), stepJson("B", "agent", "architect", listOf("A"))),
        )
        val caseB = CapabilityExecutionService.stableCaseId(workflowId, "B")
        val adapter =
            FakeAdapter(caseSteps(workflowId, "A", "B")) { stepId ->
                if (stepId == "A") {
                    AgentOsExecutionVerdict.WaitingHuman("question-1", "Which port?")
                } else {
                    AgentOsExecutionVerdict.Succeeded(emptyMap())
                }
            }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.WAITING_HUMAN)
        assertThat(statusOf(workflowId, "A")).isEqualTo(WorkflowStatuses.WAITING_HUMAN)
        assertThat(statusOf(workflowId, "B")).isEqualTo(WorkflowStatuses.PENDING)
        assertThat(adapter.startTurns.map { it.caseId }).doesNotContain(caseB)
    }

    // ----- 3. A succeeds with an identifiable output ⇒ B receives it -----

    @Test
    fun `a successful agent step releases B which receives exactly A's persisted output`() {
        val workflowId = isolatedWorkflowId("wf-bridge-success")
        startSession(
            "bridge-success",
            workflowId,
            listOf(stepJson("A", "agent", "architect", emptyList()), stepJson("B", "agent", "architect", listOf("A"))),
        )
        val outputs = mapOf("artifactHash" to "sha256:1234", "summary" to "Build OK")
        val caseB = CapabilityExecutionService.stableCaseId(workflowId, "B")
        val adapter =
            object : FakeAdapter(caseSteps(workflowId, "A", "B"), { stepId ->
                if (stepId == "A") {
                    AgentOsExecutionVerdict.Succeeded(outputs)
                } else {
                    AgentOsExecutionVerdict.Succeeded(
                        emptyMap(),
                    )
                }
            }) {
                var projectedRunningAtRemoteStart = false

                override fun startTurn(
                    caseId: String,
                    persona: String,
                    brief: String,
                    externalUserId: String?,
                    attemptId: String,
                    capabilityToken: String?,
                ) {
                    projectedRunningAtRemoteStart =
                        projectedStep(workflowId, stepOf(caseId))["status"] == WorkflowStatuses.RUNNING
                    super.startTurn(caseId, persona, brief, externalUserId, attemptId, capabilityToken)
                }
            }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(statusOf(workflowId, "A")).isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(statusOf(workflowId, "B")).isEqualTo(WorkflowStatuses.COMPLETED)

        // A's structured outputs are durably persisted as `agent-result` evidence.
        val aResult =
            evidenceRepository
                .list(scope, namespace, workflowId, "A")
                .single { it.kind == "agent-result" }
        assertThat(aResult.outcome).isEqualTo("pass")
        assertThat(aResult.facts["outputs"]).isEqualTo(outputs)

        // B started exactly once and its brief was built from A's PERSISTED outputs.
        val bTurns = adapter.startTurns.filter { it.caseId == caseB }
        assertThat(bTurns).hasSize(1)
        assertThat(bTurns.single().brief)
            .contains("sha256:1234")
            .contains("Build OK")
        assertThat(adapter.startedInTransaction.get()).isFalse()
        assertThat(adapter.observedInTransaction.get()).isFalse()
        assertThat(adapter.projectedRunningAtRemoteStart).isTrue()
    }

    @Test
    fun `governed agent step persists and sends the exact composed controller request brief`() {
        val workflowId = isolatedWorkflowId("wf-bridge-controller-request")
        val requestText = "Implement the persisted engineer request without widening scope."
        val raw =
            linkedMapOf<String, Any?>(
                "schemaVersion" to "1",
                "workflowType" to "bridge-controller-request",
                "version" to "1.0.0",
                "title" to "Controller request brief",
                "steps" to listOf(stepJson("A", "agent", "architect", emptyList())),
            )
        val valid = WorkflowDefinitionValidator.validate(raw) as WorkflowDefinitionValidation.Valid
        workflowService.registerDefinition(
            scope,
            WorkflowDefinitionRecord(
                workflowType = "bridge-controller-request",
                version = "1.0.0",
                definitionHash = hashWorkflowDefinition(valid.definition),
                definition = valid.definition,
            ),
        )
        workflowService.start(
            scope,
            namespace,
            WorkflowStartCommand(
                workflowId = workflowId,
                workflowType = "bridge-controller-request",
                title = "Controller request brief",
                controllerRequest =
                    ControllerRequestInput(
                        requestText,
                        namespace,
                        "2026-01-01T00:00:00Z",
                        "engineer",
                        "factory-cockpit",
                    ),
            ),
            ControllerExecutionInput(
                runtimeId = "test-runtime",
                kind = "agentos",
                agentId = "runner",
                namespaceId = namespace,
            ),
        )
        val adapter = FakeAdapter(caseSteps(workflowId, "A")) { AgentOsExecutionVerdict.Succeeded(emptyMap()) }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        val brief = adapter.startTurns.single().brief
        assertThat(brief)
            .contains("## User request")
            .contains(requestText)
            .contains("## Current step")
            .contains("Id: A")
            .contains("Role: architect")
            .contains("Scope: Work only on this step.")
            .contains("kind 'run-brief'")
            .contains("Objectif, Périmètre et exclusions, Critères, Contraintes, Questions ouvertes")
            .contains("Do not invent criteria")
            .contains("Do not submit FAIL merely because clarification is needed")
            .contains("If queryUser is unavailable, do not bypass clarification")
            .contains("Analysis or design")
            .contains("Implementation")
            .contains("Review")
        val attempt =
            durableAgentAttemptService.find(
                scope,
                namespace,
                workflowId,
                "A",
                CapabilityExecutionService.stableAttemptId(workflowId, "A"),
            )
        assertThat(attempt!!.brief).isEqualTo(brief)
        assertThat(brief.split(requestText)).hasSize(2)
    }

    @Test
    fun `downstream brief keeps the structured run brief artifact from its dependency`() {
        val workflowId = isolatedWorkflowId("wf-bridge-run-brief")
        startSession(
            "bridge-run-brief",
            workflowId,
            listOf(stepJson("A", "agent", "architect", emptyList()), stepJson("B", "agent", "architect", listOf("A"))),
        )
        val runBrief =
            mapOf(
                "kind" to "run-brief",
                "encoding" to "markdown",
                "content" to "# Objectif\nComprendre l'incident.\n# Questions ouvertes\n- Quel environnement ?",
            )
        val adapter =
            FakeAdapter(caseSteps(workflowId, "A", "B")) { stepId ->
                if (stepId == "A") {
                    AgentOsExecutionVerdict.Succeeded(mapOf("artifacts" to listOf(runBrief)))
                } else {
                    AgentOsExecutionVerdict.Succeeded(emptyMap())
                }
            }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        val downstreamBrief =
            adapter.startTurns.single { it.caseId == CapabilityExecutionService.stableCaseId(workflowId, "B") }.brief
        assertThat(downstreamBrief)
            .contains("run-brief")
            .contains("Comprendre l'incident")
            .contains("Consume the structured dependency inputs and the run-brief handoff above")
            .contains("Preserve every run-brief artifact received from direct dependencies unchanged")
    }

    @Test
    fun `run brief handoff survives an intermediate step that does not repeat the artifact`() {
        val workflowId = isolatedWorkflowId("wf-bridge-transitive-run-brief")
        startSession(
            "bridge-transitive-run-brief",
            workflowId,
            listOf(
                stepJson("A", "agent", "architect", emptyList()),
                stepJson("B", "agent", "architect", listOf("A")),
                stepJson("C", "agent", "architect", listOf("B")),
            ),
        )
        val runBrief =
            mapOf(
                "kind" to "run-brief",
                "encoding" to "markdown",
                "content" to "# Objectif\nPréserver le cadrage transitif.",
            )
        val adapter =
            FakeAdapter(caseSteps(workflowId, "A", "B", "C")) { stepId ->
                when (stepId) {
                    "A" -> AgentOsExecutionVerdict.Succeeded(mapOf("artifacts" to listOf(runBrief)))
                    "B" -> AgentOsExecutionVerdict.Succeeded(mapOf("summary" to "intermediate output without artifacts"))
                    else -> AgentOsExecutionVerdict.Succeeded(emptyMap())
                }
            }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        val cBrief =
            adapter.startTurns.single { it.caseId == CapabilityExecutionService.stableCaseId(workflowId, "C") }.brief
        assertThat(cBrief)
            .contains("Run brief handoff")
            .contains("Préserver le cadrage transitif")
    }

    @Test
    fun `a run brief from an independent branch is not injected into another branch`() {
        val workflowId = isolatedWorkflowId("wf-bridge-isolated-run-brief")
        // A single entry agent step (Lot B requires exactly one) fans out into two
        // sibling branches X and B; the run-brief produced by X must not leak into B.
        startSession(
            "bridge-isolated-run-brief",
            workflowId,
            listOf(
                stepJson("A", "agent", "architect", emptyList()),
                stepJson("X", "agent", "architect", listOf("A")),
                stepJson("B", "agent", "architect", listOf("A")),
            ),
        )
        val branchXBrief =
            mapOf(
                "kind" to "run-brief",
                "encoding" to "markdown",
                "content" to "# Objectif\nSecret framing from independent branch X.",
            )
        val adapter =
            FakeAdapter(caseSteps(workflowId, "A", "X", "B")) { stepId ->
                when (stepId) {
                    "A" -> AgentOsExecutionVerdict.Succeeded(mapOf("summary" to "root output"))
                    "X" -> AgentOsExecutionVerdict.Succeeded(mapOf("artifacts" to listOf(branchXBrief)))
                    else -> AgentOsExecutionVerdict.Succeeded(emptyMap())
                }
            }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        val bBrief =
            adapter.startTurns.single { it.caseId == CapabilityExecutionService.stableCaseId(workflowId, "B") }.brief
        assertThat(bBrief).doesNotContain("Secret framing from independent branch X")
        assertThat(bBrief).doesNotContain("Run brief handoff")
    }

    @Test
    fun `Gitay receives a Factory-derived branch and a closed Git mission`() {
        val workflowId = isolatedWorkflowId("wf-gitay-brief")
        startSession(
            "gitay-brief",
            workflowId,
            listOf(
                stepJson("A", "agent", "Architect", emptyList()),
                stepJson("G", "agent", "Gitay", listOf("A")),
            ),
        )
        val adapter = FakeAdapter(caseSteps(workflowId, "A", "G")) { AgentOsExecutionVerdict.Succeeded(emptyMap()) }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot, ticket = "WZ-35278")

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        val brief =
            adapter.startTurns.single { it.caseId == CapabilityExecutionService.stableCaseId(workflowId, "G") }.brief
        assertThat(brief)
            .contains("Expected branch (authoritative, selected by Factory): work/forge/WZ-35278")
            .contains("GIT__git_status and GIT__git_create_branch")
            .contains("An initially detached HEAD is normal")
            .contains("create the expected branch from that commit")
            .contains("final HEAD equals initial HEAD")
            .contains("final HEAD is attached to that branch")
            .contains("A final detached HEAD")
            .contains("structured FAIL")
            .contains("Do not infer success from prose")
            .contains("Forbidden: file edits, add, commit, push, fetch, stash, reset, merge, branch deletion")
            .doesNotContain("choose a branch")
            .doesNotContain("Inputs:")
    }

    @Test
    fun `Gitay receives a Factory-derived branch for a GitHub issue ticket`() {
        val workflowId = isolatedWorkflowId("wf-gitay-gh-issue")
        startSession(
            "gitay-gh-issue",
            workflowId,
            listOf(
                stepJson("A", "agent", "Architect", emptyList()),
                stepJson("G", "agent", "Gitay", listOf("A")),
            ),
        )
        val adapter = FakeAdapter(caseSteps(workflowId, "A", "G")) { AgentOsExecutionVerdict.Succeeded(emptyMap()) }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot, ticket = "#1731")

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        val brief =
            adapter.startTurns.single { it.caseId == CapabilityExecutionService.stableCaseId(workflowId, "G") }.brief
        assertThat(brief).contains("Expected branch (authoritative, selected by Factory): work/forge/1731")
    }

    @Test
    fun `Gitay branch fallback is deterministic and not model-selected`() {
        val workflowId = isolatedWorkflowId("wf-gitay-fallback")
        startSession(
            "gitay-fallback",
            workflowId,
            listOf(stepJson("A", "agent", "Architect", emptyList()), stepJson("G", "agent", "Gitay", listOf("A"))),
        )
        val adapter = FakeAdapter(caseSteps(workflowId, "A", "G")) { AgentOsExecutionVerdict.Succeeded(emptyMap()) }

        sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        val brief =
            adapter.startTurns.single { it.caseId == CapabilityExecutionService.stableCaseId(workflowId, "G") }.brief
        assertThat(brief).contains("Expected branch (authoritative, selected by Factory): work/forge/$workflowId")
    }

    // ----- 3b. Reservation BEFORE case creation; caseId BEFORE the turn ----

    /**
     * Reqs 3 & 4 attestation: the durable attempt is idempotently reserved
     * BEFORE the AgentOS case is created, and the `caseId` is persisted on the
     * attempt BEFORE the useful work (the turn brief) is dispatched.
     */
    @Test
    fun `the attempt is reserved before case creation and the caseId is persisted before the turn is sent`() {
        val workflowId = isolatedWorkflowId("wf-bridge-reserve-order")
        startSession("bridge-reserve-order", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val attemptId = CapabilityExecutionService.stableAttemptId(workflowId, "A")
        val expectedCaseId = CapabilityExecutionService.stableCaseId(workflowId, "A")
        var statusAtCaseCreation: AgentAttemptStatus? = null
        var statusAtStartTurn: AgentAttemptStatus? = null
        var caseIdAtStartTurn: String? = null
        val adapter =
            object : FakeAdapter(caseSteps(workflowId, "A"), { AgentOsExecutionVerdict.Succeeded(emptyMap()) }) {
                override fun createOrRecoverExecution(
                    namespaceId: String,
                    workflowId: String,
                    stepId: String,
                    externalUserId: String?,
                    attemptId: String,
                    capabilityToken: String?,
                    caseId: String,
                    parentCaseId: String?,
                ): CaseHandle {
                    // Req 3: at the very first AgentOS case creation, the durable
                    // attempt already exists AND is reserved (claimed), not pending.
                    statusAtCaseCreation =
                        durableAgentAttemptService
                            .find(
                                scope,
                                namespace,
                                workflowId,
                                "A",
                                CapabilityExecutionService.stableAttemptId(workflowId, "A"),
                            )?.status
                    return super.createOrRecoverExecution(
                        namespaceId,
                        workflowId,
                        stepId,
                        externalUserId,
                        attemptId,
                        capabilityToken,
                        caseId,
                        parentCaseId,
                    )
                }

                override fun startTurn(
                    caseId: String,
                    persona: String,
                    brief: String,
                    externalUserId: String?,
                    attemptId: String,
                    capabilityToken: String?,
                ) {
                    // Req 4: at the instant the useful work is dispatched, the
                    // deterministic caseId is already persisted on the attempt and
                    // the attempt is durably marked `starting`.
                    val attempt =
                        durableAgentAttemptService.find(
                            scope,
                            namespace,
                            workflowId,
                            "A",
                            CapabilityExecutionService.stableAttemptId(workflowId, "A"),
                        )
                    statusAtStartTurn = attempt?.status
                    caseIdAtStartTurn = attempt?.caseId
                    super.startTurn(caseId, persona, brief, externalUserId, attemptId, capabilityToken)
                }
            }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(adapter.createCalls.get()).isEqualTo(1)
        assertThat(adapter.startTurns).hasSize(1)
        assertThat(statusAtCaseCreation).isEqualTo(AgentAttemptStatus.CLAIMING)
        assertThat(statusAtStartTurn).isEqualTo(AgentAttemptStatus.STARTING)
        assertThat(caseIdAtStartTurn).isEqualTo(expectedCaseId)
        val attempt = durableAgentAttemptService.find(scope, namespace, workflowId, "A", attemptId)
        assertThat(attempt!!.caseId).isEqualTo(expectedCaseId)
    }

    // ----- 3c. Reservation binds the attempt to its work environment -------

    /**
     * Req 8 attestation: reserving the attempt captures the
     * `environmentRef` and the expected environment revision of the work
     * environment the workflow runs against.
     */
    @Test
    fun `a reserved attempt is bound to the workflow work environment and its expected revision`() {
        val workflowId = isolatedWorkflowId("wf-bridge-env-link")
        startSession("bridge-env-link", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val environment =
            workEnvironmentRepository.insert(
                scope,
                WorkEnvironment(
                    organizationId = scope.organizationId,
                    workstreamId = scope.workstreamId,
                    environmentId = "env-${UUID.randomUUID()}",
                    workUnitId = "wu-1",
                    workflowId = workflowId,
                    namespaceId = namespace,
                    repoRoot = repoRoot.toString(),
                    integrationBranch = "main",
                    branch = "wu/wu-1",
                    worktreePath = repoRoot.resolve("worktree").toString(),
                    createdBy = "test",
                ),
            )
        val adapter = FakeAdapter(caseSteps(workflowId, "A")) { AgentOsExecutionVerdict.Succeeded(emptyMap()) }

        val result =
            bridgeService(adapter, environments = workEnvironmentRepository)
                .resolveAndRecord(scope, namespace, workflowId, agentStep("A"), repoRoot)

        assertThat(result.outcome).isInstanceOf(io.whozoss.factory.capability.CapabilityOutcome.AgentCompleted::class.java)
        val attempt =
            durableAgentAttemptService.find(
                scope,
                namespace,
                workflowId,
                "A",
                CapabilityExecutionService.stableAttemptId(workflowId, "A"),
            )
        assertThat(attempt!!.environmentRef).isEqualTo(environment.environmentId)
        assertThat(attempt.expectedEnvironmentRevision).isEqualTo(environment.revision)
    }

    // ----- 4. Two concurrent executions ⇒ one attempt owns it ------------

    @Test
    fun `two concurrent executions yield exactly one owning attempt and one turn`() {
        val workflowId = isolatedWorkflowId("wf-bridge-concurrency")
        startSession("bridge-concurrency", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val adapter = FakeAdapter(caseSteps(workflowId, "A")) { AgentOsExecutionVerdict.Succeeded(emptyMap()) }
        val service = bridgeService(adapter)
        val step = agentStep("A")
        val gate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures =
                (1..2).map {
                    pool.submit<Any> {
                        gate.await()
                        service.resolveAndRecord(scope, namespace, workflowId, step, repoRoot)
                    }
                }
            gate.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        // The atomic durable claim lets exactly one attempt own the execution.
        assertThat(adapter.startTurns).hasSize(1)
        assertThat(adapter.observeCalls.get()).isEqualTo(1)
    }

    // ----- 5. Crash after case creation ⇒ case recovered and reattached ---

    @Test
    fun `a case created before local persistence is recovered and reattached on replay`() {
        val workflowId = isolatedWorkflowId("wf-bridge-recovery")
        startSession("bridge-recovery", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val caseId = CapabilityExecutionService.stableCaseId(workflowId, "A")
        val adapter =
            FakeAdapter(
                caseSteps(
                    workflowId,
                    "A",
                ),
            ) { AgentOsExecutionVerdict.Succeeded(mapOf("summary" to "recovered")) }
        // The AgentOS case already exists (created by the crashed prior run).
        adapter.preSeedCase(caseId)

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        // The very same case was recovered (no duplicate creation), and the turn ran on it.
        assertThat(adapter.startTurns.map { it.caseId }).containsExactly(caseId)
        assertThat(adapter.startTurns.single().attemptId)
            .isEqualTo(CapabilityExecutionService.stableAttemptId(workflowId, "A"))
        val attempt =
            durableAgentAttemptService.find(
                scope,
                namespace,
                workflowId,
                "A",
                CapabilityExecutionService.stableAttemptId(workflowId, "A"),
            )
        assertThat(attempt!!.status).isEqualTo(AgentAttemptStatus.SUCCEEDED)
    }

    // ----- 6. Crash after message accepted ⇒ no second turn --------------

    @Test
    fun `a crash after the message was accepted never sends a second turn`() {
        val workflowId = isolatedWorkflowId("wf-bridge-idempotence")
        startSession("bridge-idempotence", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val attemptId = CapabilityExecutionService.stableAttemptId(workflowId, "A")
        val caseId = CapabilityExecutionService.stableCaseId(workflowId, "A")
        // Simulate the crashed prior run: the attempt was claimed and the turn was
        // marked `starting` (i.e. the message had been accepted) but nothing was
        // finalized. The lease has expired (ttl = 0).
        durableAgentAttemptService.register(
            scope,
            DurableAgentAttempt(
                attemptId = attemptId,
                caseId = caseId,
                namespaceId = namespace,
                workflowId = workflowId,
                stepId = "A",
                attemptNumber = 1,
                agentName = "architect",
            ),
        )
        durableAgentAttemptService.claim(scope, namespace, workflowId, "A", attemptId, "crashed-owner", leaseTtlMs = 0)
        durableAgentAttemptService.transition(
            scope,
            namespace,
            workflowId,
            "A",
            attemptId,
            "crashed-owner",
            AgentAttemptStatus.STARTING,
        )

        val adapter =
            FakeAdapter(caseSteps(workflowId, "A")) { AgentOsExecutionVerdict.Succeeded(mapOf("summary" to "resumed")) }

        val result = sessionRunner(adapter, leaseTtlMs = 0L).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        // The recovered attempt must NOT re-send the turn: only the durable
        // observation/reconciliation runs.
        assertThat(adapter.startTurns).isEmpty()
        assertThat(adapter.observeCalls.get()).isEqualTo(1)
        val attempt = durableAgentAttemptService.find(scope, namespace, workflowId, "A", attemptId)
        assertThat(attempt!!.status).isEqualTo(AgentAttemptStatus.SUCCEEDED)
    }

    // ----- 7. Turn longer than the Neo4j timeout ⇒ no open transaction ---
    @Test
    fun `a long remote turn runs with no open transaction and finalizes normally`() {
        val workflowId = isolatedWorkflowId("wf-bridge-long-turn")
        startSession("bridge-long-turn", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val adapter =
            object : AgentOsExecutionAdapter {
                val turns = AtomicInteger()

                override fun createOrRecoverExecution(
                    namespaceId: String,
                    workflowId: String,
                    stepId: String,
                    externalUserId: String?,
                    attemptId: String,
                    capabilityToken: String?,
                    caseId: String,
                    parentCaseId: String?,
                ): CaseHandle = CaseHandle(caseId, namespaceId, false)

                override fun startTurn(
                    caseId: String,
                    persona: String,
                    brief: String,
                    externalUserId: String?,
                    attemptId: String,
                    capabilityToken: String?,
                ) {
                    turns.incrementAndGet()
                    // Outlive any short transaction if one were (wrongly) held open.
                    Thread.sleep(400)
                }

                override fun observeTurn(
                    caseId: String,
                    attemptId: String,
                    timeoutMs: Long,
                ): AgentOsExecutionVerdict {
                    Thread.sleep(400)
                    return AgentOsExecutionVerdict.Succeeded(emptyMap())
                }

                override fun reconcile(caseId: String) = AgentOsExecutionVerdict.Succeeded(emptyMap())

                override fun interrupt(
                    caseId: String,
                    reason: String,
                ) = Unit

                override fun kill(caseId: String) = Unit
            }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(statusOf(workflowId, "A")).isEqualTo(WorkflowStatuses.COMPLETED)
        val attempt =
            durableAgentAttemptService.find(
                scope,
                namespace,
                workflowId,
                "A",
                CapabilityExecutionService.stableAttemptId(workflowId, "A"),
            )
        assertThat(attempt!!.status).isEqualTo(AgentAttemptStatus.SUCCEEDED)
    }

    // ----- 8. Same attemptId, different payload ⇒ explicit collision -----

    @Test
    fun `a replay under the same attemptId with a different command payload is an explicit collision`() {
        val workflowId = isolatedWorkflowId("wf-bridge-collision")
        startSession("bridge-collision", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val attemptId = CapabilityExecutionService.stableAttemptId(workflowId, "A")
        // A prior submission registered the attempt with a DIFFERENT command payload.
        durableAgentAttemptService.register(
            scope,
            DurableAgentAttempt(
                attemptId = attemptId,
                caseId = CapabilityExecutionService.stableCaseId(workflowId, "A"),
                namespaceId = namespace,
                workflowId = workflowId,
                stepId = "A",
                attemptNumber = 1,
                agentName = "architect",
                brief = "a completely different command",
            ),
        )
        val adapter = FakeAdapter(caseSteps(workflowId, "A")) { AgentOsExecutionVerdict.Succeeded(emptyMap()) }

        val failure =
            assertThrows(IdempotencyKeyCollisionException::class.java) {
                bridgeService(adapter).resolveAndRecord(scope, namespace, workflowId, agentStep("A"), repoRoot)
            }

        assertThat(failure.errorCode).isEqualTo("IDEMPOTENCY_KEY_COLLISION")
        assertThat(adapter.startTurns).isEmpty()
    }

    // ----- 9. A dependency blocked before A ⇒ no agent turn at all -----

    @Test
    fun `a blocked dependency prevents A and B from ever starting an agent turn`() {
        val workflowId = isolatedWorkflowId("wf-bridge-blocked")
        startSession(
            "bridge-blocked",
            workflowId,
            listOf(
                stepJson("pre", "code", "missing-verification", emptyList()),
                stepJson("A", "agent", "architect", listOf("pre")),
                stepJson("B", "agent", "architect", listOf("A")),
            ),
        )
        val adapter = FakeAdapter(caseSteps(workflowId, "A", "B")) { AgentOsExecutionVerdict.Succeeded(emptyMap()) }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.FAILED)
        assertThat(statusOf(workflowId, "pre")).isEqualTo(WorkflowStatuses.FAILED)
        assertThat(statusOf(workflowId, "A")).isEqualTo(WorkflowStatuses.BLOCKED)
        // B must never have started: the blocked A leaves it pending (never running/completed).
        assertThat(statusOf(workflowId, "B")).isNotEqualTo(WorkflowStatuses.RUNNING)
        assertThat(statusOf(workflowId, "B")).isNotEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(adapter.startTurns).isEmpty()
    }

    // ----- 10. B starts only after A's result evidence is durable -----

    @Test
    fun `B starts only after A's agent-result evidence and successful attempt are durably committed`() {
        val workflowId = isolatedWorkflowId("wf-bridge-ordering")
        startSession(
            "bridge-ordering",
            workflowId,
            listOf(stepJson("A", "agent", "architect", emptyList()), stepJson("B", "agent", "architect", listOf("A"))),
        )
        val outputs = mapOf("summary" to "A durable output")
        val caseA = CapabilityExecutionService.stableCaseId(workflowId, "A")
        val caseB = CapabilityExecutionService.stableCaseId(workflowId, "B")
        var evidenceCommittedWhenBStarted = false
        var aStatusWhenBStarted: AgentAttemptStatus? = null
        val adapter =
            object : AgentOsExecutionAdapter {
                val started = CopyOnWriteArrayList<String>()

                override fun createOrRecoverExecution(
                    namespaceId: String,
                    workflowId: String,
                    stepId: String,
                    externalUserId: String?,
                    attemptId: String,
                    capabilityToken: String?,
                    caseId: String,
                    parentCaseId: String?,
                ): CaseHandle = CaseHandle(caseId, namespaceId, false)

                override fun startTurn(
                    caseId: String,
                    persona: String,
                    brief: String,
                    externalUserId: String?,
                    attemptId: String,
                    capabilityToken: String?,
                ) {
                    started.add(caseId)
                    if (caseId == caseB) {
                        evidenceCommittedWhenBStarted =
                            evidenceRepository
                                .list(scope, namespace, workflowId, "A")
                                .any { it.kind == CapabilityExecutionService.AGENT_RESULT_EVIDENCE_KIND && it.outcome == "pass" }
                        aStatusWhenBStarted =
                            durableAgentAttemptService
                                .find(
                                    scope,
                                    namespace,
                                    workflowId,
                                    "A",
                                    CapabilityExecutionService.stableAttemptId(workflowId, "A"),
                                )?.status
                    }
                }

                override fun observeTurn(
                    caseId: String,
                    attemptId: String,
                    timeoutMs: Long,
                ): AgentOsExecutionVerdict =
                    if (caseId == caseA) {
                        AgentOsExecutionVerdict.Succeeded(outputs)
                    } else {
                        AgentOsExecutionVerdict.Succeeded(
                            emptyMap(),
                        )
                    }

                override fun reconcile(caseId: String): AgentOsExecutionVerdict =
                    if (caseId == caseA) {
                        AgentOsExecutionVerdict.Succeeded(outputs)
                    } else {
                        AgentOsExecutionVerdict.Succeeded(
                            emptyMap(),
                        )
                    }

                override fun interrupt(
                    caseId: String,
                    reason: String,
                ) = Unit

                override fun kill(caseId: String) = Unit
            }

        val result = sessionRunner(adapter).runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        // B started exactly once, and at that instant A's durable result evidence
        // and its SUCCEEDED attempt were already committed.
        assertThat(adapter.started.filter { it == caseB }).hasSize(1)
        assertThat(evidenceCommittedWhenBStarted).isTrue()
        assertThat(aStatusWhenBStarted).isEqualTo(AgentAttemptStatus.SUCCEEDED)
        assertThat(
            evidenceRepository
                .list(scope, namespace, workflowId, "A")
                .single { it.kind == CapabilityExecutionService.AGENT_RESULT_EVIDENCE_KIND }
                .facts["outputs"],
        ).isEqualTo(outputs)
    }

    // ----- 12. Agent pause held in waiting_human (WZ-36492) --------------------

    /** The callbacks [AgentOsExecutionAdapter.observeTurnResult] hands to the observed turn. */
    private class ObservationCallbacks(
        val onIntermediateVerdict: (AgentOsExecutionVerdict.WaitingHuman) -> Unit,
        val onAnswerObserved: (CaseEventView) -> Unit,
        val onPauseResumed: (CaseEventView) -> Unit,
    )

    /**
     * Fake whose observation is driven by a script, so a test can fire `onIntermediateVerdict` / `onPauseResumed`
     * exactly as the SSE client does, and inspect the attempt and the step between two callbacks.
     *
     * [script] receives the 1-based number of the observation. The adapter also counts the calls that a parked
     * pause must never make: `kill`, `reconcileResult` and the AgentOS history read (`persistedTurnEvents`, which
     * throws a transport failure when [failHistory] is set).
     */
    private inner class ScriptedObservationAdapter(
        stepByCaseId: Map<String, String>,
        private val failHistory: Boolean = false,
        private val script: (observation: Int, callbacks: ObservationCallbacks) -> AgentOsExecutionVerdict,
    ) : FakeAdapter(stepByCaseId, { AgentOsExecutionVerdict.Indeterminate("unscripted observation") }) {
        val killCalls = AtomicInteger()
        val reconcileResultCalls = AtomicInteger()
        val historyReads = AtomicInteger()

        override fun observeTurnResult(
            turn: TurnToken,
            timeoutMs: Long,
            onIntermediateVerdict: (AgentOsExecutionVerdict.WaitingHuman) -> Unit,
            onAnswerObserved: (CaseEventView) -> Unit,
            onPauseResumed: (CaseEventView) -> Unit,
        ): AgentOsObservationResult {
            val observation = observeCalls.incrementAndGet()
            val callbacks = ObservationCallbacks(onIntermediateVerdict, onAnswerObserved, onPauseResumed)
            return AgentOsObservationResult(script(observation, callbacks))
        }

        override fun persistedTurnEvents(turn: TurnToken): List<CaseEventView>? {
            historyReads.incrementAndGet()
            if (failHistory) throw ResourceAccessException("AgentOS is unreachable", IOException("connection refused"))
            return null
        }

        override fun reconcileResult(turn: TurnToken): AgentOsObservationResult {
            reconcileResultCalls.incrementAndGet()
            return AgentOsObservationResult(AgentOsExecutionVerdict.Indeterminate("reconcileResult must not run"))
        }

        override fun kill(caseId: String) {
            killCalls.incrementAndGet()
        }
    }

    /** The durable attempt and its projected step at one instant of an observation. */
    private data class PauseSnapshot(
        val attemptStatus: AgentAttemptStatus,
        val capabilityToken: String?,
        val refreshKey: String?,
        val lastObservedEventId: String?,
        val stepStatus: String,
        val waitingQuestion: Map<*, *>?,
    )

    private fun pauseSnapshot(workflowId: String): PauseSnapshot {
        val attempt =
            durableAgentAttemptService.find(
                scope,
                namespace,
                workflowId,
                "A",
                CapabilityExecutionService.stableAttemptId(workflowId, "A"),
            )!!
        val state = workflowRepository.findStepStates(scope, namespace, workflowId).first { it.stepId == "A" }
        return PauseSnapshot(
            attemptStatus = attempt.status,
            capabilityToken = attempt.capabilityToken,
            refreshKey =
                attempt.capabilityToken?.let {
                    agentStepResultService
                        .resolveCapability(
                            scope,
                            it,
                        )?.refreshKey
                },
            lastObservedEventId = attempt.lastObservedEventId,
            stepStatus = state.status,
            waitingQuestion = state.payload["waitingQuestion"] as? Map<*, *>,
        )
    }

    private fun refreshKeyOf(
        workflowId: String,
        generation: String,
    ): String = "agentos-query-user:${CapabilityExecutionService.stableAttemptId(workflowId, "A")}:$generation"

    private fun caseEvent(
        id: String,
        type: String,
        caseId: String,
        extra: Map<String, Any?> = emptyMap(),
    ): CaseEventView =
        CaseEventView(
            eventId = id,
            type = type,
            caseId = caseId,
            timestamp = "2026-01-01T00:00:00Z",
            raw = mapOf<String, Any?>("id" to id, "type" to type, "caseId" to caseId) + extra,
        )

    /** A turn-starting user message: the resume of an iteration limit. */
    private fun userMessage(
        id: String,
        caseId: String,
    ): CaseEventView = caseEvent(id, CaseEventView.MESSAGE_EVENT, caseId, mapOf("actor" to mapOf("role" to "USER")))

    /** The resolution of the pending tool confirmation [pendingEventId]: one resume of a confirmation. */
    private fun confirmationResolved(
        id: String,
        pendingEventId: String,
        caseId: String,
    ): CaseEventView = caseEvent(id, CaseEventView.CONFIRMATION_RESOLVED_EVENT, caseId, mapOf("pendingEventId" to pendingEventId))

    /** What the SSE client hands to `onIntermediateVerdict` when the case is `IDLE` on a pause. */
    private fun pauseVerdict(
        ref: String,
        waitKind: String,
    ): AgentOsExecutionVerdict.WaitingHuman =
        AgentOsExecutionVerdict.WaitingHuman(
            questionRef = ref,
            evidence =
                mapOf<String, Any?>(
                    "questionRef" to ref,
                    "waitKind" to waitKind,
                    "agentName" to "architect",
                    "maxIterationsReached" to (50.takeIf { waitKind == VerdictDeriver.WAIT_KIND_MAX_ITERATIONS }),
                    "toolName" to ("deploy".takeIf { waitKind == VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION }),
                ),
            waitKind = waitKind,
        )

    /** What the SSE client returns when the human-wait budget of a pause elapsed. */
    private fun parkedTimeout(
        ref: String,
        waitKind: String,
    ): AgentOsExecutionVerdict.Indeterminate =
        AgentOsExecutionVerdict.Indeterminate(
            VerdictDeriver.HUMAN_WAIT_TIMEOUT,
            mapOf(
                "questionRef" to ref,
                "waitKind" to waitKind,
                "agentName" to "architect",
                "maxIterationsReached" to 50,
            ),
        )

    private fun submitPassResult(attempt: DurableAgentAttempt) {
        agentStepResultService.submitTrusted(
            scope,
            attempt,
            objectMapper.readTree("""{"status":"PASS","summary":"done","claims":{"modifiedFiles":[]}}"""),
            attempt.agentName,
            "pause-result:${attempt.attemptId}",
        )
    }

    @Test
    fun `a pause resumed through onPauseResumed goes through waiting_human then completes the run`() {
        val workflowId = isolatedWorkflowId("wf-bridge-pause-resume")
        startSession("bridge-pause-resume", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val attemptId = CapabilityExecutionService.stableAttemptId(workflowId, "A")
        val caseId = CapabilityExecutionService.stableCaseId(workflowId, "A")
        var atPause: PauseSnapshot? = null
        var afterResume: PauseSnapshot? = null
        val adapter =
            ScriptedObservationAdapter(caseSteps(workflowId, "A")) { _, observation ->
                observation.onIntermediateVerdict(pauseVerdict("limit-1", VerdictDeriver.WAIT_KIND_MAX_ITERATIONS))
                atPause = pauseSnapshot(workflowId)
                observation.onPauseResumed(userMessage("resume-1", caseId))
                afterResume = pauseSnapshot(workflowId)
                AgentOsExecutionVerdict.Succeeded(mapOf("summary" to "continued after the limit"))
            }

        val result =
            sessionRunner(adapter, resultService = agentStepResultService)
                .runSession(scope, namespace, workflowId, repoRoot)

        // The pause: the attempt and the step wait, and the step projects why.
        val paused = requireNotNull(atPause)
        assertThat(paused.attemptStatus).isEqualTo(AgentAttemptStatus.WAITING_HUMAN)
        assertThat(paused.stepStatus).isEqualTo(WorkflowStatuses.WAITING_HUMAN)
        val waiting = requireNotNull(paused.waitingQuestion)
        assertThat(waiting["waitKind"]).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        assertThat(waiting["questionRef"]).isEqualTo("limit-1")
        assertThat(waiting["agentName"]).isEqualTo("architect")
        assertThat((waiting["maxIterationsReached"] as Number).toInt()).isEqualTo(50)

        // The resume: back to running, observed event recorded, capability refreshed for the pause reference.
        val resumed = requireNotNull(afterResume)
        assertThat(resumed.attemptStatus).isEqualTo(AgentAttemptStatus.RUNNING)
        assertThat(resumed.stepStatus).isEqualTo(WorkflowStatuses.RUNNING)
        assertThat(resumed.waitingQuestion).isNull()
        assertThat(resumed.lastObservedEventId).isEqualTo("resume-1")
        assertThat(resumed.capabilityToken).isNotNull().isNotEqualTo(paused.capabilityToken)
        assertThat(resumed.refreshKey).isEqualTo(refreshKeyOf(workflowId, "limit-1"))

        // The end: the attempt succeeded, the step and the run are completed, and only one turn was ever started.
        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(statusOf(workflowId, "A")).isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(durableAgentAttemptService.find(scope, namespace, workflowId, "A", attemptId)!!.status)
            .isEqualTo(AgentAttemptStatus.SUCCEEDED)
        assertThat(
            evidenceRepository
                .list(scope, namespace, workflowId, "A")
                .filter { it.kind == CapabilityExecutionService.AGENT_RESULT_EVIDENCE_KIND && it.outcome == "pass" },
        ).hasSize(1)
        assertThat(adapter.startTurns).hasSize(1)
        assertThat(adapter.killCalls.get()).isZero()
    }

    @Test
    fun `a timed-out pause stays in waiting_human and is never killed nor reconciled`() {
        assertTimedOutPauseIsParked("wf-bridge-pause-park", failHistory = false)
    }

    @Test
    fun `a timed-out pause stays parked when the AgentOS history read throws a RestClientException`() {
        assertTimedOutPauseIsParked("wf-bridge-pause-park-down", failHistory = true)
    }

    /**
     * HUMAN_WAIT_TIMEOUT with a pause `waitKind` (`parkedPause`): the pause is parked, never sealed. The attempt and
     * the step stay `waiting_human`, the escalation chain (`kill`, `reconcileResult`) never runs, and the history
     * read is skipped, so an unreachable AgentOS changes nothing.
     */
    private fun assertTimedOutPauseIsParked(
        base: String,
        failHistory: Boolean,
    ) {
        val workflowId = isolatedWorkflowId(base)
        startSession(base, workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val adapter =
            ScriptedObservationAdapter(caseSteps(workflowId, "A"), failHistory) { _, observation ->
                observation.onIntermediateVerdict(pauseVerdict("limit-1", VerdictDeriver.WAIT_KIND_MAX_ITERATIONS))
                parkedTimeout("limit-1", VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
            }

        val result =
            sessionRunner(adapter, resultService = agentStepResultService)
                .runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.WAITING_HUMAN)
        assertThat(statusOf(workflowId, "A")).isEqualTo(WorkflowStatuses.WAITING_HUMAN)
        val parked = pauseSnapshot(workflowId)
        assertThat(parked.attemptStatus).isEqualTo(AgentAttemptStatus.WAITING_HUMAN)
        assertThat(parked.waitingQuestion!!["waitKind"]).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        // No escalation: nothing was killed or reconciled, and the history was not even read.
        assertThat(adapter.killCalls.get()).isZero()
        assertThat(adapter.reconcileResultCalls.get()).isZero()
        assertThat(adapter.reconcileCalls.get()).isZero()
        assertThat(adapter.historyReads.get()).isZero()
        // The parked pause is recorded as waiting, flagged as timed out, and never as a failure.
        val evidence = evidenceRepository.list(scope, namespace, workflowId, "A")
        assertThat(evidence.none { it.outcome == "fail" }).isTrue()
        val waitingEvidence =
            evidence.single {
                it.kind == CapabilityExecutionService.AGENT_RESULT_EVIDENCE_KIND &&
                    it.outcome == "waiting_human"
            }
        assertThat((waitingEvidence.facts["evidence"] as Map<*, *>)["humanWaitTimedOut"]).isEqualTo(true)
    }

    @Test
    fun `a parked pause with an accepted result completes the step on a second run without a second startTurn`() {
        val workflowId = isolatedWorkflowId("wf-bridge-pause-accepted")
        startSession("bridge-pause-accepted", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val attemptId = CapabilityExecutionService.stableAttemptId(workflowId, "A")
        val adapter =
            ScriptedObservationAdapter(caseSteps(workflowId, "A")) { observation, callbacks ->
                if (observation == 1) {
                    callbacks.onIntermediateVerdict(pauseVerdict("limit-1", VerdictDeriver.WAIT_KIND_MAX_ITERATIONS))
                    parkedTimeout("limit-1", VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
                } else {
                    // The observer finds the case still not quiescent: the accepted result is what decides.
                    AgentOsExecutionVerdict.Indeterminate(VerdictDeriver.NOT_QUIESCENT)
                }
            }
        // Lease ttl 0: the parked attempt can be claimed again by the second run, like after an observer timeout.
        val runner = sessionRunner(adapter, leaseTtlMs = 0L, resultService = agentStepResultService)

        assertThat(
            runner
                .runSession(
                    scope,
                    namespace,
                    workflowId,
                    repoRoot,
                ).status,
        ).isEqualTo(WorkflowStatuses.WAITING_HUMAN)
        val parked = durableAgentAttemptService.find(scope, namespace, workflowId, "A", attemptId)!!
        assertThat(parked.status).isEqualTo(AgentAttemptStatus.WAITING_HUMAN)

        // The agent, resumed in AgentOS, submits its structured result: the paused step may resume.
        submitPassResult(parked)
        assertThat(
            bridgeService(adapter, resultService = agentStepResultService).canResumeWaitingAgentStep(
                scope,
                namespace,
                workflowId,
                "A",
            ),
        ).isTrue()

        val second = runner.runSession(scope, namespace, workflowId, repoRoot)

        assertThat(second.status).isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(statusOf(workflowId, "A")).isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(durableAgentAttemptService.find(scope, namespace, workflowId, "A", attemptId)!!.status)
            .isEqualTo(AgentAttemptStatus.SUCCEEDED)
        // The turn was started once, by the first run only; the second run only observed.
        assertThat(adapter.startTurns).hasSize(1)
        assertThat(adapter.observeCalls.get()).isEqualTo(2)
        assertThat(adapter.killCalls.get()).isZero()
        assertThat(adapter.reconcileResultCalls.get()).isZero()
    }

    @Test
    fun `an AMBIGUOUS confirmation pauses again on the same reference and is refreshed once per round`() {
        val workflowId = isolatedWorkflowId("wf-bridge-pause-ambiguous")
        startSession("bridge-pause-ambiguous", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val caseId = CapabilityExecutionService.stableCaseId(workflowId, "A")
        val confirmation = VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION
        val snapshots = LinkedHashMap<String, PauseSnapshot>()
        val adapter =
            ScriptedObservationAdapter(caseSteps(workflowId, "A")) { _, observation ->
                observation.onIntermediateVerdict(pauseVerdict("pending-1", confirmation))
                snapshots["firstPause"] = pauseSnapshot(workflowId)
                observation.onPauseResumed(confirmationResolved("resolved-1", "pending-1", caseId))
                snapshots["firstResume"] = pauseSnapshot(workflowId)
                // AMBIGUOUS answer: the same pending confirmation pauses the agent again.
                observation.onIntermediateVerdict(pauseVerdict("pending-1", confirmation))
                snapshots["secondPause"] = pauseSnapshot(workflowId)
                observation.onPauseResumed(confirmationResolved("resolved-2", "pending-1", caseId))
                snapshots["secondResume"] = pauseSnapshot(workflowId)
                AgentOsExecutionVerdict.Succeeded(mapOf("summary" to "confirmed"))
            }

        val result =
            sessionRunner(adapter, resultService = agentStepResultService)
                .runSession(scope, namespace, workflowId, repoRoot)

        val firstPause = snapshots.getValue("firstPause")
        assertThat(firstPause.attemptStatus).isEqualTo(AgentAttemptStatus.WAITING_HUMAN)
        assertThat(firstPause.stepStatus).isEqualTo(WorkflowStatuses.WAITING_HUMAN)
        assertThat(firstPause.waitingQuestion!!["waitKind"]).isEqualTo(confirmation)
        assertThat(firstPause.waitingQuestion!!["toolName"]).isEqualTo("deploy")

        // Round 1: resumed, refreshed with the id of the FIRST resume event.
        val firstResume = snapshots.getValue("firstResume")
        assertThat(firstResume.attemptStatus).isEqualTo(AgentAttemptStatus.RUNNING)
        assertThat(firstResume.lastObservedEventId).isEqualTo("resolved-1")
        assertThat(firstResume.refreshKey).isEqualTo(refreshKeyOf(workflowId, "resolved-1"))

        // AC9: the re-pause with the SAME reference puts the attempt and the step back to waiting; no refresh yet.
        val secondPause = snapshots.getValue("secondPause")
        assertThat(secondPause.attemptStatus).isEqualTo(AgentAttemptStatus.WAITING_HUMAN)
        assertThat(secondPause.stepStatus).isEqualTo(WorkflowStatuses.WAITING_HUMAN)
        assertThat(secondPause.waitingQuestion!!["questionRef"]).isEqualTo("pending-1")
        assertThat(secondPause.capabilityToken).isEqualTo(firstResume.capabilityToken)

        // Round 2: refreshed again, with the id of the SECOND resume event: a distinct key and a new token.
        val secondResume = snapshots.getValue("secondResume")
        assertThat(secondResume.attemptStatus).isEqualTo(AgentAttemptStatus.RUNNING)
        assertThat(secondResume.lastObservedEventId).isEqualTo("resolved-2")
        assertThat(secondResume.refreshKey).isEqualTo(refreshKeyOf(workflowId, "resolved-2"))
        assertThat(secondResume.refreshKey).isNotEqualTo(firstResume.refreshKey)
        assertThat(secondResume.capabilityToken).isNotEqualTo(firstResume.capabilityToken)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(adapter.startTurns).hasSize(1)
    }

    @Test
    fun `a question wait with an accepted result is never resumable, unlike a pause wait`() {
        val workflowId = isolatedWorkflowId("wf-bridge-question-accepted")
        startSession("bridge-question-accepted", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val adapter =
            FakeAdapter(caseSteps(workflowId, "A")) {
                AgentOsExecutionVerdict.WaitingHuman(
                    "question-1",
                    "Which port?",
                )
            }

        val result =
            sessionRunner(adapter, resultService = agentStepResultService)
                .runSession(scope, namespace, workflowId, repoRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.WAITING_HUMAN)
        val attempt =
            durableAgentAttemptService.find(
                scope,
                namespace,
                workflowId,
                "A",
                CapabilityExecutionService.stableAttemptId(workflowId, "A"),
            )!!
        assertThat(attempt.status).isEqualTo(AgentAttemptStatus.WAITING_HUMAN)
        val state = workflowRepository.findStepStates(scope, namespace, workflowId).first { it.stepId == "A" }
        assertThat((state.payload["waitingQuestion"] as Map<*, *>)["waitKind"]).isEqualTo(VerdictDeriver.WAIT_KIND_QUESTION)

        submitPassResult(attempt)
        assertThat(
            agentStepResultService.acceptedResult(
                scope,
                namespace,
                workflowId,
                "A",
                attempt.attemptId,
            ),
        ).isNotNull()
        val service = bridgeService(adapter, resultService = agentStepResultService)

        fun canResume() = service.canResumeWaitingAgentStep(scope, namespace, workflowId, "A")

        // AC12: a question wait keeps its historical rule, the accepted result does not make it resumable.
        assertThat(canResume()).isFalse()
        // Same for a projected wait without a kind, and for a step that projects no wait at all.
        workflowRepository.upsertStepState(
            scope,
            state.copy(payload = state.payload + ("waitingQuestion" to mapOf("questionRef" to "question-1"))),
        )
        assertThat(canResume()).isFalse()
        workflowRepository.upsertStepState(scope, state.copy(payload = state.payload - "waitingQuestion"))
        assertThat(canResume()).isFalse()
        // Control: the very same attempt and accepted result ARE resumable once the step projects a pause.
        workflowRepository.upsertStepState(
            scope,
            state.copy(
                payload =
                    state.payload + (
                        "waitingQuestion" to
                            mapOf(
                                "waitKind" to VerdictDeriver.WAIT_KIND_MAX_ITERATIONS,
                                "questionRef" to "limit-1",
                            )
                    ),
            ),
        )
        assertThat(canResume()).isTrue()
    }

    // ----- 11. Finalization failure ⇒ reconcilable, no false success -----

    @Test
    fun `a finalization failure preserves the remote result for reconciliation and never reports success`() {
        val workflowId = isolatedWorkflowId("wf-bridge-finalize-failure")
        startSession("bridge-finalize-failure", workflowId, listOf(stepJson("A", "agent", "architect", emptyList())))
        val attemptId = CapabilityExecutionService.stableAttemptId(workflowId, "A")
        val outputs = mapOf("summary" to "remote done")
        val adapter = FakeAdapter(caseSteps(workflowId, "A")) { AgentOsExecutionVerdict.Succeeded(outputs) }

        // Phase 3 (evidence append) blows up: a simulated DB commit error.
        // list() must be stubbed (used by buildBrief) so the test reaches Phase 3.
        val failingEvidence = mockk<WorkflowEvidenceRepository>()
        every { failingEvidence.list(any(), any(), any(), any()) } returns emptyList()
        every {
            failingEvidence.append(
                any(),
                any(),
                any(),
                any(),
            )
        } throws RuntimeException("simulated DB commit failure")
        val service =
            CapabilityExecutionService(
                CapabilityResolver(),
                workflowRepository,
                failingEvidence,
                interactionRepository,
                attemptRepository,
                durableAgentAttemptService = durableAgentAttemptService,
                agentOsExecutionAdapter = adapter,
                transactionManager = transactionManager,
                agentLeaseTtlMs = 0L,
            )

        assertThrows(RuntimeException::class.java) {
            service.resolveAndRecord(scope, namespace, workflowId, agentStep("A"), repoRoot)
        }

        // No false success and no committed result evidence.
        assertThat(durableAgentAttemptService.find(scope, namespace, workflowId, "A", attemptId)!!.status)
            .isNotEqualTo(AgentAttemptStatus.SUCCEEDED)
        assertThat(
            evidenceRepository
                .list(scope, namespace, workflowId, "A")
                .filter { it.kind == CapabilityExecutionService.AGENT_RESULT_EVIDENCE_KIND },
        ).isEmpty()

        // The remote result is preserved at AgentOS: reconciliation finalizes once.
        val recoveryAdapter = FakeAdapter(caseSteps(workflowId, "A")) { AgentOsExecutionVerdict.Succeeded(outputs) }
        val report = BridgeRecoveryWorker(durableAgentAttemptService, recoveryAdapter, evidenceRepository).recover()

        assertThat(report.finalized).isEqualTo(1)
        assertThat(recoveryAdapter.reconcileCalls.get()).isEqualTo(1)
        assertThat(recoveryAdapter.startTurns).isEmpty()
        assertThat(durableAgentAttemptService.find(scope, namespace, workflowId, "A", attemptId)!!.status)
            .isEqualTo(AgentAttemptStatus.SUCCEEDED)
        assertThat(
            evidenceRepository
                .list(scope, namespace, workflowId, "A")
                .filter { it.kind == CapabilityExecutionService.AGENT_RESULT_EVIDENCE_KIND },
        ).hasSize(1)
    }
}
