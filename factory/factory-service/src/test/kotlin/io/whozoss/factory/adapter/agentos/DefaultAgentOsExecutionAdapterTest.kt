package io.whozoss.factory.adapter.agentos

import io.mockk.every
import io.mockk.mockk
import io.whozoss.factory.persistence.TenantScope
import java.io.InterruptedIOException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.ExpectedCount
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.ResponseCreator
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist
import org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withServerError
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient

/**
 * Tests of [DefaultAgentOsExecutionAdapter]: REST operations against a
 * `MockRestServiceServer` (mirroring `AgentOsAgentTurnTest`), SSE observation
 * against the in-process [FakeAgentOsSseServer].
 */
class DefaultAgentOsExecutionAdapterTest {

    private val baseUrl = "http://agentos.test"
    private val eventsUrl = "$baseUrl/api/case-events/by-parentId/case-1"

    private lateinit var sseServer: FakeAgentOsSseServer

    @BeforeEach
    fun startSseServer() {
        sseServer = FakeAgentOsSseServer()
    }

    @AfterEach
    fun stopSseServer() {
        sseServer.close()
    }

    private fun build(
        sseClientFactory: (String) -> AgentOsSseClient = { AgentOsSseClient(it) },
    ): Pair<DefaultAgentOsExecutionAdapter, MockRestServiceServer> {
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        return DefaultAgentOsExecutionAdapter(builder, baseUrl, sseClientFactory) to server
    }

    private fun sseFactory(
        humanWaitTimeoutMs: Long = AgentOsSseClient.DEFAULT_HUMAN_WAIT_TIMEOUT_MS,
    ): (String) -> AgentOsSseClient = {
        AgentOsSseClient(
            baseUrl = sseServer.baseUrl,
            backoffBaseMs = 5,
            backoffMaxMs = 20,
            maxReconnects = 3,
            stallTimeoutMs = 150,
            humanWaitTimeoutMs = humanWaitTimeoutMs,
        )
    }

    @Test
    fun `createOrRecoverExecution is idempotent by attemptId - the case is created only once`() {
        val (adapter, server) = build()
        // Cold cache: the deterministic case id does not exist remotely yet.
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(header("X-External-User-Id", "user-1"))
            .andExpect(headerDoesNotExist("X-External-Context-Attempt-Id"))
            .andExpect(headerDoesNotExist("X-External-Context-Capability-Token"))
            .andExpect(headerDoesNotExist("X-External-Context-Secret"))
            .andExpect(headerDoesNotExist("X-External-Context-Agent-Name"))
            .andExpect(jsonPath("$.id").value("case-1"))
            .andExpect(jsonPath("$.delegation").value(false))
            .andExpect(jsonPath("$.attemptId").doesNotExist())
            .andExpect(jsonPath("$.capabilityToken").doesNotExist())
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))

        val created = adapter.createOrRecoverExecution(
            namespaceId = "ns-1",
            workflowId = "wf-1",
            stepId = "step-1",
            externalUserId = "user-1",
            attemptId = "attempt-1",
            capabilityToken = "token-1",
            caseId = "case-1",
        )
        val recovered = adapter.createOrRecoverExecution(
            namespaceId = "ns-1",
            workflowId = "wf-1",
            stepId = "step-1",
            externalUserId = "user-1",
            attemptId = "attempt-1",
            capabilityToken = "token-1",
            caseId = "case-1",
        )

        assertThat(created).isEqualTo(CaseHandle("case-1", "ns-1", recovered = false))
        assertThat(recovered).isEqualTo(CaseHandle("case-1", "ns-1", recovered = true))
        server.verify() // a single POST /api/cases — the second call recovered from the hot cache
    }

    @Test
    fun `a supplied persisted run title is sent unchanged to AgentOS`() {
        val (adapter, server) = build()
        val runTitle = "WZ-35278 — Corriger le renouvellement silencieux des jetons"
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(jsonPath("$.title").value(runTitle))
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))

        adapter.createOrRecoverExecution(
            TrustedCaseBinding(caseId = "case-1", attemptId = "attempt-1", namespaceId = "ns-1", title = runTitle),
            workflowId = "wf-1",
            stepId = "step-1",
        )

        server.verify()
    }

    @Test
    fun `a following agent case uses the configured agent name as title`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-2")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(jsonPath("$.title").value("Reviewer"))
            .andExpect(jsonPath("$.parentCaseId").value("case-1"))
            .andRespond(withSuccess("""{"id":"case-2","namespaceId":"ns-1","parentCaseId":"case-1"}""", MediaType.APPLICATION_JSON))

        adapter.createOrRecoverExecution(
            TrustedCaseBinding(
                caseId = "case-2",
                attemptId = "attempt-2",
                namespaceId = "ns-1",
                parentCaseId = "case-1",
                agentName = "Reviewer",
                title = "Reviewer",
            ),
            workflowId = "wf-1",
            stepId = "review",
        )

        server.verify()
    }

    @Test
    fun `without an explicit title no title is sent so AgentOS applies its default naming`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(jsonPath("$.title").doesNotExist())
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))

        adapter.createOrRecoverExecution(
            TrustedCaseBinding(caseId = "case-1", attemptId = "attempt-1", namespaceId = "ns-1"),
            workflowId = "wf-1",
            stepId = "step-1",
        )

        server.verify()
    }

    @Test
    fun `a blank explicit title also sends no title`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(jsonPath("$.title").doesNotExist())
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))

        adapter.createOrRecoverExecution(
            TrustedCaseBinding(caseId = "case-1", attemptId = "attempt-1", namespaceId = "ns-1", title = "   "),
            workflowId = "wf-1",
            stepId = "step-1",
        )

        server.verify()
    }

    @Test
    fun `cold cache recovery never posts a title update`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(
            withSuccess(
                """{"id":"case-1","namespaceId":"ns-1","title":"Existing title"}""",
                MediaType.APPLICATION_JSON,
            ),
        )

        val handle = adapter.createOrRecoverExecution(
            TrustedCaseBinding(
                caseId = "case-1",
                attemptId = "attempt-1",
                namespaceId = "ns-1",
                title = "New Factory title",
            ),
            workflowId = "wf-1",
            stepId = "step-1",
        )

        assertThat(handle.recovered).isTrue()
        server.verify()
    }

    private fun subCaseBinding(title: String, base: String? = "Step B", parent: String? = "root-1", user: String? = "actor-1") =
        TrustedCaseBinding(
            caseId = "case-1",
            attemptId = "attempt-2",
            namespaceId = "ns-1",
            parentCaseId = parent,
            externalUserId = user,
            title = title,
            stepTitleBase = base,
        )

    private fun remoteCase(title: String, parent: String = "root-1") =
        withSuccess(
            """{"id":"case-1","namespaceId":"ns-1","parentCaseId":"$parent","title":"$title"}""",
            MediaType.APPLICATION_JSON,
        )

    @Test
    fun `a reused sub-case still titled with its step name is renamed once to the new attempt title`() {
        for (current in listOf("Step B", "Step B #2")) {
            val (adapter, server) = build()
            server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(remoteCase(current))
            server.expect(requestTo("$baseUrl/api/cases/case-1"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.method(org.springframework.http.HttpMethod.PUT))
                .andExpect(header("X-External-User-Id", "actor-1"))
                .andExpect(jsonPath("$.title").value("Step B #3"))
                .andExpect(jsonPath("$.namespaceId").value("ns-1"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON))

            val handle = adapter.createOrRecoverExecution(subCaseBinding("Step B #3"), "wf-1", "step-b")

            assertThat(handle.recovered).isTrue()
            server.verify()
        }
    }

    @Test
    fun `a reused sub-case already carrying the target title is not renamed`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(remoteCase("Step B #2"))

        adapter.createOrRecoverExecution(subCaseBinding("Step B #2"), "wf-1", "step-b")

        server.verify() // GET only: no PUT
    }

    @Test
    fun `a sub-case renamed by hand or titled differently is never touched`() {
        for (current in listOf("My notes", "Step B revisited", "Step B #x", "Step B #2 bis", "Other step #2")) {
            val (adapter, server) = build()
            server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(remoteCase(current))

            adapter.createOrRecoverExecution(subCaseBinding("Step B #3"), "wf-1", "step-b")

            server.verify()
        }
    }

    @Test
    fun `a root binding without step title base is never renamed`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(remoteCase("Step B", parent = ""))

        adapter.createOrRecoverExecution(
            subCaseBinding("Entry", base = null, parent = null),
            "wf-1",
            "step-a",
        )

        server.verify()
    }

    @Test
    fun `a rename refused or failing never fails the turn`() {
        for (failure in listOf(withStatus(HttpStatus.FORBIDDEN), withServerError())) {
            val (adapter, server) = build()
            server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(remoteCase("Step B"))
            server.expect(requestTo("$baseUrl/api/cases/case-1"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.method(org.springframework.http.HttpMethod.PUT))
                .andRespond(failure)

            val handle = adapter.createOrRecoverExecution(subCaseBinding("Step B #2"), "wf-1", "step-b")

            assertThat(handle).isEqualTo(CaseHandle("case-1", "ns-1", recovered = true))
            server.verify()
        }
    }

    @Test
    fun `without a remote case the title travels in the creation POST and nothing is renamed`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(jsonPath("$.title").value("Step B #2"))
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1","parentCaseId":"root-1"}""", MediaType.APPLICATION_JSON))

        val handle = adapter.createOrRecoverExecution(subCaseBinding("Step B #2"), "wf-1", "step-b")

        assertThat(handle.recovered).isFalse()
        server.verify()
    }

    @Test
    fun `parentCaseId is sent in the POST body when present`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(jsonPath("$.id").value("case-1"))
            .andExpect(jsonPath("$.parentCaseId").value("parent-1"))
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1","parentCaseId":"parent-1"}""", MediaType.APPLICATION_JSON))

        val handle = adapter.createOrRecoverExecution(
            TrustedCaseBinding(
                caseId = "case-1",
                attemptId = "attempt-1",
                namespaceId = "ns-1",
                parentCaseId = "parent-1",
            ),
            workflowId = "wf-1",
            stepId = "step-1",
        )

        assertThat(handle).isEqualTo(CaseHandle("case-1", "ns-1", recovered = false))
        server.verify()
    }

    @Test
    fun `parentCaseId is omitted from the POST body for a root case`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(jsonPath("$.id").value("case-1"))
            .andExpect(jsonPath("$.parentCaseId").doesNotExist())
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))

        adapter.createOrRecoverExecution(
            TrustedCaseBinding(caseId = "case-1", attemptId = "attempt-1", namespaceId = "ns-1"),
            workflowId = "wf-1",
            stepId = "step-1",
        )

        server.verify()
    }

    @Test
    fun `modelName is sent in the POST body only when the binding declares a model`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(jsonPath("$.modelName").value("small"))
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))
        server.expect(requestTo("$baseUrl/api/cases/case-2")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(jsonPath("$.modelName").doesNotExist())
            .andRespond(withSuccess("""{"id":"case-2","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))

        adapter.createOrRecoverExecution(
            TrustedCaseBinding(caseId = "case-1", attemptId = "attempt-1", namespaceId = "ns-1", modelName = "small"),
            workflowId = "wf-1",
            stepId = "step-1",
        )
        adapter.createOrRecoverExecution(
            TrustedCaseBinding(caseId = "case-2", attemptId = "attempt-2", namespaceId = "ns-1"),
            workflowId = "wf-1",
            stepId = "step-2",
        )

        server.verify()
    }

    @Test
    fun `delegation is always sent explicitly, false by default and true when the binding opts in`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(jsonPath("$.delegation").value(false))
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))
        server.expect(requestTo("$baseUrl/api/cases/case-2")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(jsonPath("$.delegation").value(true))
            .andRespond(withSuccess("""{"id":"case-2","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))

        adapter.createOrRecoverExecution(
            TrustedCaseBinding(caseId = "case-1", attemptId = "attempt-1", namespaceId = "ns-1"),
            workflowId = "wf-1",
            stepId = "step-1",
        )
        adapter.createOrRecoverExecution(
            TrustedCaseBinding(caseId = "case-2", attemptId = "attempt-2", namespaceId = "ns-1", delegation = true),
            workflowId = "wf-1",
            stepId = "step-2",
        )

        server.verify()
    }

    @Test
    fun `cold cache adoption - a compatible existing remote case is recovered, never re-created`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(
            withSuccess(
                """{"id":"case-1","namespaceId":"ns-1","parentCaseId":"parent-1"}""",
                MediaType.APPLICATION_JSON,
            ),
        )

        val handle = adapter.createOrRecoverExecution(
            TrustedCaseBinding(
                caseId = "case-1",
                attemptId = "attempt-1",
                namespaceId = "ns-1",
                parentCaseId = "parent-1",
            ),
            workflowId = "wf-1",
            stepId = "step-1",
        )

        assertThat(handle).isEqualTo(CaseHandle("case-1", "ns-1", recovered = true))
        server.verify() // no POST: the case id is preserved, never duplicated
    }

    @Test
    fun `cold cache adoption - a differing parentCaseId is refused and never duplicated`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(
            withSuccess(
                """{"id":"case-1","namespaceId":"ns-1","parentCaseId":"other-parent"}""",
                MediaType.APPLICATION_JSON,
            ),
        )

        assertThatThrownBy {
            adapter.createOrRecoverExecution(
                TrustedCaseBinding(
                    caseId = "case-1",
                    attemptId = "attempt-1",
                    namespaceId = "ns-1",
                    parentCaseId = "parent-1",
                ),
                workflowId = "wf-1",
                stepId = "step-1",
            )
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("not adoptable")

        server.verify()
    }

    @Test
    fun `cold cache adoption - a differing namespace is refused`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(
            withSuccess(
                """{"id":"case-1","namespaceId":"ns-other","parentCaseId":"parent-1"}""",
                MediaType.APPLICATION_JSON,
            ),
        )

        assertThatThrownBy {
            adapter.createOrRecoverExecution(
                TrustedCaseBinding(
                    caseId = "case-1",
                    attemptId = "attempt-1",
                    namespaceId = "ns-1",
                    parentCaseId = "parent-1",
                ),
                workflowId = "wf-1",
                stepId = "step-1",
            )
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("not adoptable")

        server.verify()
    }

    @Test
    fun `cold cache miss - a 404 remote case proceeds to POST`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))

        val handle = adapter.createOrRecoverExecution(
            TrustedCaseBinding(caseId = "case-1", attemptId = "attempt-1", namespaceId = "ns-1"),
            workflowId = "wf-1",
            stepId = "step-1",
        )

        assertThat(handle).isEqualTo(CaseHandle("case-1", "ns-1", recovered = false))
        server.verify()
    }

    @Test
    fun `a 409 conflict on create adopts the compatible existing remote case`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases")).andRespond(withStatus(HttpStatus.CONFLICT))
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(
            withSuccess(
                """{"id":"case-1","namespaceId":"ns-1","parentCaseId":"parent-1"}""",
                MediaType.APPLICATION_JSON,
            ),
        )

        val handle = adapter.createOrRecoverExecution(
            TrustedCaseBinding(
                caseId = "case-1",
                attemptId = "attempt-1",
                namespaceId = "ns-1",
                parentCaseId = "parent-1",
            ),
            workflowId = "wf-1",
            stepId = "step-1",
        )

        assertThat(handle).isEqualTo(CaseHandle("case-1", "ns-1", recovered = true))
        server.verify()
    }

    @Test
    fun `capability-bound creation succeeds without a transport binding secret`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andExpect(headerDoesNotExist("X-External-Context-Secret"))
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))

        val handle = adapter.createOrRecoverExecution("ns-1", "wf-1", "step-1", null, "attempt-1", "token-1", "case-1")

        assertThat(handle).isEqualTo(CaseHandle("case-1", "ns-1", recovered = false))
        server.verify()
    }

    @Test
    fun `a different attemptId drives a new case creation`() {
        val (adapter, server) = build()
        repeat(2) {
            server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
            server.expect(requestTo("$baseUrl/api/cases"))
                .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))
        }

        adapter.createOrRecoverExecution("ns-1", "wf-1", "step-1", null, "attempt-1", null, "case-1")
        adapter.createOrRecoverExecution("ns-1", "wf-1", "step-1", null, "attempt-2", null, "case-1")

        server.verify()
    }

    @Test
    fun `startTurn posts the persona brief with the factory headers`() {
        val (adapter, server) = build()
        server.expect(requestTo(eventsUrl)).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))
        server.expect(requestTo("$baseUrl/api/cases/case-1/messages"))
            .andExpect(header("X-External-User-Id", "user-1"))
            .andExpect(headerDoesNotExist("X-External-Context-Attempt-Id"))
            .andExpect(jsonPath("$.content").value("@architect do the thing"))
            .andRespond(withSuccess("", MediaType.APPLICATION_JSON))

        adapter.startTurn("case-1", "architect", "do the thing", "user-1", "attempt-1", null)

        server.verify()
    }

    /** The SSE stream of a case that hit its iteration limit and stays paused (the connection is held open). */
    private fun enqueueIterationLimitPause() {
        sseServer.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING", "2026-01-01T00:00:00Z"),
            FakeAgentOsSseServer.agentFinishedEvent("limit", "case-1", "Builder", 50, "2026-01-01T00:00:01Z"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            holdAfterMs = 1_000,
        )
    }

    /**
     * Observe a real SSE iteration-limit pause that nobody resumes (short human wait), then answer the AgentOS history
     * read that follows the observation with [history].
     */
    private fun observePausedCaseWithHistory(history: ResponseCreator): AgentOsObservationResult {
        val (adapter, server) = build(sseFactory(humanWaitTimeoutMs = 100))
        enqueueIterationLimitPause()
        // manyTimes: a stream hiccup would add a REST catch-up read; the history read after the observation is the one under test
        server.expect(ExpectedCount.manyTimes(), requestTo(eventsUrl)).andRespond(history)

        val result = adapter.observeTurnResult(TurnToken.unbaselined("case-1", "attempt-1"), 5_000)

        server.verify() // the history was read
        return result
    }

    private fun assertPauseTimeoutKept(result: AgentOsObservationResult) {
        assertThat(result.verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        val verdict = result.verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.HUMAN_WAIT_TIMEOUT)
        assertThat(verdict.evidence["questionRef"]).isEqualTo("limit")
        assertThat(verdict.evidence["waitKind"]).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        // the observed verdict can still be parked as a pause that keeps waiting
        assertThat(VerdictDeriver.parkedPause(verdict)?.questionRef).isEqualTo("limit")
    }

    @Test
    fun `an observed pause timeout keeps its verdict and gets a runtime proof when the history is readable`() {
        val result = observePausedCaseWithHistory(
            withSuccess(
                """[
                  {"id":"e1","type":"CaseStatusEvent","status":"RUNNING","caseId":"case-1","timestamp":"2026-01-01T00:00:00Z"},
                  {"id":"limit","type":"AgentFinishedEvent","agentName":"Builder","maxIterationsReached":50,"caseId":"case-1","timestamp":"2026-01-01T00:00:01Z"},
                  {"id":"e2","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2026-01-01T00:00:02Z"}
                ]""",
                MediaType.APPLICATION_JSON,
            ),
        )

        assertPauseTimeoutKept(result)
        assertThat(result.runtimeProof)
            .isEqualTo(VerdictDeriver.RuntimeCaseTerminationProof("case-1", "attempt-1", "e2", "IDLE"))
    }

    @Test
    fun `an observed pause timeout is kept without proof when the history read fails with HTTP 500`() {
        val result = observePausedCaseWithHistory(withServerError())

        assertPauseTimeoutKept(result)
        assertThat(result.runtimeProof).isNull()
    }

    @Test
    fun `an observed pause timeout is kept without proof when the history read fails with a ResourceAccessException`() {
        val result = observePausedCaseWithHistory(
            ResponseCreator { throw ResourceAccessException("connection refused", java.io.IOException("refused")) },
        )

        assertPauseTimeoutKept(result)
        assertThat(result.runtimeProof).isNull()
    }

    @Test
    fun `a thread interruption during the history read propagates and keeps the interrupt flag set`() {
        try {
            assertThatThrownBy {
                observePausedCaseWithHistory(
                    ResponseCreator { throw ResourceAccessException("io", InterruptedIOException()) },
                )
            }.isInstanceOf(ResourceAccessException::class.java)

            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally {
            // do not leak the interruption into the next test of this thread
            Thread.interrupted()
        }
    }

    @Test
    fun `an InterruptedException during the history read is never swallowed`() {
        assertThatThrownBy {
            observePausedCaseWithHistory(ResponseCreator { throw InterruptedException("stop") })
        }.isInstanceOf(InterruptedException::class.java)
    }

    private val persistedEventsJson = """[
      {"id":"old","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2025-12-31T23:59:59Z"},
      {"id":"base","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2026-01-01T00:00:00Z"},
      {"id":"fresh-run","type":"CaseStatusEvent","status":"RUNNING","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z"},
      {"id":"think","type":"ThinkingEvent","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z"},
      {"id":"foreign","type":"CaseStatusEvent","status":"IDLE","caseId":"case-2","timestamp":"2026-01-01T00:00:02Z"},
      {"id":"fresh-idle","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2026-01-01T00:00:03Z"}
    ]"""

    @Test
    fun `persistedEventsAs reads cold history as the reader and filters foreign and transient events`() {
        val (adapter, server) = build()
        server.expect(requestTo(eventsUrl)).andExpect(header("X-External-User-Id", "reader-1"))
            .andRespond(withSuccess(persistedEventsJson, MediaType.APPLICATION_JSON))

        assertThat(adapter.persistedEventsAs("case-1", "reader-1").map { it.eventId })
            .containsExactly("old", "base", "fresh-run", "fresh-idle")
        server.verify()
    }

    @Test
    fun `persistedEventsAs surfaces a case access refusal`() {
        val (adapter, server) = build()
        server.expect(requestTo(eventsUrl)).andExpect(header("X-External-User-Id", "reader-1"))
            .andRespond(withStatus(HttpStatus.FORBIDDEN))

        assertThatThrownBy { adapter.persistedEventsAs("case-1", "reader-1") }
            .isInstanceOf(org.springframework.web.client.HttpClientErrorException.Forbidden::class.java)
        server.verify()
    }

    @Test
    fun `persistedTurnEvents with a positioned baseline drops the covered, transient and foreign events`() {
        val store = HighWaterMarkStore()
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        val adapter = DefaultAgentOsExecutionAdapter(builder, baseUrl, checkpointStore = store)
        store.setBaseline("case-1", "attempt-1", HighWaterMark("2026-01-01T00:00:00Z", "base"))
        server.expect(requestTo(eventsUrl)).andRespond(withSuccess(persistedEventsJson, MediaType.APPLICATION_JSON))

        val events = adapter.persistedTurnEvents(TurnToken.unbaselined("case-1", "attempt-1"))

        assertThat(events?.map { it.eventId }).containsExactly("fresh-run", "fresh-idle")
        server.verify()
    }

    @Test
    fun `persistedTurnEvents falls back on a positioned baseline carried by the token`() {
        val (adapter, server) = build()
        server.expect(requestTo(eventsUrl)).andRespond(withSuccess(persistedEventsJson, MediaType.APPLICATION_JSON))

        val events = adapter.persistedTurnEvents(
            TurnToken("case-1", "attempt-1", HighWaterMark("2026-01-01T00:00:00Z", "base")),
        )

        assertThat(events?.map { it.eventId }).containsExactly("fresh-run", "fresh-idle")
        server.verify()
    }

    @Test
    fun `persistedTurnEvents without any captured baseline is null and reads nothing`() {
        val builder = RestClient.builder()
        // no expectation: any AgentOS call would fail the test
        val server = MockRestServiceServer.bindTo(builder).build()
        val adapter = DefaultAgentOsExecutionAdapter(builder, baseUrl, checkpointStore = HighWaterMarkStore())

        assertThat(adapter.persistedTurnEvents(TurnToken.unbaselined("case-1", "attempt-1"))).isNull()
        server.verify()
    }

    @Test
    fun `persistedTurnEvents with an explicitly captured empty baseline returns every durable event of the case`() {
        val store = HighWaterMarkStore()
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        val adapter = DefaultAgentOsExecutionAdapter(builder, baseUrl, checkpointStore = store)
        store.setBaseline("case-1", "attempt-empty", HighWaterMark(null, null))
        server.expect(requestTo(eventsUrl)).andRespond(withSuccess(persistedEventsJson, MediaType.APPLICATION_JSON))

        val events = adapter.persistedTurnEvents(TurnToken.unbaselined("case-1", "attempt-empty"))

        assertThat(events?.map { it.eventId }).containsExactly("old", "base", "fresh-run", "fresh-idle")
        server.verify()
    }

    @Test
    fun `persistedTurnEvents honours an empty baseline persisted on the attempt after a restart`() {
        val scope = TenantScope("org", "ws")
        val observer = mockk<AttemptModelObserver>()
        every { observer.baseline(scope, null, "case-1", "attempt-1") } returns HighWaterMark(null, null)
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        val adapter = DefaultAgentOsExecutionAdapter(
            builder,
            baseUrl,
            checkpointStore = HighWaterMarkStore(),
            modelObserver = observer,
        )
        server.expect(requestTo(eventsUrl)).andRespond(withSuccess(persistedEventsJson, MediaType.APPLICATION_JSON))

        val events = adapter.persistedTurnEvents(TurnToken.unbaselined("case-1", "attempt-1", scope))

        assertThat(events?.map { it.eventId }).containsExactly("old", "base", "fresh-run", "fresh-idle")
        server.verify()
    }

    @Test
    fun `persistedTurnEvents without a persisted baseline after a restart is null`() {
        val scope = TenantScope("org", "ws")
        val observer = mockk<AttemptModelObserver>()
        every { observer.baseline(scope, null, "case-1", "attempt-1") } returns null
        val builder = RestClient.builder()
        // no expectation: any AgentOS call would fail the test
        val server = MockRestServiceServer.bindTo(builder).build()
        val adapter = DefaultAgentOsExecutionAdapter(
            builder,
            baseUrl,
            checkpointStore = HighWaterMarkStore(),
            modelObserver = observer,
        )

        assertThat(adapter.persistedTurnEvents(TurnToken.unbaselined("case-1", "attempt-1", scope))).isNull()
        server.verify()
    }

    @Test
    fun `a fresh case paused at its iteration limit is scoped for continuation`() {
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        val adapter = DefaultAgentOsExecutionAdapter(builder, baseUrl)
        val binding = TrustedCaseBinding(
            caseId = "case-1",
            namespaceId = "ns-1",
            attemptId = "attempt-1",
            runtimeId = "agentos-primary",
            externalUserId = "user-1",
        )
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))
        // baseline capture on an empty history, then the turn is posted
        server.expect(requestTo(eventsUrl)).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))
        server.expect(requestTo("$baseUrl/api/cases/case-1/messages"))
            .andRespond(withSuccess("", MediaType.APPLICATION_JSON))
        // the agent hits its iteration limit during the first turn
        server.expect(requestTo(eventsUrl)).andRespond(
            withSuccess(
                """[
                  {"id":"run-1","type":"CaseStatusEvent","status":"RUNNING","caseId":"case-1","timestamp":"2026-01-01T00:00:00Z"},
                  {"id":"start-1","type":"AgentRunningEvent","agentName":"Builder","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z"},
                  {"id":"fin-1","type":"AgentFinishedEvent","agentName":"Builder","maxIterationsReached":50,"caseId":"case-1","timestamp":"2026-01-01T00:00:02Z"},
                  {"id":"idle-1","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2026-01-01T00:00:03Z"}
                ]""",
                MediaType.APPLICATION_JSON,
            ),
        )
        adapter.createOrRecoverExecution(binding, workflowId = "wf-1", stepId = "step-1")
        val turn = adapter.startTurn(binding, persona = "architect", brief = "first turn")
        assertThat(turn.baseline.isPositioned()).isFalse()

        val events = adapter.persistedTurnEvents(TurnToken.unbaselined("case-1", "attempt-1"))

        assertThat(events).isNotNull()
        val pause = VerdictDeriver.pendingHumanWait(events!!)
        assertThat(pause?.ref).isEqualTo("fin-1")
        assertThat(pause?.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        server.verify()
    }

    @Test
    fun `persistedTurnEvents lets a transport failure propagate for the caller to handle`() {
        val (adapter, server) = build()
        server.expect(requestTo(eventsUrl)).andRespond(withServerError())

        assertThatThrownBy {
            adapter.persistedTurnEvents(TurnToken("case-1", "attempt-1", HighWaterMark("2026-01-01T00:00:00Z", "base")))
        }.isInstanceOf(org.springframework.web.client.RestClientException::class.java)
        server.verify()
    }

    @Test
    fun `continuation posts an authenticated plain message`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1/messages"))
            .andExpect(header("X-External-User-Id", "actor-1"))
            .andExpect(headerDoesNotExist("X-External-Context-Attempt-Id"))
            .andExpect(jsonPath("$.content").value("Continue"))
            .andExpect(jsonPath("$.answerToEventId").doesNotExist())
            .andRespond(withSuccess("", MediaType.APPLICATION_JSON))

        adapter.postContinuation("case-1", "Continue", "actor-1")

        server.verify()
    }

    @Test
    fun `continuation refuses a blank message or a blank actor before any call`() {
        val (adapter, server) = build()

        assertThatThrownBy { adapter.postContinuation("case-1", "  ", "actor-1") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { adapter.postContinuation("case-1", "Continue", " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
        server.verify()
    }

    @Test
    fun `answerQuestion forwards bounded correlated answer metadata`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1/messages"))
            .andExpect(headerDoesNotExist("X-External-Context-Attempt-Id"))
            .andExpect(headerDoesNotExist("X-External-Context-Capability-Token"))
            .andExpect(header("X-External-User-Id", "actual-answerer"))
            .andExpect(jsonPath("$.content").value("use main"))
            .andExpect(jsonPath("$.answerToEventId").value("question-1"))
            .andRespond(withSuccess("", MediaType.APPLICATION_JSON))

        adapter.answerQuestion("case-1", "question-1", "use main", "attempt-1", "actual-answerer")

        server.verify()
    }

    @Test
    @Suppress("DEPRECATION")
    fun `legacy answer overload fails closed instead of dropping answering identity`() {
        val (adapter, _) = build()

        assertThatThrownBy {
            adapter.answerQuestion("case-1", "question-1", "use main", "attempt-1")
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("answeringUserId is required")
    }

    @Test
    fun `startTurn refuses a busy case`() {
        val (adapter, server) = build()
        server.expect(requestTo(eventsUrl)).andRespond(
            withSuccess(
                """[{"id":"e1","type":"CaseStatusEvent","status":"RUNNING","caseId":"case-1"}]""",
                MediaType.APPLICATION_JSON,
            ),
        )

        assertThatThrownBy {
            adapter.startTurn("case-1", "architect", "do the thing", null, "attempt-1", null)
        }.isInstanceOf(AgentOsCaseBusyException::class.java)

        server.verify()
    }

    @Test
    fun `reconcile derives WaitingHuman from an IDLE case with an unanswered question`() {
        val (adapter, server) = build()
        server.expect(requestTo(eventsUrl)).andRespond(
            withSuccess(
                """[
                  {"id":"e1","type":"CaseStatusEvent","status":"RUNNING","caseId":"case-1","timestamp":"2026-01-01T00:00:00Z"},
                  {"id":"q1","type":"QuestionEvent","question":"Which branch?","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z"},
                  {"id":"e2","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2026-01-01T00:00:02Z"}
                ]""",
                MediaType.APPLICATION_JSON,
            ),
        )

        val verdict = adapter.reconcile("case-1")

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.WaitingHuman::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.WaitingHuman).questionRef).isEqualTo("q1")
        server.verify()
    }

    @Test
    fun `reconcile of a case that is still RUNNING is Indeterminate - never Succeeded`() {
        val (adapter, server) = build()
        server.expect(requestTo(eventsUrl)).andRespond(
            withSuccess(
                """[{"id":"e1","type":"CaseStatusEvent","status":"RUNNING","caseId":"case-1"}]""",
                MediaType.APPLICATION_JSON,
            ),
        )

        val verdict = adapter.reconcile("case-1")

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).reason).isEqualTo(VerdictDeriver.NOT_QUIESCENT)
        assertThat(verdict.evidence["caseStatus"]).isEqualTo("RUNNING")
        server.verify()
    }

    @Test
    fun `a caller-initiated interrupt maps a terminal KILLED to Interrupted`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1/kill"))
            .andRespond(withSuccess("", MediaType.APPLICATION_JSON))
        server.expect(requestTo(eventsUrl)).andRespond(
            withSuccess(
                """[
                  {"id":"e1","type":"CaseStatusEvent","status":"RUNNING","caseId":"case-1","timestamp":"2026-01-01T00:00:00Z"},
                  {"id":"e2","type":"CaseStatusEvent","status":"KILLED","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z"}
                ]""",
                MediaType.APPLICATION_JSON,
            ),
        )

        adapter.interrupt("case-1", "budget exceeded")
        val verdict = adapter.reconcile("case-1")

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Interrupted::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Interrupted).reason).isEqualTo("budget exceeded")
        server.verify()
    }

    @Test
    fun `a KILLED case without an interrupt intent is Failed and never Succeeded`() {
        val (adapter, server) = build()
        server.expect(requestTo(eventsUrl)).andRespond(
            withSuccess(
                """[{"id":"e1","type":"CaseStatusEvent","status":"KILLED","caseId":"case-1"}]""",
                MediaType.APPLICATION_JSON,
            ),
        )

        val verdict = adapter.reconcile("case-1")

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Failed::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Failed).code).isEqualTo("AGENT_CASE_KILLED")
        server.verify()
    }

    @Test
    fun `kill is best-effort and never throws`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1/kill")).andRespond(withServerError())

        adapter.kill("case-1")

        server.verify()
    }

    @Test
    fun `interrupt with an identity sends X-External-User-Id on the kill and is acknowledged`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1/kill"))
            .andExpect(header("X-External-User-Id", "actor-1"))
            .andRespond(withSuccess("", MediaType.APPLICATION_JSON))

        val result = adapter.interrupt("case-1", "User requested cancellation", "actor-1")

        assertThat(result).isEqualTo(KillResult.ACKNOWLEDGED)
        server.verify()
    }

    @Test
    fun `kill sends no identity even when one was recorded at case creation`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))
        server.expect(requestTo("$baseUrl/api/cases/case-1/kill"))
            .andExpect(headerDoesNotExist("X-External-User-Id"))
            .andRespond(withSuccess("", MediaType.APPLICATION_JSON))
        adapter.createOrRecoverExecution("ns-1", "wf-1", "step-1", "user-1", "attempt-1", null, "case-1")

        adapter.kill("case-1")

        server.verify()
    }

    @Test
    fun `interrupt without an identity keeps the unauthenticated kill of the escalation chain`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1/kill"))
            .andExpect(headerDoesNotExist("X-External-User-Id"))
            .andRespond(withSuccess("", MediaType.APPLICATION_JSON))

        adapter.interrupt("case-1", "budget exceeded")

        server.verify()
    }

    @Test
    fun `a refused kill is REFUSED and the interruption intent is removed so a later KILLED stays a failure`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1/kill"))
            .andRespond(withStatus(HttpStatus.FORBIDDEN))
        server.expect(requestTo(eventsUrl)).andRespond(
            withSuccess(
                """[{"id":"e2","type":"CaseStatusEvent","status":"KILLED","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z"}]""",
                MediaType.APPLICATION_JSON,
            ),
        )

        val result = adapter.interrupt("case-1", "User requested cancellation", "actor-1")
        val verdict = adapter.reconcile("case-1")

        assertThat(result).isEqualTo(KillResult.REFUSED)
        // The refused kill proves nothing: a KILLED that happens for another reason is not the user's stop.
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Failed::class.java)
        server.verify()
    }

    @Test
    fun `a 401 kill is also REFUSED`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1/kill")).andRespond(withStatus(HttpStatus.UNAUTHORIZED))

        assertThat(adapter.interrupt("case-1", "User requested cancellation", "actor-1")).isEqualTo(KillResult.REFUSED)
        server.verify()
    }

    @Test
    fun `a kill that gets a server error or no answer is UNREACHABLE and never throws`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1/kill")).andRespond(withServerError())
        server.expect(requestTo("$baseUrl/api/cases/case-2/kill")).andRespond { throw java.io.IOException("connection refused") }

        assertThat(adapter.interrupt("case-1", "User requested cancellation", "actor-1")).isEqualTo(KillResult.UNREACHABLE)
        assertThat(adapter.interrupt("case-2", "User requested cancellation", "actor-1")).isEqualTo(KillResult.UNREACHABLE)
        server.verify()
    }

    @Test
    fun `a failed kill is logged at WARN without a stack trace`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1/kill")).andRespond(withServerError())
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().also { it.start() }
        val logger = org.slf4j.LoggerFactory.getLogger(DefaultAgentOsExecutionAdapter::class.java) as ch.qos.logback.classic.Logger
        logger.addAppender(appender)
        try {
            adapter.interrupt("case-1", "User requested cancellation", "actor-1")
        } finally {
            logger.detachAppender(appender)
        }

        val warnings = appender.list.filter { it.level == ch.qos.logback.classic.Level.WARN }
        assertThat(warnings).hasSize(1)
        assertThat(warnings.single().throwableProxy).isNull()
        assertThat(warnings.single().formattedMessage).contains("case-1").contains("500")
        server.verify()
    }

    @Test
    fun `caseStatus reads the status of the case as the given identity`() {
        val (adapter, server) = build()
        server.expect(requestTo("$baseUrl/api/cases/case-1"))
            .andExpect(header("X-External-User-Id", "actor-1"))
            .andRespond(withSuccess("""{"id":"case-1","status":"KILLED"}""", MediaType.APPLICATION_JSON))
        server.expect(requestTo("$baseUrl/api/cases/case-2")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases/case-3")).andRespond(withServerError())

        assertThat(adapter.caseStatus("case-1", "actor-1")).isEqualTo("KILLED")
        assertThat(adapter.caseStatus("case-2", "actor-1")).isNull()
        assertThat(adapter.caseStatus("case-3", "actor-1")).isNull()
        server.verify()
    }

    @Test
    fun `observeTurn of an abandoned case returns promptly as a user cancellation while the stream is idle`() {
        val (adapter, server) = build(sseFactory())
        // the catch-up of the first connection reads the (empty) history before the kill is posted
        server.expect(requestTo(eventsUrl)).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))
        server.expect(requestTo("$baseUrl/api/cases/case-1/kill")).andRespond(withSuccess("", MediaType.APPLICATION_JSON))
        sseServer.enqueue(
            FakeAgentOsSseServer.Script(frames = (1..100).map { FakeAgentOsSseServer.heartbeat(delayAfterMs = 50) }),
        )
        val result = arrayOfNulls<AgentOsExecutionVerdict>(1)
        val observer = Thread { result[0] = adapter.observeTurn("case-1", "attempt-x", timeoutMs = 30_000) }
        observer.start()
        Thread.sleep(150)

        val abandonedAt = System.nanoTime()
        adapter.interrupt("case-1", "${VerdictDeriver.USER_CANCELLED_PREFIX}: stop", "actor-1")
        adapter.abandonObservation("case-1")
        observer.join(5_000)

        assertThat(observer.isAlive).isFalse()
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - abandonedAt)).isLessThan(java.time.Duration.ofSeconds(3))
        val verdict = result[0]
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Interrupted::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Interrupted).reason).startsWith(VerdictDeriver.USER_CANCELLED_PREFIX)
        server.verify()
    }

    @Test
    fun `observeTurn derives a non-authoritative Indeterminate from the REST catch-up of a completed free-text turn`() {
        val (adapter, server) = build(sseFactory())
        server.expect(requestTo("$baseUrl/api/cases/case-1")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("$baseUrl/api/cases"))
            .andRespond(withSuccess("""{"id":"case-1","namespaceId":"ns-1"}""", MediaType.APPLICATION_JSON))
        // the durable history of the completed turn comes from the REST catch-up of the first connection;
        // every expectation is declared before the first request (MockRestServiceServer refuses later ones)
        server.expect(requestTo(eventsUrl))
            .andRespond(
                withSuccess(
                    """[
                      {"id":"e1","type":"CaseStatusEvent","status":"RUNNING","caseId":"case-1","timestamp":"2026-01-01T00:00:00Z"},
                      {"id":"m1","type":"MessageEvent","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z","actor":{"role":"AGENT"},"content":[{"content":"turn output"}]},
                      {"id":"e2","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2026-01-01T00:00:02Z"}
                    ]""",
                    MediaType.APPLICATION_JSON,
                ),
            )
        adapter.createOrRecoverExecution("ns-1", "wf-1", "step-1", "user-1", "attempt-1", null, "case-1")

        // the stream is live-only: nothing in it, the connection is held open
        sseServer.enqueue(FakeAgentOsSseServer.Script(holdAfterMs = 1_000))

        // A free-text turn output is observation evidence, never an
        // authoritative success (that requires a structured capability submission).
        val verdict = adapter.observeTurn("case-1", "attempt-1", timeoutMs = 5_000)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
        assertThat(verdict.evidence["summary"]).isEqualTo("turn output")
        server.verify()
    }

    @Test
    fun `reconcileResult with fresh terminal event and known baseline returns proof`() {
        val store = HighWaterMarkStore()
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        val adapter = DefaultAgentOsExecutionAdapter(builder, baseUrl, checkpointStore = store)
        store.setBaseline("case-1", "attempt-1", HighWaterMark("2026-01-01T00:00:00Z", "base"))
        server.expect(requestTo(eventsUrl)).andRespond(withSuccess(
            """[{"id":"idle","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z"}]""",
            MediaType.APPLICATION_JSON,
        ))
        server.expect(requestTo(eventsUrl)).andRespond(withSuccess(
            """[{"id":"idle","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z"}]""",
            MediaType.APPLICATION_JSON,
        ))

        val result = adapter.reconcileResult(TurnToken("case-1", "attempt-1", HighWaterMark(null, null)))

        assertThat(result.runtimeProof).isEqualTo(VerdictDeriver.RuntimeCaseTerminationProof("case-1", "attempt-1", "idle", "IDLE"))
        assertThat(result.verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        server.verify()
    }

    @Test
    fun `reconcileResult without captured baseline preserves verdict and has no proof`() {
        val (adapter, server) = build()
        repeat(2) { server.expect(requestTo(eventsUrl)).andRespond(withSuccess(
            """[{"id":"idle","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z"}]""",
            MediaType.APPLICATION_JSON,
        )) }

        val result = adapter.reconcileResult(TurnToken.unbaselined("case-1", "attempt-1"))

        assertThat(result.verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat(result.runtimeProof).isNull()
        server.verify()
    }

    @Test
    fun `reconcileResult with explicitly captured empty baseline accepts fresh terminal event`() {
        val store = HighWaterMarkStore()
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        val adapter = DefaultAgentOsExecutionAdapter(builder, baseUrl, checkpointStore = store)
        store.setBaseline("case-1", "attempt-empty", HighWaterMark(null, null))
        repeat(2) { server.expect(requestTo(eventsUrl)).andRespond(withSuccess(
            """[{"id":"idle","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z"}]""",
            MediaType.APPLICATION_JSON,
        )) }

        val result = adapter.reconcileResult(TurnToken.unbaselined("case-1", "attempt-empty"))

        assertThat(result.runtimeProof).isNotNull()
        server.verify()
    }

    @Test
    fun `legacy adapter enriched defaults preserve verdict with null proof`() {
        val legacy = object : AgentOsExecutionAdapter {
            override fun createOrRecoverExecution(namespaceId:String,workflowId:String,stepId:String,externalUserId:String?,attemptId:String,capabilityToken:String?,caseId:String,parentCaseId:String?)=CaseHandle(caseId,namespaceId,false)
            override fun startTurn(caseId:String,persona:String,brief:String,externalUserId:String?,attemptId:String,capabilityToken:String?)=Unit
            override fun observeTurn(caseId:String,attemptId:String,timeoutMs:Long)=AgentOsExecutionVerdict.Indeterminate("legacy")
            override fun reconcile(caseId:String)=AgentOsExecutionVerdict.Indeterminate("legacy")
            override fun interrupt(caseId:String,reason:String)=Unit
            override fun kill(caseId:String)=Unit
        }
        val result = legacy.reconcileResult(TurnToken.unbaselined("case-1", "attempt-1"))
        assertThat(result.verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat(result.runtimeProof).isNull()
    }

    @Test
    fun `observeTurn falls back to the REST reconciliation after a connection drop`() {
        val (adapter, server) = build(sseFactory())
        // first SSE connection drops immediately with no data
        sseServer.enqueue(FakeAgentOsSseServer.Script())
        // the catch-up of the first connection sees nothing yet
        server.expect(requestTo(eventsUrl)).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))
        // the reconnection triggers a REST catch-up that sees the finished turn
        server.expect(requestTo(eventsUrl)).andRespond(
            withSuccess(
                """[
                  {"id":"e1","type":"CaseStatusEvent","status":"RUNNING","caseId":"case-1","timestamp":"2026-01-01T00:00:00Z"},
                  {"id":"m1","type":"MessageEvent","caseId":"case-1","timestamp":"2026-01-01T00:00:01Z","actor":{"role":"AGENT"},"content":[{"content":"caught up"}]},
                  {"id":"e2","type":"CaseStatusEvent","status":"IDLE","caseId":"case-1","timestamp":"2026-01-01T00:00:02Z"}
                ]""",
                MediaType.APPLICATION_JSON,
            ),
        )

        val verdict = adapter.observeTurn("case-1", "attempt-x", timeoutMs = 5_000)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).evidence["summary"]).isEqualTo("caught up")
        server.verify()
    }
}
