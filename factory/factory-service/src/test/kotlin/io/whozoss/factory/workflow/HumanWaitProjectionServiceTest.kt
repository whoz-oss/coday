package io.whozoss.factory.workflow

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.CaseEventView
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.error.FactoryException
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.HumanWaitState
import io.whozoss.factory.workflow.service.HumanWaitProjectionService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClientException
import java.time.Instant

class HumanWaitProjectionServiceTest {
    private val scope = TenantScope("org", "workstream")
    private val attempts = mockk<DurableAgentAttemptService>()
    private val adapter = mockk<AgentOsExecutionAdapter>()
    private val service = HumanWaitProjectionService(attempts, adapter)
    private val origin = Instant.parse("2027-02-01T10:00:00Z")

    private fun at(offset: Long) = origin.plusSeconds(offset)

    private fun attempt(
        id: String = "one", case: String = "case-1", start: Long = 0, end: Long? = null,
        status: AgentAttemptStatus = AgentAttemptStatus.WAITING_HUMAN,
    ) = DurableAgentAttempt(
        id, case, "ns", "workflow", "step-$id", if (id == "retry") 2 else 1, "agent",
        status = status, createdAt = at(start), startedAt = at(start), completedAt = end?.let(::at),
        contextEnvelope = """{"inputs":{"stepExecutionId":"execution-$id"}}""",
    )

    private fun q(id: String, time: Long?, type: String? = null, case: String = "case-1") = CaseEventView(
        id, CaseEventView.QUESTION_EVENT, case, time?.let { at(it).toString() },
        mapOf("question" to "Choose", "questionType" to type),
    )

    private fun a(id: String, time: Long, question: String) = CaseEventView(
        id, CaseEventView.ANSWER_EVENT, "case-1", at(time).toString(), mapOf("questionId" to question),
    )

    private fun arrange(vararg rows: DurableAgentAttempt) {
        every { attempts.findByWorkflow(scope, "ns", "workflow") } returns rows.toList()
    }

    private fun history(case: String, vararg events: CaseEventView) {
        every { adapter.persistedEventsAs(case, "alice") } returns events.toList()
    }

    private fun list() = service.listHumanWaits(scope, "ns", "workflow", "alice")

    @Test
    fun `successive questions keep their own lifetimes and replayed events are deduplicated`() {
        arrange(attempt())
        history("case-1", q("q1", 1), q("q1", 1), a("later", 4, "q1"), a("first", 2, "q1"), q("q2", 5))
        val (answered, open) = list().waits.also { assertThat(it).hasSize(2) }
        assertThat(answered.state).isEqualTo(HumanWaitState.ANSWERED)
        assertThat(answered.endedAt).isEqualTo(at(2).toString())
        assertThat(answered.answerEventId).isEqualTo("first")
        assertThat(open.state).isEqualTo(HumanWaitState.WAITING)
        assertThat(open.endedAt).isNull()
        assertThat(open.executionId).isEqualTo("execution-one")
    }

    @Test
    fun `parallel attempts and sub-case retries retain their own step and case`() {
        arrange(attempt(), attempt("parallel", "case-2"), attempt("retry", "sub-case"))
        history("case-1", q("q1", 2))
        history("case-2", q("q2", 2, case = "case-2"))
        history("sub-case", q("q3", 3, case = "sub-case"))
        val waits = list().waits
        assertThat(waits.map { it.stepId }).containsExactly("step-one", "step-parallel", "step-retry")
        assertThat(waits.map { it.caseId }).containsExactly("case-1", "case-2", "sub-case")
        assertThat(waits.map { it.state }).containsOnly(HumanWaitState.WAITING)
    }

    @Test
    fun `case reuse reads once and keeps questions in their own attempt window`() {
        arrange(attempt(end = 5, status = AgentAttemptStatus.INTERRUPTED), attempt("retry", start = 10))
        history("case-1", q("before", -2), q("old", 2), q("gap", 6), q("retry", 11), q("invalid", null), q("oauth", 12, "OAUTH_AUTHORIZE"))
        val waits = list().waits
        assertThat(waits.map { it.attemptId }).containsExactly("one", "retry")
        assertThat(waits.first().state).isEqualTo(HumanWaitState.INTERRUPTED)
        assertThat(waits.first().endedAt).isEqualTo(at(5).toString())
        verify(exactly = 1) { adapter.persistedEventsAs("case-1", "alice") }
    }

    @Test
    fun `interruption without a persisted end does not invent one`() {
        arrange(attempt(status = AgentAttemptStatus.INTERRUPTED))
        history("case-1", q("q1", 2))
        val wait = list().waits.single()
        assertThat(wait.state).isEqualTo(HumanWaitState.INTERRUPTED)
        assertThat(wait.endedAt).isNull()
    }

    @Test
    fun `finished history uses only the reader identity and ends at the answer`() {
        arrange(attempt(end = 20, status = AgentAttemptStatus.SUCCEEDED))
        history("case-1", q("q1", 2), a("a1", 3, "q1"))
        assertThat(list().waits.single().endedAt).isEqualTo(at(3).toString())
        verify(exactly = 1) { adapter.persistedEventsAs("case-1", "alice") }
        verify(exactly = 0) { adapter.persistedEvents(any()) }
    }

    @Test
    fun `unreadable cases are omitted without losing readable waits`() {
        arrange(attempt(), attempt("other", "case-2"))
        history("case-1", q("q1", 2))
        for (status in listOf(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN, HttpStatus.NOT_FOUND)) {
            every { adapter.persistedEventsAs("case-2", "alice") } throws HttpClientErrorException(status)
            val result = list()
            assertThat(result.waits.map { it.questionEventId }).containsExactly("q1")
            assertThat(result.unreadableCaseIds).containsExactly("case-2")
        }
    }

    @Test
    fun `an outage fails the projection with 503`() {
        arrange(attempt())
        every { adapter.persistedEventsAs("case-1", "alice") } throws RestClientException("offline")
        val error = assertThrows(FactoryException::class.java) { list() }
        assertThat(error.errorCode).isEqualTo("HUMAN_WAITS_UNAVAILABLE")
        assertThat(error.statusCode).isEqualTo(503)
    }

    @Test
    fun `no attempts or no question returns empty history`() {
        arrange()
        assertThat(list().waits).isEmpty()
        verify(exactly = 0) { adapter.persistedEventsAs(any(), any()) }
        arrange(attempt())
        history("case-1")
        assertThat(list().waits).isEmpty()
    }
}
