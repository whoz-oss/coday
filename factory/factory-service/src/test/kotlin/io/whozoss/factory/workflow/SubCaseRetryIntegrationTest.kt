package io.whozoss.factory.workflow

import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.AgentOsExecutionVerdict
import io.whozoss.factory.adapter.agentos.AgentOsObservationResult
import io.whozoss.factory.adapter.agentos.CaseHandle
import io.whozoss.factory.adapter.agentos.TrustedCaseBinding
import io.whozoss.factory.adapter.agentos.TurnToken
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AgentStepAttemptRecord
import io.whozoss.factory.agentattempt.domain.AgentStepResultCapabilityIdentity
import io.whozoss.factory.agentattempt.domain.AgentStepResultObservedIdentity
import io.whozoss.factory.agentattempt.domain.AttemptContextEnvelope
import io.whozoss.factory.agentattempt.domain.CanonicalJsonHash
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.ResultIdentityMismatchException
import io.whozoss.factory.agentattempt.persistence.AgentStepAttemptRepository
import io.whozoss.factory.agentattempt.service.AgentStepResultService
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.capability.CapabilityExecutionService
import io.whozoss.factory.capability.CapabilityOutcome
import io.whozoss.factory.capability.CapabilityResolver
import io.whozoss.factory.capability.NeedsResearchRouter
import io.whozoss.factory.environment.domain.WorkEnvironment
import io.whozoss.factory.environment.domain.WorkEnvironmentState
import io.whozoss.factory.environment.persistence.WorkEnvironmentRepository
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.workflow.domain.CanonicalHash
import io.whozoss.factory.workflow.domain.ResponsibilityKind
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowProjectionRecord
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import io.whozoss.factory.workflow.domain.WorkflowStepResponsibility
import io.whozoss.factory.workflow.domain.WorkflowStepStateRecord
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workspace.StandaloneWorkspaceProvisioningService
import io.whozoss.factory.workstream.domain.Workstream
import io.whozoss.factory.workstream.domain.WorkstreamStatus
import io.whozoss.factory.workstream.persistence.Neo4jWorkstreamRepository
import io.whozoss.factory.worktree.AgentOsWorkspaceIdentityValidator
import io.whozoss.factory.worktree.LocalWorktreeResourceIdentityResolver
import io.whozoss.factory.worktree.WorktreeExecutionOccupancyResolutionException
import io.whozoss.factory.worktree.WorktreeExecutionOccupancyService
import io.whozoss.factory.worktree.domain.WorktreeExecutionOccupancyStatus
import io.whozoss.factory.worktree.persistence.Neo4jWorktreeExecutionOccupancyRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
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
import java.time.Instant

@Import(SubCaseRetryIntegrationTest.RemoteConfiguration::class)
class SubCaseRetryIntegrationTest : Neo4jDomainIntegrationTest() {
    @TestConfiguration
    class RemoteConfiguration {
        @Bean
        @Primary
        fun subCaseRetryProxy(): AgentOsProxyClient = mockk()

        @Bean
        @Primary
        fun subCaseRetryAdapter(): AgentOsExecutionAdapter = mockk(relaxed = true)
    }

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
    private lateinit var occupations: Neo4jWorktreeExecutionOccupancyRepository

    @Autowired
    private lateinit var environments: WorkEnvironmentRepository

    @Autowired
    private lateinit var workstreams: Neo4jWorkstreamRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @TempDir
    lateinit var worktree: Path

    private val namespace = "81e2d8db-50df-45e9-8295-2a30f7658378"
    private val workflow = "wf-sub-case-retry"
    private val root = "root-sub-case-retry"
    private val environmentId = "env-sub-case-retry"
    private val step = "A"
    private val predecessorId = CapabilityExecutionService.stableAttemptId(workflow, step)
    private val successorId = CapabilityExecutionService.retryAttemptId(workflow, step, 2)
    private val child = NeedsResearchRouter.subCaseId(workflow, step, 2)
    private val resource get() = LocalWorktreeResourceIdentityResolver().resolve(worktree)
    private val ownerKind = WorktreeExecutionOccupancyService.AGENT_OWNER_KIND

    private fun owner(id: String) = WorktreeExecutionOccupancyService.agentOwnerId(namespace, workflow, step, id)

    private val actionsPath get() = "/api/factory/workflows/$workflow/actions?namespaceId=$namespace"
    private val retryPath get() = "/api/factory/workflows/$workflow/steps/$step/sub-case-retries"
    private val jsonType = object : ParameterizedTypeReference<Map<String, Any?>>() {}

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
                name = "Sub-case retry",
                status = WorkstreamStatus.ACTIVE,
            ),
        )
    }

    private fun stepJson(status: String) =
        mapOf(
            "id" to step,
            "name" to "Step A",
            "status" to status,
            "responsibility" to mapOf("kind" to "agent", "name" to "Writer"),
            "dependsOn" to emptyList<String>(),
        )

    private fun seed(failureCode: String = "CONTEXT_TOO_LARGE"): DurableAgentAttempt {
        val valid =
            WorkflowDefinitionValidator.validate(
                mapOf(
                    "schemaVersion" to "1",
                    "workflowType" to "wf-sub-case",
                    "version" to "1.0.0",
                    "title" to "Sub-case",
                    "steps" to listOf(stepJson("failed") - "status"),
                ),
            ) as WorkflowDefinitionValidation.Valid
        val hash = hashWorkflowDefinition(valid.definition)
        workflowService.registerDefinition(
            scope,
            WorkflowDefinitionRecord("wf-sub-case", "1.0.0", hash, valid.definition),
        )
        val projection = mapOf("schemaVersion" to "2", "status" to "failed", "steps" to listOf(stepJson("failed")))
        workflows.insertInstance(
            scope,
            WorkflowInstanceRecord(
                namespaceId = namespace,
                workflowId = workflow,
                revision = 3,
                status = "active",
                creationCommandHash = "sub-case",
                instance =
                    projection +
                        mapOf(
                            "workflowType" to "wf-sub-case",
                            "definitionVersion" to "1.0.0",
                            "definitionHash" to hash,
                            "controllerRequest" to mapOf("actorId" to TEST_USER_ID),
                        ),
                projection = projection,
                rootCaseId = root,
            ),
        )
        publishFailedProjection(instance())
        workflows.upsertStepState(scope, WorkflowStepStateRecord(namespace, workflow, step, 1, "failed", emptyMap()))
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
        val brief = "Use attempt '$predecessorId' and key 'factory:$predecessorId:result'."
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
                    ).toJson(),
                environmentRef = environmentId,
                expectedEnvironmentRevision = 1,
                rootCaseId = root,
            ),
        )
        val running = claimAndStart(predecessorId)
        val occupation = occupations.acquire(scope, resource, ownerKind, owner(predecessorId))
        attempts.bindOccupancy(scope, running, resource, ownerKind, owner(predecessorId), occupation.generation)
        val proof =
            WorkflowEvidenceItem(
                "provider-overflow",
                namespace,
                workflow,
                step,
                "agent-result",
                "fail",
                mapOf("kind" to "agentos-adapter"),
                mapOf(
                    "attemptId" to predecessorId,
                    "code" to failureCode,
                    "message" to "Provider rejected the request",
                ),
                null,
                null,
            )
        evidence.append(scope, namespace, workflow, proof)
        return fail(predecessorId, failureCode, proof.evidenceId)
    }

    private fun claimAndStart(id: String): DurableAgentAttempt {
        attempts.claim(scope, namespace, workflow, step, id, "lease-owner", 60_000)
        attempts.transition(scope, namespace, workflow, step, id, "lease-owner", AgentAttemptStatus.STARTING)
        return attempts.transition(scope, namespace, workflow, step, id, "lease-owner", AgentAttemptStatus.RUNNING)
    }

    private fun fail(
        id: String,
        failureCode: String = "CONTEXT_TOO_LARGE",
        evidenceId: String? = null,
    ) = attempts.finalize(
        scope,
        namespace,
        workflow,
        step,
        id,
        "lease-owner",
        AgentAttemptStatus.FAILED,
        failureCode = failureCode,
        resultEvidenceId = evidenceId,
    )

    private fun publishFailedProjection(instance: WorkflowInstanceRecord) {
        workflows.publishProjection(
            scope,
            WorkflowProjectionRecord(
                namespace,
                workflow,
                "2",
                0,
                CanonicalHash.workflowProjectionHash(instance.projection),
                "failed",
                instance.projection,
                instance.instance,
                "governed",
                "1.0.0",
                instance.instance["definitionHash"] as String,
                null,
                null,
                "active",
            ),
            null,
        )
    }

    private fun instance() = workflows.findInstance(scope, namespace, workflow)!!

    private fun attempt(id: String) = attempts.find(scope, namespace, workflow, step, id)!!

    private fun allAttempts() = attempts.findByWorkflow(scope, namespace, workflow)

    private fun markers() = evidence.list(scope, namespace, workflow, step).filter { it.kind == "sub-case-retry" }

    private fun occupation() = occupations.find(resource)!!

    private fun headers(key: String? = null) =
        HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
            if (key != null) set("Idempotency-Key", key)
        }

    private fun post(
        revision: Int = 3,
        key: String = "original",
    ) = rest.exchange(
        retryPath,
        HttpMethod.POST,
        HttpEntity(mapOf("namespaceId" to namespace, "expectedRevision" to revision), headers(key)),
        jsonType,
    )

    private fun actions(): List<*> =
        (
            data(
                rest.exchange(
                    actionsPath,
                    HttpMethod.GET,
                    HttpEntity<Void>(headers()),
                    jsonType,
                ),
            )["allowedActions"] as List<*>
        ).map { (it as Map<*, *>)["type"] }

    private fun data(response: ResponseEntity<Map<String, Any?>>) = response.body?.get("data") as? Map<*, *> ?: emptyMap<Any, Any>()

    private fun assertRefused(
        response: ResponseEntity<Map<String, Any?>>,
        reason: String,
        rootStatus: String? = null,
    ) {
        assertThat(response.statusCode).isEqualTo(HttpStatus.CONFLICT)
        val error = response.body?.get("error") as Map<*, *>
        assertThat(error["code"]).isEqualTo("SUB_CASE_RECOVERY_REFUSED")
        val details = error["details"] as Map<*, *>
        assertThat(details["reason"]).isEqualTo(reason)
        assertThat(details["rootStatus"]).isEqualTo(rootStatus)
    }

    private fun recover(): DurableAgentAttempt {
        val response = post()
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(response)["caseId"]).isEqualTo(child)
        assertThat(data(response)["previousCaseId"]).isEqualTo(root)
        assertThat(data(response)["rootCaseId"]).isEqualTo(root)
        assertThat(data(response)["attemptId"]).isEqualTo(successorId)
        assertThat(data(response)["previousAttemptId"]).isEqualTo(predecessorId)
        assertThat(data(response)["attemptNumber"]).isEqualTo(2)
        return attempt(successorId)
    }

    private fun submit(
        successor: DurableAgentAttempt,
        caseId: String = successor.caseId,
    ) = results.submit(
        scope,
        successor.capabilityToken!!,
        mapper.readTree("""{"status":"PASS","summary":"Done","claims":{"modifiedFiles":[]}}"""),
        AgentStepResultObservedIdentity(successor.attemptId, caseId, successor.agentName, namespace),
        null,
    )

    private fun execute() =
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
        ).resolveAndRecord(
            scope,
            namespace,
            workflow,
            WorkflowStepDefinition(
                step,
                "Step A",
                WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Writer"),
                emptyList(),
            ),
            worktree,
        )

    private fun stubExecution(
        successor: DurableAgentAttempt,
        submitPass: Boolean,
    ) {
        every { adapter.createOrRecoverExecution(any(), any(), any()) } answers {
            val binding = firstArg<TrustedCaseBinding>()
            assertThat(binding.caseId).isEqualTo(child)
            assertThat(binding.parentCaseId).isEqualTo(root)
            // #1954 R3/R5: the new sub-case is created with its numbered title and the base that gates a later rename.
            assertThat(binding.title).isEqualTo("Step A #2")
            assertThat(binding.stepTitleBase).isEqualTo("Step A")
            assertThat(binding.externalUserId).isEqualTo(TEST_USER_ID)
            assertThat(occupation().status).isEqualTo(WorktreeExecutionOccupancyStatus.ACTIVE)
            assertThat(occupation().generation).isEqualTo(2L)
            assertThat(occupation().ownerId).isEqualTo(owner(successorId))
            CaseHandle(binding.caseId, binding.namespaceId, false)
        }
        every { adapter.startTurn(any(), any(), any()) } returns TurnToken.unbaselined(child, successorId, scope)
        every { adapter.observeTurnResult(any(), any(), any(), any(), any()) } answers {
            if (submitPass) assertThat(submit(successor).created).isTrue()
            AgentOsObservationResult(AgentOsExecutionVerdict.Indeterminate("OBSERVATION_TIMEOUT"))
        }
    }

    private fun releasePredecessor(predecessor: DurableAgentAttempt) {
        occupations.release(scope, resource, ownerKind, owner(predecessorId), predecessor.occupancyGeneration!!)
        assertThat(occupation().status).isEqualTo(WorktreeExecutionOccupancyStatus.RELEASED)
        assertThat(occupation().generation).isEqualTo(1L)
    }

    private fun assertUntouched(predecessor: DurableAgentAttempt) {
        assertThat(allAttempts()).containsExactly(predecessor)
        assertThat(markers()).isEmpty()
        assertThat(instance().revision).isEqualTo(3)
        assertThat(occupation().ownerId).isEqualTo(owner(predecessorId))
        assertThat(occupation().generation).isEqualTo(1L)
        assertThat(occupation().status).isEqualTo(WorktreeExecutionOccupancyStatus.ACTIVE)
        assertNoDispatch()
    }

    private fun assertNoDispatch() {
        verify(exactly = 0) { adapter.createOrRecoverExecution(any(), any(), any()) }
        verify(exactly = 0) { adapter.startTurn(any(), any(), any()) }
    }

    @Test
    fun `recovery transfers occupancy and the new capability accepts only the sub-case identity`() {
        val predecessor = seed()
        assertThat(actions()).contains("retry_in_sub_case").doesNotContain("retry")
        val successor = recover()
        assertThat(successor.status).isEqualTo(AgentAttemptStatus.PENDING)
        assertThat(successor.parentCaseId).isEqualTo(root)
        assertThat(successor.rootCaseId).isEqualTo(root)
        assertThat(successor.occupancyGeneration).isEqualTo(2L)
        assertThat(successor.occupancyResourceIdentity).isEqualTo(resource)
        assertThat(successor.occupancyOwnerId).isEqualTo(owner(successorId))
        val occupied = occupation()
        assertThat(occupied.status).isEqualTo(WorktreeExecutionOccupancyStatus.ACTIVE)
        assertThat(occupied.ownerId).isEqualTo(owner(successorId))
        assertThat(occupied.generation).isEqualTo(2L)
        assertThat(attempt(predecessorId)).isEqualTo(predecessor)
        assertThat(markers().single().facts).containsEntry("previousCaseId", root).containsEntry("newCaseId", child)

        assertThrows<ResultIdentityMismatchException> { submit(successor, root) }
        assertThat(submit(successor).created).isTrue()
        val replay = post()
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay)["idempotent"]).isEqualTo(true)
        assertThat(allAttempts().map { it.attemptId }).containsExactlyInAnyOrder(predecessorId, successorId)
        assertThat(occupation().generation).isEqualTo(2L)
    }

    @Test
    fun `the transferred owner executes at the same generation and PASS releases it`() {
        seed()
        stubExecution(recover(), submitPass = true)
        assertThat(execute().outcome).isInstanceOf(CapabilityOutcome.AgentCompleted::class.java)
        assertThat(attempt(successorId).status).isEqualTo(AgentAttemptStatus.SUCCEEDED)
        assertThat(occupation().status).isEqualTo(WorktreeExecutionOccupancyStatus.RELEASED)
        assertThat(occupation().generation).isEqualTo(2L)
        verify(exactly = 1) { adapter.createOrRecoverExecution(any(), any(), any()) }
        // The predecessor case is never bound again, so it can never be renamed (the adapter only renames the
        // case of a binding that carries a stepTitleBase, see DefaultAgentOsExecutionAdapterTest).
        verify(exactly = 0) { adapter.createOrRecoverExecution(match { it.caseId == root }, any(), any()) }
    }

    @Test
    fun `a released occupation after an accepted predecessor result is acquired by the sub-case at execution time`() {
        val predecessor = seed()
        stepAttempts.insert(
            scope,
            AgentStepAttemptRecord(namespace, workflow, step, predecessorId, "Writer", "running", 1, "{}"),
        )
        val token =
            results
                .issue(
                    scope,
                    AgentStepResultCapabilityIdentity(
                        attemptId = predecessorId,
                        caseId = root,
                        agentName = "Writer",
                        namespaceId = namespace,
                        workflowId = workflow,
                        stepId = step,
                        briefHash = CanonicalJsonHash.sha256(predecessor.brief!!),
                    ),
                ).token
        assertThat(
            results
                .submit(
                    scope,
                    token,
                    mapper.readTree("""{"status":"FAIL","summary":"Overflow","claims":{"modifiedFiles":[]}}"""),
                    AgentStepResultObservedIdentity(predecessorId, root, "Writer", namespace),
                    null,
                ).created,
        ).isTrue()
        releasePredecessor(predecessor)
        val successor =
            attempts.registerSubCaseRetryTransferringOccupancy(
                scope,
                predecessor,
                DurableAgentAttempt(
                    successorId,
                    child,
                    namespace,
                    workflow,
                    step,
                    2,
                    "Writer",
                    brief = predecessor.brief,
                    contextEnvelope = predecessor.contextEnvelope,
                    environmentRef = environmentId,
                    expectedEnvironmentRevision = 1,
                    rootCaseId = root,
                    parentCaseId = root,
                ),
            )
        assertThat(successor.occupancyGeneration).isNull()
        assertThat(occupation().status).isEqualTo(WorktreeExecutionOccupancyStatus.RELEASED)
        assertThat(occupation().generation).isEqualTo(1L)
        stubExecution(successor, submitPass = false)
        execute()
        assertThat(occupation().status).isEqualTo(WorktreeExecutionOccupancyStatus.ACTIVE)
        assertThat(occupation().ownerId).isEqualTo(owner(successorId))
        assertThat(occupation().generation).isEqualTo(2L)
    }

    @Test
    fun `a foreign owner defers the successor without calling AgentOS`() {
        releasePredecessor(seed())
        occupations.acquire(scope, resource, ownerKind, "other-owner")
        assertThat(recover().occupancyGeneration).isNull()
        val outcome = execute().outcome as CapabilityOutcome.AgentDeferred
        assertThat(outcome.code).isEqualTo("AGENT_WORKTREE_OCCUPIED")
        assertThat(occupation().ownerId).isEqualTo("other-owner")
        assertNoDispatch()
    }

    private fun changeEnvironment(state: WorkEnvironmentState) {
        val environment = environments.findByEnvironmentId(scope, environmentId)!!
        environments.updateState(scope, environment.copy(lifecycleState = state), environment.revision, Instant.now())
    }

    @Test
    fun `a stale environment revision refuses the command before any AgentOS read`() {
        val predecessor = seed()
        changeEnvironment(WorkEnvironmentState.READY)
        assertRefused(post(), "ENVIRONMENT_REVISION_MISMATCH")
        verifyNoAgentOsReads()
        assertUntouched(predecessor)
    }

    @Test
    fun `a busy environment refuses the command before any AgentOS read`() {
        val predecessor = seed()
        changeEnvironment(WorkEnvironmentState.BUSY)
        assertRefused(post(), "ENVIRONMENT_NOT_READY")
        verifyNoAgentOsReads()
        assertUntouched(predecessor)
    }

    private fun verifyNoAgentOsReads() {
        verify(exactly = 0) { proxy.resolveRepoRoot(any(), any()) }
        verify(exactly = 0) { adapter.caseStatus(any(), any()) }
    }

    @Test
    fun `successor refuses execution if the pinned environment revision changed after recovery`() {
        assertExecutionRefused(WorkEnvironmentState.READY)
    }

    @Test
    fun `successor refuses execution if the environment stopped being READY after recovery`() {
        assertExecutionRefused(WorkEnvironmentState.BUSY)
    }

    private fun assertExecutionRefused(state: WorkEnvironmentState) {
        seed()
        recover()
        changeEnvironment(state)
        assertThrows<WorktreeExecutionOccupancyResolutionException> { execute() }
        assertNoDispatch()
    }

    @Test
    fun `non-idle or unavailable roots refuse recovery without side effects`() {
        val predecessor = seed()
        for (status in listOf("RUNNING", "ERROR", "KILLED", null)) {
            every { adapter.caseStatus(root, TEST_USER_ID) } returns status
            assertRefused(post(), if (status == null) "ROOT_STATUS_UNAVAILABLE" else "ROOT_NOT_IDLE", status)
            assertUntouched(predecessor)
        }
    }

    @Test
    fun `the trusted marker refuses new-key repeats both immediately and after the successor fails`() {
        seed()
        recover()
        val pending = instance()
        val occupied = occupation()
        assertThat(pending.instance["status"]).isEqualTo("pending")
        assertRefused(post(pending.revision, "repeat-while-pending"), "ALREADY_RECOVERED")
        assertThat(instance().revision).isEqualTo(pending.revision)
        assertThat(allAttempts()).hasSize(2)
        assertThat(markers()).hasSize(1)
        assertThat(occupation()).isEqualTo(occupied)

        claimAndStart(successorId)
        fail(successorId, "AGENT_PROVIDER_ERROR")
        val failedSteps = listOf(stepJson("failed"))
        val failed =
            pending.copy(
                revision = pending.revision + 1,
                instance = pending.instance + mapOf("status" to "failed", "steps" to failedSteps),
                projection = pending.projection + mapOf("status" to "failed", "steps" to failedSteps),
            )
        assertThat(workflows.updateInstance(scope, namespace, workflow, pending.revision, failed)).isTrue()
        publishFailedProjection(failed)
        workflows.upsertStepState(scope, WorkflowStepStateRecord(namespace, workflow, step, 2, "failed", emptyMap()))
        assertThat(actions()).contains("retry").doesNotContain("retry_in_sub_case")
        assertRefused(post(failed.revision, "repeat-after-failure"), "ALREADY_RECOVERED")
        val replay = post()
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay)["idempotent"]).isEqualTo(true)

        val classic =
            rest.exchange(
                "/api/factory/workflows/$workflow/steps/$step/failed-step-retries",
                HttpMethod.POST,
                HttpEntity(
                    mapOf("namespaceId" to namespace, "expectedRevision" to failed.revision),
                    headers("classic-retry"),
                ),
                jsonType,
            )
        assertThat(classic.statusCode).isEqualTo(HttpStatus.CREATED)
        val classicAttempt = attempt(data(classic)["attemptId"] as String)
        assertThat(classicAttempt.caseId).isEqualTo(child)
        assertThat(classicAttempt.parentCaseId).isEqualTo(root)
        assertThat(classicAttempt.attemptNumber).isEqualTo(3)
    }

    @Test
    fun `a completed run stays sealed after recovery but replays the original request`() {
        seed()
        recover()
        val pending = instance()
        val completed =
            pending.copy(revision = pending.revision + 1, instance = pending.instance + ("status" to "completed"))
        assertThat(workflows.updateInstance(scope, namespace, workflow, pending.revision, completed)).isTrue()
        val fresh = post(completed.revision, "new-key")
        assertThat(fresh.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((fresh.body?.get("error") as Map<*, *>)["code"]).isEqualTo("WORKFLOW_SEALED")
        val replay = post()
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay)["idempotent"]).isEqualTo(true)
        assertThat(allAttempts()).hasSize(2)
    }

    @Test
    fun `a marker from the generic evidence source does not block recovery`() {
        seed()
        evidence.append(
            scope,
            namespace,
            workflow,
            WorkflowEvidenceItem(
                "forged",
                namespace,
                workflow,
                step,
                "sub-case-retry",
                "accepted",
                mapOf("kind" to "factory-control-plane"),
                emptyMap(),
                null,
                null,
            ),
        )
        assertThat(actions()).contains("retry_in_sub_case")
        recover()
    }

    @Test
    fun `an ordinary failed result is not eligible for sub-case recovery`() {
        val predecessor = seed("FACTORY_STEP_RESULT_FAILED")
        assertThat(actions()).contains("retry").doesNotContain("retry_in_sub_case")
        val response = post()
        assertThat(response.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((response.body?.get("error") as Map<*, *>)["code"]).isEqualTo("ACTION_NOT_ALLOWED")
        verifyNoAgentOsReads()
        assertUntouched(predecessor)
    }
}
