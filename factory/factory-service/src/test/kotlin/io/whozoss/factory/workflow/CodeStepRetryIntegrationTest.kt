package io.whozoss.factory.workflow

import io.mockk.every
import io.mockk.mockk
import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.agentattempt.service.OutboxDrainService
import io.whozoss.factory.capability.CapabilityExecution
import io.whozoss.factory.capability.CapabilityExecutionService
import io.whozoss.factory.capability.CapabilityOutcome
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.workflow.domain.ControllerExecutionInput
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.WorkflowStartCommand
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.OutcomeTransitionService
import io.whozoss.factory.workflow.service.SessionRunService
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import io.whozoss.factory.workstream.domain.Workstream
import io.whozoss.factory.workstream.domain.WorkstreamStatus
import io.whozoss.factory.workstream.persistence.Neo4jWorkstreamRepository
import io.whozoss.factory.worktree.persistence.Neo4jWorktreeExecutionOccupancyRepository
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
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
import org.springframework.transaction.PlatformTransactionManager

@Import(CodeStepRetryIntegrationTest.ProxyConfiguration::class)
class CodeStepRetryIntegrationTest : Neo4jDomainIntegrationTest() {
    @TestConfiguration
    class ProxyConfiguration {
        @Bean
        @Primary
        fun retryProxy(): AgentOsProxyClient = mockk(relaxed = true)
    }

    @Autowired private lateinit var rest: TestRestTemplate
    @Autowired private lateinit var proxy: AgentOsProxyClient
    @Autowired private lateinit var workflows: WorkflowService
    @Autowired private lateinit var repository: WorkflowRepository
    @Autowired private lateinit var evidence: WorkflowEvidenceRepository
    @Autowired private lateinit var interactions: HumanInteractionRepository
    @Autowired private lateinit var sse: WorkflowSseHub
    @Autowired private lateinit var router: OutcomeTransitionService
    @Autowired private lateinit var attempts: DurableAgentAttemptService
    @Autowired private lateinit var transactions: PlatformTransactionManager
    @Autowired private lateinit var workstreams: Neo4jWorkstreamRepository
    @Autowired private lateinit var occupations: Neo4jWorktreeExecutionOccupancyRepository
    @TempDir lateinit var root: Path

    private val namespace = "81e2d8db-50df-45e9-8295-2a30f7658388"
    private val id = "wf-code-retry"
    private val cockpit = "/api/factory/workflows/$id"
    private val facade = "/api/factory/workstream-service/workflows/$id"
    private val clock = object : Clock() {
        var now: Instant = Instant.parse("2026-06-01T10:00:00Z")
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }
    private val capability = mockk<CapabilityExecutionService>(relaxed = true)
    private val calls = mutableListOf<String>()
    private var green = false
    private var failCi = false
    private var failDesign = false

    @BeforeEach
    fun configure() {
        calls.clear()
        green = false
        failCi = false
        failDesign = false
        workstreams.create(scope, Workstream(
            organizationId = scope.organizationId, workstreamId = scope.workstreamId,
            namespaceId = namespace, name = "Retry tests", status = WorkstreamStatus.ACTIVE,
        ))
        every { proxy.resolveRepoRoot(namespace, any()) } returns root.toString()
        every { capability.resolveAndRecord(any(), any(), any(), any(), any(), any(), any()) } answers {
            val step = arg<WorkflowStepDefinition>(3)
            calls += step.id
            CapabilityExecution(when {
                step.id == "design" && failDesign -> CapabilityOutcome.AgentFailed(step.id, "Dev", "AGENT_PROVIDER_ERROR", "Unavailable")
                step.id != "ci" -> CapabilityOutcome.AgentCompleted(step.id, "Dev", "PASS", emptyMap())
                failCi -> error("CI execution failed")
                green -> CapabilityOutcome.CiChecksCompleted("ci", true, 7, "https://github.com/o/r/pull/7", "a".repeat(40), "feat", emptyList(), emptyList())
                else -> CapabilityOutcome.ExternalPending("ci", "ci-checks", "CI_CHECKS_PENDING", "Checks running")
            })
        }
    }

    private fun start(outcomeManaged: Boolean = false): SessionRunService {
        fun step(id: String, kind: String, name: String, dependsOn: List<String>): Map<String, Any?> = mapOf(
            "id" to id, "name" to id, "responsibility" to mapOf("kind" to kind, "name" to name), "dependsOn" to dependsOn,
        )
        val ci = step("ci", "code", "github-pr-checks", listOf("design")) + if (outcomeManaged) {
            mapOf("outcomeTransitions" to mapOf("fail" to mapOf("action" to "return", "target" to "design")))
        } else emptyMap()
        val raw = mapOf(
            "schemaVersion" to "1", "workflowType" to id, "version" to "1.0.0", "title" to id,
            "steps" to listOf(step("design", "agent", "Dev", emptyList()), ci, step("after", "agent", "Dev", listOf("ci"))),
        )
        val valid = WorkflowDefinitionValidator.validate(raw) as WorkflowDefinitionValidation.Valid
        workflows.registerDefinition(scope, WorkflowDefinitionRecord(id, "1.0.0", hashWorkflowDefinition(valid.definition), valid.definition))
        assertThat(workflows.start(scope, namespace, WorkflowStartCommand(id, id, id),
            ControllerExecutionInput(runtimeId = "test", kind = "agentos", agentId = "runner", namespaceId = namespace),
            ownerExternalUserId = TEST_USER_ID).status).isEqualTo(201)
        return SessionRunService(repository, evidence, interactions, capability, sse,
            transactionManager = transactions, clock = clock, outboxDrainService = mockk<OutboxDrainService>(relaxed = true),
            outcomeTransitionService = router)
    }

    private fun request(method: HttpMethod, path: String, body: Map<String, Any?>? = null, key: String? = null) =
        rest.exchange("$path?namespaceId=$namespace", method, HttpEntity(body, HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
            key?.let { set("Idempotency-Key", it) }
        }), object : ParameterizedTypeReference<Map<String, Any?>>() {})

    private fun state(stepId: String) = repository.findStepStates(scope, namespace, id).single { it.stepId == stepId }
    private fun instance() = requireNotNull(repository.findInstance(scope, namespace, id))
    private fun timeout(session: SessionRunService) {
        assertThat(session.runSession(scope, namespace, id, root).status).isEqualTo("waiting_external")
        clock.now = clock.now.plusSeconds(1801)
        assertThat(session.runSession(scope, namespace, id, root).status).isEqualTo("failed")
        assertThat(state("after").status).isEqualTo("blocked")
    }

    @Test
    fun `classic retry is advertised in both channels and gives a second distinct polling window`() {
        val session = start()
        timeout(session)
        val cockpitActions = request(HttpMethod.GET, "$cockpit/actions").body?.get("data") as Map<*, *>
        val requestFields = setOf("type", "stepId", "stepKind", "expectedRevision")
        val expected = (cockpitActions["allowedActions"] as List<*>).filterIsInstance<Map<*, *>>()
            .filter { it["type"] in listOf("retry", "retry_in_sub_case") }.map { it.filterKeys { key -> key in requestFields } }
        assertThat(expected.single()["stepKind"]).isEqualTo("code")
        assertThat(expected.single()["expectedRevision"]).isEqualTo(instance().revision)
        val blocker = (cockpitActions["blockers"] as List<*>).filterIsInstance<Map<*, *>>()
            .single { it["stepId"] == "ci" && it["code"] == "ATTEMPT_FAILED" }
        assertThat(blocker["details"]).isEqualTo("POLL_TIMEOUT_EXCEEDED")
        val facadeState = request(HttpMethod.GET, facade).body?.get("data") as Map<*, *>
        assertThat(facadeState["allowedActions"]).isEqualTo(expected)
        val body = mapOf("stepId" to "ci", "expectedRevision" to instance().revision)
        val first = request(HttpMethod.POST, "$facade/retries", body)
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat((first.body?.get("data") as Map<*, *>)["queued"]).isEqualTo(true)
        val replay = request(HttpMethod.POST, "$facade/retries", body)
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat((replay.body?.get("data") as Map<*, *>)["idempotent"]).isEqualTo(true)
        val freshStart = clock.now
        timeout(session)
        val failures = evidence.list(scope, namespace, id, "ci").filter { it.facts["code"] == "POLL_TIMEOUT_EXCEEDED" }
        assertThat(failures.map { it.idempotencyKey }).hasSize(2).doesNotHaveDuplicates()
        assertThat(failures.last().facts["firstPollStartedAt"]).isEqualTo(freshStart.toString())
        assertThat(failures.last().facts["pollCount"]).isEqualTo(1)
        assertThat(calls).containsExactly("design", "ci", "ci")
        assertThat(evidence.list(scope, namespace, id, "ci").count { it.kind == "failed-step-retry" }).isEqualTo(1)
    }

    @Test
    fun `agent retry is advertised with the same target revision in both channels`() {
        val session = start()
        failDesign = true
        assertThat(session.runSession(scope, namespace, id, root).status).isEqualTo("failed")
        attempts.register(scope, DurableAgentAttempt(
            attemptId = "design-failed", namespaceId = namespace, workflowId = id, stepId = "design",
            attemptNumber = 1, agentName = "Dev", caseId = "design-case", brief = "Design", contextEnvelope = "{}",
        ))
        attempts.claim(scope, namespace, id, "design", "design-failed", "owner-1")
        attempts.transition(scope, namespace, id, "design", "design-failed", "owner-1", AgentAttemptStatus.STARTING)
        attempts.transition(scope, namespace, id, "design", "design-failed", "owner-1", AgentAttemptStatus.RUNNING)
        attempts.finalize(
            scope, namespace, id, "design", "design-failed", "owner-1",
            AgentAttemptStatus.FAILED, failureCode = "AGENT_PROVIDER_ERROR",
        )
        val actions = request(HttpMethod.GET, "$cockpit/actions").body?.get("data") as Map<*, *>
        val expected = (actions["allowedActions"] as List<*>).filterIsInstance<Map<*, *>>()
            .single { it["type"] == "retry" }.filterKeys { it in setOf("type", "stepId", "stepKind", "expectedRevision") }
        assertThat(expected["stepKind"]).isEqualTo("agent")
        val state = request(HttpMethod.GET, facade).body?.get("data") as Map<*, *>
        assertThat(state["allowedActions"]).isEqualTo(listOf(expected))
    }

    @Test
    fun `a matching owner is released and the Cockpit identity is audited`() {
        val session = start()
        timeout(session)
        val resource = "local-worktree:$root"
        val retained = occupations.acquire(scope, resource, "code", "code:retained")
        evidence.append(scope, namespace, id, WorkflowEvidenceItem(
            "retained-ci", namespace, id, "ci", "worktree-occupancy", "acquired",
            mapOf("kind" to "factory-code-occupancy"),
            mapOf("ownerKind" to "code", "ownerId" to "code:retained", "resourceIdentity" to resource, "generation" to retained.generation),
            null, null,
        ))
        val body = mapOf("namespaceId" to namespace, "expectedRevision" to instance().revision)
        assertThat(request(HttpMethod.POST, "$cockpit/steps/ci/failed-step-retries", body, "release-ci").statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(occupations.find(resource)?.status?.name).isEqualTo("RELEASED")
        val audit = evidence.list(scope, namespace, id, "ci").single { it.kind == "failed-step-retry" }
        val reconciliation = audit.facts["occupancyReconciliation"] as Map<*, *>
        assertThat(reconciliation["released"]).isEqualTo(true)
        assertThat(reconciliation["authorizedBy"]).isEqualTo(TEST_USER_ID)
        assertThat(reconciliation["channel"]).isEqualTo("cockpit")
        assertThat(reconciliation["humanAttested"]).isEqualTo(false)
        assertThat(reconciliation["quiescenceProven"]).isEqualTo(false)
    }

    @Test
    fun `retry audits which caller authorized release and leaves a newer owner untouched`() {
        val session = start()
        timeout(session)
        // A CI capability normally never acquires occupancy. Seed the same journal shape as a retaining code capability.
        val resource = "local-worktree:$root"
        val prior = occupations.acquire(scope, resource, "code", "code:previous")
        evidence.append(scope, namespace, id, WorkflowEvidenceItem(
            "occupancy-ci", namespace, id, "ci", "worktree-occupancy", "acquired",
            mapOf("kind" to "factory-code-occupancy"),
            mapOf("ownerKind" to "code", "ownerId" to "code:previous", "resourceIdentity" to resource, "generation" to prior.generation),
            null, null,
        ))
        occupations.release(scope, resource, "code", "code:previous", prior.generation)
        val current = occupations.acquire(scope, resource, "code", "code:other")
        val body = mapOf("stepId" to "ci", "expectedRevision" to instance().revision)
        assertThat(request(HttpMethod.POST, "$facade/retries", body).statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(occupations.find(resource)).isEqualTo(current)
        val audit = evidence.list(scope, namespace, id, "ci").single { it.kind == "failed-step-retry" }
        val reconciliation = audit.facts["occupancyReconciliation"] as Map<*, *>
        assertThat(reconciliation["released"]).isEqualTo(false)
        assertThat(reconciliation["authorizedBy"]).isEqualTo(TEST_USER_ID)
        assertThat(reconciliation["channel"]).isEqualTo("factory-workstream")
        assertThat(reconciliation["humanAttested"]).isEqualTo(false)
        assertThat(reconciliation["quiescenceProven"]).isEqualTo(false)
    }

    @Test
    fun `an execution exception is attributed to the durable code execution`() {
        val session = start(outcomeManaged = true)
        failCi = true
        assertThat(session.runSession(scope, namespace, id, root).status).isEqualTo("failed")
        val failure = evidence.list(scope, namespace, id, "ci").single { it.facts["code"] == "STEP_EXECUTION_ERROR" }
        val execution = state("ci").payload["execution"] as Map<*, *>
        assertThat(failure.facts["executionId"]).isEqualTo(execution["executionId"])
    }

    @Test
    fun `exhausted correction budget suppresses and refuses retry`() {
        val session = start(outcomeManaged = true)
        timeout(session)
        val failed = instance()
        val exhausted = failed.copy(revision = failed.revision + 1,
            projection = failed.projection + ("correction" to mapOf("status" to "waiting_human")))
        assertThat(repository.updateInstance(scope, namespace, id, failed.revision, exhausted)).isTrue()
        val actions = request(HttpMethod.GET, "$cockpit/actions").body?.get("data") as Map<*, *>
        assertThat((actions["allowedActions"] as List<*>).filterIsInstance<Map<*, *>>().none { it["type"] == "retry" }).isTrue()
        val response = request(HttpMethod.POST, "$cockpit/steps/ci/failed-step-retries",
            mapOf("namespaceId" to namespace, "expectedRevision" to exhausted.revision), "exhausted-ci")
        assertThat(response.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((response.body?.get("error") as Map<*, *>)["code"]).isEqualTo("ACTION_NOT_ALLOWED")
    }

    @Test
    fun `outcome retry opens a new execution in the same cycle and resumes downstream work`() {
        val session = start(outcomeManaged = true)
        timeout(session)
        val before = instance()
        val body = mapOf("namespaceId" to namespace, "expectedRevision" to before.revision)
        assertThat(request(HttpMethod.POST, "$cockpit/steps/ci/failed-step-retries", body, "retry-ci").statusCode).isEqualTo(HttpStatus.CREATED)
        val after = instance()
        val ledger = (after.projection["stepExecutions"] as List<*>).filterIsInstance<Map<*, *>>().filter { it["stepId"] == "ci" }
        assertThat(ledger).hasSize(2)
        assertThat(ledger.last()["retryOfExecutionId"]).isEqualTo(ledger.first()["executionId"])
        assertThat(ledger.last()["cycleNumber"]).isEqualTo(ledger.first()["cycleNumber"])
        assertThat(after.projection["correctionCounts"]).isEqualTo(before.projection["correctionCounts"])
        assertThat(session.runSession(scope, namespace, id, root).status).isEqualTo("waiting_external")
        val poll = state("ci").payload["poll"] as Map<*, *>
        assertThat(poll["firstPollStartedAt"]).isEqualTo(clock.now.toString())
        assertThat(poll["pollCount"]).isEqualTo(1)
        green = true
        clock.now = clock.now.plusSeconds(61)
        assertThat(session.runSession(scope, namespace, id, root).status).isEqualTo("completed")
        assertThat(calls).containsExactly("design", "ci", "ci", "ci", "after")
        assertThat(request(HttpMethod.POST, "$cockpit/steps/ci/failed-step-retries", body, "retry-ci").statusCode).isEqualTo(HttpStatus.OK)
        val sealed = request(HttpMethod.POST, "$facade/retries", mapOf("stepId" to "ci", "expectedRevision" to instance().revision))
        assertThat(sealed.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((sealed.body?.get("error") as Map<*, *>)["code"]).isEqualTo("WORKFLOW_SEALED")
    }
}

