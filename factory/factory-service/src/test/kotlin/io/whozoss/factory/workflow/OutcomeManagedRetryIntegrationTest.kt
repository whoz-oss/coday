package io.whozoss.factory.workflow

import io.mockk.clearMocks
import io.mockk.every
import io.mockk.verify
import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.AgentOsExecutionVerdict
import io.whozoss.factory.adapter.agentos.AgentOsObservationResult
import io.whozoss.factory.adapter.agentos.CaseHandle
import io.whozoss.factory.adapter.agentos.TrustedCaseBinding
import io.whozoss.factory.adapter.agentos.TurnToken
import io.whozoss.factory.adapter.agentos.VerdictDeriver
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AgentStepResultObservedIdentity
import io.whozoss.factory.agentattempt.domain.AttemptContextEnvelope
import io.whozoss.factory.agentattempt.domain.CanonicalJsonHash
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.persistence.AgentStepAttemptRepository
import io.whozoss.factory.agentattempt.service.AgentStepResultService
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.capability.CapabilityExecutionService
import io.whozoss.factory.capability.CapabilityOutcome
import io.whozoss.factory.capability.CapabilityResolver
import io.whozoss.factory.environment.domain.WorkEnvironment
import io.whozoss.factory.environment.domain.WorkEnvironmentState
import io.whozoss.factory.environment.persistence.WorkEnvironmentRepository
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowStepStateRecord
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.OutcomeExecutionLedger
import io.whozoss.factory.workflow.service.OutcomeTransitionService
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.service.toPolicyDefinition
import io.whozoss.factory.workspace.StandaloneWorkspaceProvisioningService
import io.whozoss.factory.workstream.domain.Workstream
import io.whozoss.factory.workstream.domain.WorkstreamStatus
import io.whozoss.factory.workstream.persistence.Neo4jWorkstreamRepository
import io.whozoss.factory.worktree.AgentOsWorkspaceIdentityValidator
import io.whozoss.factory.worktree.LocalWorktreeResourceIdentityResolver
import io.whozoss.factory.worktree.WorktreeExecutionOccupancyService
import io.whozoss.factory.worktree.persistence.Neo4jWorktreeExecutionOccupancyRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Import
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.PlatformTransactionManager
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path
import java.util.UUID

@Import(SubCaseRetryIntegrationTest.RemoteConfiguration::class)
class OutcomeManagedRetryIntegrationTest : Neo4jDomainIntegrationTest() {
    @Autowired
    private lateinit var rest: TestRestTemplate

    @Autowired
    private lateinit var proxy: AgentOsProxyClient

    @Autowired
    private lateinit var adapter: AgentOsExecutionAdapter

    @Autowired
    private lateinit var workflows: WorkflowRepository

    @Autowired
    private lateinit var workflowService: WorkflowService

    @Autowired
    private lateinit var outcomeTransitions: OutcomeTransitionService

    @Autowired
    private lateinit var evidence: WorkflowEvidenceRepository

    @Autowired
    private lateinit var interactions: HumanInteractionRepository

    @Autowired
    private lateinit var attempts: DurableAgentAttemptService

    @Autowired
    private lateinit var stepAttempts: AgentStepAttemptRepository

    @Autowired
    private lateinit var results: AgentStepResultService

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var environments: WorkEnvironmentRepository

    @Autowired
    private lateinit var workstreams: Neo4jWorkstreamRepository

    @Autowired
    private lateinit var occupations: Neo4jWorktreeExecutionOccupancyRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @TempDir
    lateinit var worktree: Path

    private val namespace = "81e2d8db-50df-45e9-8295-2a30f7658378"
    private val workflow = "wf-outcome-retry"
    private val root = "root-outcome-retry"
    private val step = "A"
    private val environmentId = "env-outcome-retry"
    private val predecessorId = CapabilityExecutionService.stableAttemptId(workflow, step)
    private val firstExecution =
        OutcomeExecutionLedger.entry(workflow, step, 1, 0, null) +
            mapOf("status" to "failed", "attemptId" to predecessorId)
    private val firstExecutionId = firstExecution["executionId"] as String
    private val retryExecutionId = UUID.nameUUIDFromBytes("execution:$workflow:$step:2".toByteArray()).toString()
    private val resource get() = LocalWorktreeResourceIdentityResolver().resolve(worktree)
    private val ownerKind = WorktreeExecutionOccupancyService.AGENT_OWNER_KIND

    private fun owner(id: String) = WorktreeExecutionOccupancyService.agentOwnerId(namespace, workflow, step, id)

    private val json = object : ParameterizedTypeReference<Map<String, Any?>>() {}
    private val stepDefinition =
        mapOf(
            "id" to step,
            "name" to "Step A",
            "dependsOn" to emptyList<String>(),
            "responsibility" to mapOf("kind" to "agent", "name" to "Writer"),
            "outcomeTransitions" to mapOf("fail" to mapOf("action" to "return", "target" to step)),
        )
    private val definition =
        mapOf(
            "schemaVersion" to "1",
            "workflowType" to workflow,
            "version" to "1.0.0",
            "title" to "Outcome retry",
            "steps" to listOf(stepDefinition),
        ).let { WorkflowDefinitionRecord(workflow, "1.0.0", hashWorkflowDefinition(it), it) }

    @BeforeEach
    fun prepare() {
        clearMocks(adapter, proxy)
        every { proxy.resolveRepoRoot(namespace, TEST_USER_ID) } returns worktree.toString()
        every { proxy.getRunCost(any(), any()) } returns null
        every { proxy.fetchWorkspaceChanges(any(), TEST_USER_ID) } returns
            mapOf("equipped" to true, "status" to "READY", "path" to worktree.toString())
        every { adapter.caseStatus(root, TEST_USER_ID) } returns "IDLE"
        workstreams.create(
            scope,
            Workstream(
                organizationId = scope.organizationId,
                workstreamId = scope.workstreamId,
                namespaceId = namespace,
                name = "Outcome retry",
                status = WorkstreamStatus.ACTIVE,
            ),
        )
    }

    private fun seed(
        failureCode: String = "AGENT_INDETERMINATE",
        exhausted: Boolean = false,
    ) {
        workflowService.registerDefinition(scope, definition)
        val status = if (exhausted) "waiting_human" else "failed"
        val projection =
            mapOf<String, Any?>(
                "schemaVersion" to "2",
                "status" to status,
                "stepExecutions" to listOf(firstExecution),
                "steps" to listOf(stepDefinition + mapOf("status" to "failed", "executionId" to firstExecutionId)),
                "correctionCounts" to emptyMap<String, Int>(),
            ) + (if (exhausted) mapOf("correction" to mapOf("status" to "waiting_human")) else emptyMap())
        workflows.insertInstance(
            scope,
            WorkflowInstanceRecord(
                namespaceId = namespace,
                workflowId = workflow,
                revision = 3,
                status = "active",
                creationCommandHash = "retry",
                instance =
                    mapOf(
                        "workflowType" to workflow,
                        "definitionVersion" to definition.version,
                        "definitionHash" to definition.definitionHash,
                        "status" to status,
                        "steps" to listOf(mapOf("id" to step, "status" to "failed")),
                        "controllerRequest" to mapOf("actorId" to TEST_USER_ID),
                    ),
                projection = projection,
                rootCaseId = root,
            ),
        )
        workflows.upsertStepState(
            scope,
            WorkflowStepStateRecord(namespace, workflow, step, 1, "failed", mapOf("execution" to firstExecution)),
        )
        environments.insert(
            scope,
            WorkEnvironment(
                organizationId = scope.organizationId,
                workstreamId = scope.workstreamId,
                environmentId = environmentId,
                workUnitId = "unit",
                workflowId = workflow,
                namespaceId = namespace,
                parentCaseId = root,
                repoRoot = worktree.toString(),
                integrationBranch = "main",
                branch = "work/test",
                worktreePath = worktree.toString(),
                lifecycleState = WorkEnvironmentState.READY,
                createdBy = TEST_USER_ID,
                revision = 1,
                envType = StandaloneWorkspaceProvisioningService.ENV_TYPE,
            ),
        )
        val brief =
            "Use Factory attemptId '$predecessorId' and Idempotency-Key 'factory:$predecessorId:result'. Inputs: $firstExecutionId"
        attempts.register(
            scope,
            DurableAgentAttempt(
                predecessorId,
                root,
                namespace,
                workflow,
                step,
                1,
                "Writer",
                brief = brief,
                contextEnvelope =
                    AttemptContextEnvelope(
                        organizationId = scope.organizationId,
                        workstreamId = scope.workstreamId,
                        namespaceId = namespace,
                        workflowId = workflow,
                        stepId = step,
                        attemptNumber = 1,
                        agentName = "Writer",
                        briefHash = CanonicalJsonHash.sha256(brief),
                        inputs = mapOf("stepExecutionId" to firstExecutionId),
                    ).toJson(),
                environmentRef = environmentId,
                expectedEnvironmentRevision = 1,
                rootCaseId = root,
            ),
        )
        attempts.claim(scope, namespace, workflow, step, predecessorId, "lease", 60_000)
        attempts.transition(scope, namespace, workflow, step, predecessorId, "lease", AgentAttemptStatus.STARTING)
        val running =
            attempts.transition(scope, namespace, workflow, step, predecessorId, "lease", AgentAttemptStatus.RUNNING)
        val occupation = occupations.acquire(scope, resource, ownerKind, owner(predecessorId))
        attempts.bindOccupancy(scope, running, resource, ownerKind, owner(predecessorId), occupation.generation)
        val proof =
            WorkflowEvidenceItem(
                "failure",
                namespace,
                workflow,
                step,
                "agent-result",
                "fail",
                null,
                mapOf(
                    "attemptId" to predecessorId,
                    "reason" to "AGENT_NO_STRUCTURED_RESULT",
                    "code" to failureCode,
                ),
                null,
                null,
            )
        evidence.append(scope, namespace, workflow, proof)
        val statusOfAttempt =
            if (failureCode == "CONTEXT_TOO_LARGE") AgentAttemptStatus.FAILED else AgentAttemptStatus.INDETERMINATE
        attempts.finalize(
            scope,
            namespace,
            workflow,
            step,
            predecessorId,
            "lease",
            statusOfAttempt,
            failureCode = failureCode,
            resultEvidenceId = proof.evidenceId,
        )
    }

    private fun instance() = requireNotNull(workflows.findInstance(scope, namespace, workflow))

    private fun history() = OutcomeExecutionLedger.history(instance().projection)

    private fun post(
        path: String,
        key: String = "original",
        revision: Int = 3,
    ) = rest.exchange(
        "/api/factory/workflows/$workflow/steps/$step/$path",
        HttpMethod.POST,
        HttpEntity(
            mapOf("namespaceId" to namespace, "expectedRevision" to revision),
            HttpHeaders().apply {
                contentType = MediaType.APPLICATION_JSON
                set("Idempotency-Key", key)
            },
        ),
        json,
    )

    private fun data(response: ResponseEntity<Map<String, Any?>>) = response.body?.get("data") as Map<*, *>

    private fun error(
        response: ResponseEntity<Map<String, Any?>>,
        code: String,
    ) {
        assertThat(response.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((response.body?.get("error") as Map<*, *>)["code"]).isEqualTo(code)
    }

    private fun readActions() = workflowService.workflowActions(scope, namespace, workflow, true, TEST_USER_ID)

    private fun actionTypes() = readActions().allowedActions.map { it.type }

    private fun executeSuccessor(
        response: ResponseEntity<Map<String, Any?>>,
        expectedCase: String,
        parent: String?,
        businessFail: Boolean = false,
    ) {
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        val body = data(response)
        assertThat(body["executionId"]).isEqualTo(retryExecutionId)
        val id = body["attemptId"] as String
        val attempt = requireNotNull(attempts.find(scope, namespace, workflow, step, id))
        assertThat(attempt.caseId).isEqualTo(expectedCase)
        assertThat(attempt.parentCaseId).isEqualTo(parent)
        assertThat(attempt.brief).contains(retryExecutionId).doesNotContain(firstExecutionId)
        assertThat(AttemptContextEnvelope.fromJson(attempt.contextEnvelope!!).inputs).containsEntry(
            "stepExecutionId",
            retryExecutionId,
        )
        assertThat(occupations.find(resource)?.ownerId).isEqualTo(owner(id))
        assertThat(attempt.occupancyGeneration).isEqualTo(2L)
        assertThat(instance().projection["correctionCounts"]).isEqualTo(emptyMap<String, Int>())
        outcomeTransitions.record(scope, namespace, workflow, step, retryExecutionId, "running")
        assertThat(history().last()["attemptId"]).isEqualTo(id)
        every { adapter.createOrRecoverExecution(any(), any(), any()) } answers {
            val binding = firstArg<TrustedCaseBinding>()
            assertThat(binding.caseId).isEqualTo(expectedCase)
            assertThat(binding.parentCaseId).isEqualTo(parent)
            CaseHandle(binding.caseId, binding.namespaceId, false)
        }
        every { adapter.startTurn(any(), any(), any()) } returns TurnToken.unbaselined(expectedCase, id, scope)
        every { adapter.observeTurnResult(any(), any(), any(), any(), any()) } answers {
            if (businessFail) {
                val submitted =
                    results.submit(
                        scope,
                        attempt.capabilityToken!!,
                        mapper.readTree("""{"status":"FAIL","summary":"Review rejected","claims":{"modifiedFiles":[]}}"""),
                        AgentStepResultObservedIdentity(id, expectedCase, attempt.agentName, namespace),
                        null,
                    )
                assertThat(submitted.created).isTrue()
            }
            val reason = if (businessFail) "OBSERVATION_TIMEOUT" else VerdictDeriver.AGENT_NO_STRUCTURED_RESULT
            AgentOsObservationResult(AgentOsExecutionVerdict.Indeterminate(reason))
        }
        every { adapter.reconcileResult(any()) } returns
            AgentOsObservationResult(AgentOsExecutionVerdict.Indeterminate("NOT_QUIESCENT"))
        val execution =
            CapabilityExecutionService(
                resolver = CapabilityResolver(),
                workflowRepository = workflows,
                evidenceRepository = evidence,
                interactionRepository = interactions,
                attemptRepository = stepAttempts,
                durableAgentAttemptService = attempts,
                agentOsExecutionAdapter = adapter,
                agentStepResultService = results,
                transactionManager = transactionManager,
                workEnvironmentRepository = environments,
                agentOsWorkspaceIdentityValidator = AgentOsWorkspaceIdentityValidator(proxy),
                worktreeExecutionOccupancyService =
                    WorktreeExecutionOccupancyService(
                        environments,
                        occupations,
                        transactionManager = transactionManager,
                    ),
            ).resolveAndRecord(scope, namespace, workflow, definition.toPolicyDefinition().steps.single(), worktree)
        assertThat(execution.outcome).isInstanceOf(CapabilityOutcome.AgentFailed::class.java)
        val finished = requireNotNull(attempts.find(scope, namespace, workflow, step, id))
        if (businessFail) {
            assertThat(finished.status).isEqualTo(AgentAttemptStatus.FAILED)
            assertThat(finished.failureCode).isEqualTo("FACTORY_STEP_RESULT_FAILED")
        } else {
            assertThat(finished.status).isEqualTo(AgentAttemptStatus.INDETERMINATE)
            val resultEvidence =
                evidence.list(scope, namespace, workflow, step).single {
                    it.kind == CapabilityExecutionService.AGENT_RESULT_EVIDENCE_KIND && it.evidenceId == finished.resultEvidenceId
                }
            assertThat(resultEvidence.facts["reason"]).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
            verify(exactly = 0) { adapter.reconcileResult(any()) }
            verify(exactly = 0) { adapter.kill(any()) }
        }
        verify(exactly = 1) { adapter.createOrRecoverExecution(any(), any(), any()) }
    }

    @Test
    fun `indeterminate attempt retries in place through the real execution fences and replays idempotently`() {
        seed()
        val actions = readActions()
        assertThat(actions.allowedActions.map { it.type }).containsExactly("retry")
        val blocker = actions.blockers.single { it.code == "ATTEMPT_FAILED" }
        assertThat(blocker.details).isEqualTo("AGENT_INDETERMINATE")
        assertThat(blocker.message).contains("AGENT_NO_STRUCTURED_RESULT")
        executeSuccessor(post("failed-step-retries"), root, null)
        val replay = post("failed-step-retries")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay)["idempotent"]).isEqualTo(true)
        assertThat(data(replay)["executionId"]).isEqualTo(retryExecutionId)
        assertThat(attempts.findByWorkflow(scope, namespace, workflow)).hasSize(2)
        assertThat(history()).hasSize(2)
    }

    @Test
    fun `a business failure after technical retry still opens a correction and spends its budget`() {
        seed()
        executeSuccessor(post("failed-step-retries"), root, null, businessFail = true)
        val successor = requireNotNull(attempts.findLatestForStep(scope, namespace, workflow, step))
        val state = workflows.findStepStates(scope, namespace, workflow).single()
        workflows.upsertStepState(scope, state.copy(status = "failed"))
        outcomeTransitions.record(
            scope,
            namespace,
            workflow,
            step,
            retryExecutionId,
            "failed",
            successor.attemptId,
            successor.resultEvidenceId,
        )
        assertThat(
            outcomeTransitions.advance(
                scope,
                namespace,
                workflow,
                definition.toPolicyDefinition().steps,
                worktree.toString(),
                null,
            ),
        ).isTrue()
        val correctionCounts = instance().projection["correctionCounts"] as Map<*, *>
        assertThat(correctionCounts.values.toList()).isEqualTo(listOf(1))
        assertThat(history()).hasSize(3)
        assertThat(history().last())
            .containsEntry("triggeringExecutionId", retryExecutionId)
            .containsEntry("cycleNumber", 1)
    }

    @Test
    fun `overflow cannot reopen in place but the fresh child passes the same fences`() {
        seed("CONTEXT_TOO_LARGE")
        assertThat(actionTypes()).containsExactly("retry_in_sub_case")
        error(post("failed-step-retries"), "ACTION_NOT_ALLOWED")
        assertThat(history()).containsExactly(firstExecution)
        assertThat(attempts.findByWorkflow(scope, namespace, workflow)).hasSize(1)
        assertThat(occupations.find(resource)?.ownerId).isEqualTo(owner(predecessorId))
        val response = post("sub-case-retries")
        val child = data(response)["caseId"] as String
        assertThat(child).isNotEqualTo(root)
        executeSuccessor(response, child, root)
    }

    @Test
    fun `an exhausted run offers no retry and a sealed run refuses both commands`() {
        seed(exhausted = true)
        assertThat(actionTypes()).isEmpty()
        error(post("failed-step-retries"), "ACTION_NOT_ALLOWED")
        val exhausted = instance()
        val completed = exhausted.copy(revision = 4, instance = exhausted.instance + ("status" to "completed"))
        assertThat(workflows.updateInstance(scope, namespace, workflow, exhausted.revision, completed)).isTrue()
        error(post("failed-step-retries", revision = 4), "WORKFLOW_SEALED")
        error(post("sub-case-retries", revision = 4), "WORKFLOW_SEALED")
    }
}
