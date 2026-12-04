package io.whozoss.factory.workflow

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.*
import io.whozoss.factory.agentattempt.domain.IdempotencyKeyCollisionException
import io.whozoss.factory.agentattempt.persistence.IdempotencyRecord
import io.whozoss.factory.agentattempt.persistence.IdempotencyRepository
import io.whozoss.factory.agentattempt.service.AgentStepQuestionService
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.config.SessionProperties
import io.whozoss.factory.error.FactoryExceptionHandler
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.web.AuthenticatedUserArgumentResolver
import io.whozoss.factory.web.AuthenticationFilter
import io.whozoss.factory.web.LocalDevMembershipResolver
import io.whozoss.factory.web.security.LocalIdentityResolver
import io.whozoss.factory.workflow.domain.*
import io.whozoss.factory.workflow.persistence.*
import io.whozoss.factory.workflow.service.CreateWorkflowRunService
import io.whozoss.factory.workflow.service.OutcomeTransitionService
import io.whozoss.factory.workflow.service.RelaunchWorkflowRunService
import io.whozoss.factory.workflow.service.SessionRunService
import io.whozoss.factory.workflow.service.SessionRunSubmissionService
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import io.whozoss.factory.workflow.web.WorkflowController
import io.whozoss.factory.workstream.WorkstreamService
import io.whozoss.factory.workstream.domain.Workstream
import io.whozoss.factory.workstream.domain.WorkstreamStatus
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder

class WorkflowCorrectionDecisionTest {
    private val scope = TenantScope("org-local-dev", "stream")
    private val namespace = "0d4bd471-df37-43d8-a8f7-c989f95e71d7"
    private val repository = mockk<WorkflowRepository>(relaxed = true)
    private val evidence = mockk<WorkflowEvidenceRepository>(relaxed = true)
    private val interactions = mockk<HumanInteractionRepository>(relaxed = true)
    private val router = mockk<OutcomeTransitionService>(relaxed = true)
    private val idempotency = object : IdempotencyRepository {
        val records = mutableMapOf<String, IdempotencyRecord>()
        override fun find(scope: TenantScope, idempotencyKey: String) = records[idempotencyKey]
        override fun save(scope: TenantScope, idempotencyKey: String, requestHash: String, responsePayload: String) {
            records[idempotencyKey] = IdempotencyRecord(requestHash, responsePayload, "completed")
        }
    }
    private val service = WorkflowService(repository, evidence, interactions, mockk<WorkflowSseHub>(relaxed = true),
        idempotencyRepository = idempotency, objectMapper = jacksonObjectMapper(), outcomeTransitionService = router)

    private val correction = mapOf("cycleId" to "cycle", "status" to "waiting_human", "cycleNumber" to 2,
        "maxCycles" to 2, "triggeringStepId" to "ci", "returnTargetStepId" to "design")
    private val definition = WorkflowDefinitionRecord("type", "1", "hash", mapOf("steps" to listOf(
        mapOf("id" to "design", "name" to "Design", "responsibility" to mapOf("kind" to "agent", "name" to "Architect")),
        mapOf("id" to "ci", "name" to "CI", "dependsOn" to listOf("design"),
            "responsibility" to mapOf("kind" to "code", "name" to "github-pr-checks")),
        mapOf("id" to "review", "name" to "Review", "dependsOn" to listOf("design"),
            "responsibility" to mapOf("kind" to "agent", "name" to "Reviewer")),
    )))

    private fun instanceOf(
        status: String = "waiting_human",
        correction: Map<String, Any?> = this.correction,
        revision: Int = 7,
    ) = WorkflowInstanceRecord(namespace, "wf", revision, "active", null,
        mapOf("workflowType" to "type", "definitionVersion" to "1", "definitionHash" to "hash", "status" to status),
        mapOf("schemaVersion" to "2", "status" to status, "steps" to emptyList<Any>(),
            "stepExecutions" to emptyList<Any>(), "correction" to correction))

    private fun interactionOf(stepId: String = "ci", cycleId: String = "cycle") =
        HumanInteractionRecord("i", namespace, "wf", stepId, "correction_exhausted", "waiting", 1,
            mapOf("correction" to mapOf("cycleId" to cycleId), "executionId" to "exec"))

    private fun setup(instance: WorkflowInstanceRecord = instanceOf(), stepId: String = "ci") {
        every { repository.findInstance(scope, namespace, "wf") } returns instance
        every { repository.findProjection(scope, namespace, "wf") } returns null
        every { repository.findDefinition(scope, "type", "1") } returns definition
        every { interactions.find(scope, namespace, "wf", "i") } returns interactionOf(stepId)
        every { interactions.list(scope, namespace, "wf", true) } returns listOf(interactionOf(stepId))
        every { router.decide(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            OutcomeTransitionService.CorrectionDecisionOutcome(OutcomeTransitionService.CorrectionDecision.STOP, "evidence", "failed", 8, null)
    }

    private fun decide(
        decision: String = "stop_correction",
        guidance: String? = null,
        revision: Int = 7,
        key: String = "key",
    ) = service.decideCorrection(scope, namespace, "wf", "i", revision, decision, guidance, "alice", key)

    private fun MockKMatcherScope.anyDecide() =
        router.decide(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())

    private fun assertWorkflowError(action: () -> Unit, code: String, status: Int) {
        assertThatThrownBy { action() }.isInstanceOf(WorkflowException::class.java)
            .hasFieldOrPropertyWithValue("errorCode", code).hasFieldOrPropertyWithValue("statusCode", status)
    }

    // ---- allowedActions / blockers ----

    private fun actions(canReply: Boolean = true) = service.workflowActions(scope, namespace, "wf", canReply, "alice")

    @Test
    fun `a waiting exhausted run advertises continue and stop with the instance revision and the blocker`() {
        setup(stepId = "review", instance = instanceOf(correction = correction + ("triggeringStepId" to "review")))
        val result = actions()
        assertThat(result.allowedActions.map { it.type })
            .containsExactly(WorkflowActionTypes.CONTINUE_CORRECTION, WorkflowActionTypes.STOP_CORRECTION)
        assertThat(result.allowedActions).allSatisfy {
            assertThat(it.expectedRevision).isEqualTo(7)
            assertThat(it.interactionId).isEqualTo("i")
            assertThat(it.stepId).isEqualTo("review")
        }
        assertThat(result.allowedActions.map { it.label }).containsExactly("Continue (+1 cycle)", "Stop run")
        val blocker = result.blockers.single { it.code == WorkflowBlockerCodes.WAITING_HUMAN_INTERACTION }
        assertThat(blocker.details).isEqualTo("CORRECTION_EXHAUSTED")
        assertThat(blocker.message).contains("2/2 cycles", "'review'", "returns to 'design'").doesNotContain("re-check CI")
    }

    @Test
    fun `recheck_ci is advertised only when the triggering step is the github-pr-checks code step`() {
        setup()
        val result = actions()
        assertThat(result.allowedActions.map { it.type }).containsExactly(
            WorkflowActionTypes.CONTINUE_CORRECTION, WorkflowActionTypes.STOP_CORRECTION, WorkflowActionTypes.RECHECK_CI)
        assertThat(result.allowedActions.last().label).isEqualTo("Recheck CI")
        assertThat(result.blockers.single { it.details == "CORRECTION_EXHAUSTED" }.message).contains("re-check CI")
    }

    @Test
    fun `no correction action without canReply but the blocker stays`() {
        setup()
        val result = actions(canReply = false)
        assertThat(result.allowedActions).isEmpty()
        assertThat(result.blockers.map { it.details }).contains("CORRECTION_EXHAUSTED")
    }

    @Test
    fun `no correction action on a sealed run`() {
        for (status in listOf("failed", "completed")) {
            setup(instance = instanceOf(status = status))
            assertThat(actions().allowedActions).describedAs(status).isEmpty()
        }
    }

    @Test
    fun `no correction action when the correction is no longer waiting or belongs to another cycle`() {
        setup(instance = instanceOf(correction = correction + ("status" to "active")))
        assertThat(actions().allowedActions).isEmpty()
        setup(instance = instanceOf(correction = correction + ("cycleId" to "another-cycle")))
        assertThat(actions().allowedActions).isEmpty()
    }

    @Test
    fun `the generic reply refuses a correction_exhausted interaction and names the new route`() {
        every { interactions.find(scope, namespace, "wf", "i") } returns interactionOf()
        assertThatThrownBy { service.replyInteraction(scope, namespace, "wf", "i", 1, "continue_correction", null, "alice") }
            .isInstanceOf(WorkflowException::class.java)
            .hasFieldOrPropertyWithValue("errorCode", WorkflowErrorCodes.ACTION_NOT_ALLOWED)
            .hasMessageContaining("POST /workflows/{id}/correction-decisions")
    }

    // ---- decideCorrection ----

    @Test
    fun `stop is idempotent and a changed request collides`() {
        setup()
        val first = decide()
        val replay = decide()
        assertThat(first.status).isEqualTo(200)
        assertThat((replay.data as Map<*, *>)["idempotent"]).isEqualTo(true)
        verify(exactly = 1) { anyDecide() }
        assertThatThrownBy { decide(decision = "recheck_ci") }.isInstanceOf(IdempotencyKeyCollisionException::class.java)
    }

    @Test
    fun `the router receives the caller revision and the decision is recorded in the idempotency store`() {
        setup()
        decide()
        verify(exactly = 1) {
            router.decide(scope, namespace, "wf", any(), any(), 7, OutcomeTransitionService.CorrectionDecision.STOP, "", "alice", "", null)
        }
        assertThat(idempotency.records).hasSize(1)
    }

    @Test
    fun `a stale revision or a sealed run write nothing`() {
        setup()
        assertWorkflowError({ decide(revision = 6, key = "a") }, WorkflowErrorCodes.REVISION_CONFLICT, 409)
        setup(instance = instanceOf(status = "failed"))
        assertWorkflowError({ decide(key = "b") }, WorkflowErrorCodes.WORKFLOW_SEALED, 409)
        assertThat(idempotency.records).isEmpty()
        verify(exactly = 0) { anyDecide() }
    }

    @Test
    fun `guidance over 4000 characters, or with stop, is a 400 before any write`() {
        setup()
        assertWorkflowError({ decide("continue_correction", "x".repeat(4001), key = "a") }, WorkflowErrorCodes.INVALID_REQUEST, 400)
        assertWorkflowError({ decide("stop_correction", "not allowed", key = "b") }, WorkflowErrorCodes.INVALID_REQUEST, 400)
        assertWorkflowError({ decide("unknown", key = "c") }, WorkflowErrorCodes.INVALID_REQUEST, 400)
        assertThat(idempotency.records).isEmpty()
        verify(exactly = 0) { anyDecide() }
    }

    @Test
    fun `an unresolvable repository root refuses continue and recheck before any write while stop needs none`() {
        setup()
        assertWorkflowError({ decide("continue_correction", "go", key = "a") }, WorkflowErrorCodes.INVALID_REQUEST, 400)
        assertWorkflowError({ decide("recheck_ci", key = "b") }, WorkflowErrorCodes.INVALID_REQUEST, 400)
        verify(exactly = 0) { anyDecide() }
        assertThat(decide("stop_correction", key = "c").status).isEqualTo(200)
    }

    @Test
    fun `a resolved repository root reaches the router for continue`() {
        val proxy = mockk<AgentOsProxyClient>()
        every { proxy.resolveRepoRoot(namespace, "alice") } returns "/repo"
        val withRoot = WorkflowService(repository, evidence, interactions, mockk<WorkflowSseHub>(relaxed = true),
            agentOsProxyClient = proxy, idempotencyRepository = idempotency, objectMapper = jacksonObjectMapper(),
            outcomeTransitionService = router)
        setup()
        withRoot.decideCorrection(scope, namespace, "wf", "i", 7, "continue_correction", "  focus on X ", "alice", "k")
        verify(exactly = 1) {
            router.decide(scope, namespace, "wf", any(), any(), 7, OutcomeTransitionService.CorrectionDecision.CONTINUE, "focus on X", "alice", "/repo", null)
        }
    }

    @Test
    fun `a REVISION_CONFLICT raised by the router is a 409 and nothing is saved in the idempotency store`() {
        setup()
        every { anyDecide() } throws workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        assertWorkflowError({ decide() }, WorkflowErrorCodes.REVISION_CONFLICT, 409)
        assertThat(idempotency.records).isEmpty()
    }

    @Test
    fun `correction conflicts raised by the router keep their typed 409 code`() {
        setup()
        for (code in listOf(WorkflowErrorCodes.CORRECTION_SCOPE_ACTIVE, WorkflowErrorCodes.CORRECTION_ATTEMPT_ACTIVE,
            WorkflowErrorCodes.CORRECTION_STEP_CONFLICT, WorkflowErrorCodes.CORRECTION_DECISION_COLLISION)) {
            every { anyDecide() } throws workflowException(code)
            assertWorkflowError({ decide(key = code) }, code, 409)
        }
        assertThat(idempotency.records).isEmpty()
    }

    // ---- HTTP route ----

    private val workstreams = mockk<WorkstreamService>().also {
        every { it.findByNamespace("org-local-dev", namespace) } returns
            Workstream("org-local-dev", "stream", namespace, "Launch workstream", WorkstreamStatus.ACTIVE)
    }
    private val mvc = MockMvcBuilders.standaloneSetup(WorkflowController(service, mockk(relaxed = true), mockk<RelaunchWorkflowRunService>(relaxed = true),
        mockk<SessionRunService>(relaxed = true), mockk<SessionRunSubmissionService>(relaxed = true), mockk<SessionProperties>(relaxed = true),
        mockk<AgentOsProxyClient>(relaxed = true), workstreams, mockk<DurableAgentAttemptService>(relaxed = true),
        mockk<AgentStepQuestionService>(relaxed = true)))
        .setControllerAdvice(FactoryExceptionHandler())
        .setCustomArgumentResolvers(AuthenticatedUserArgumentResolver())
        .addFilters<StandaloneMockMvcBuilder>(AuthenticationFilter(LocalIdentityResolver { "alice" }, LocalDevMembershipResolver()))
        .build()

    private val route = "/api/factory/workflows/wf/correction-decisions"
    private fun body(extra: String = "") =
        """{"namespaceId":"$namespace","interactionId":"i","expectedRevision":7,"decision":"stop_correction"$extra}"""

    @Test
    fun `the route answers 400 on an unknown field or a missing Idempotency-Key`() {
        setup()
        mvc.perform(post(route).header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON).content(body(",\"extra\":1")))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"))
        mvc.perform(post(route).contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"))
        mvc.perform(post(route).header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON).content(body(",\"guidance\":3")))
            .andExpect(status().isBadRequest)
        verify(exactly = 0) { anyDecide() }
    }

    @Test
    fun `the route answers 200 for a valid decision and 200 idempotent for its replay`() {
        setup()
        mvc.perform(post(route).header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.decision").value("stop_correction"))
            .andExpect(jsonPath("$.data.idempotent").value(false))
            .andExpect(jsonPath("$.data.status").value("failed"))
        mvc.perform(post(route).header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isOk).andExpect(jsonPath("$.data.idempotent").value(true))
        verify(exactly = 1) { anyDecide() }
    }

    @Test
    fun `the route renders a conflict of the router as its typed 409`() {
        setup()
        every { anyDecide() } throws workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        mvc.perform(post(route).header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isConflict).andExpect(jsonPath("$.error.code").value("REVISION_CONFLICT"))
    }
}
