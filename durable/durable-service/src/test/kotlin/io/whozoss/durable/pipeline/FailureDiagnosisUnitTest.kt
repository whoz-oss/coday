package io.whozoss.durable.pipeline

import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.whozoss.durable.agentos.AgentOsScheduler
import io.whozoss.durable.agentos.ScheduleState
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.FailureAnalysis
import io.whozoss.durable.domain.FailureResponse
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.factory.FactoryRunsAdapter
import io.whozoss.durable.support.DiagnosisFixture
import io.whozoss.durable.support.FakeFactorySupervision
import io.whozoss.durable.support.InMemoryIncidentRepository
import io.whozoss.durable.support.InMemoryWatchRepository
import io.whozoss.durable.support.MutableClock
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The checks of the architect's answer, the planner routing and the configuration of the failure analysis. No I/O. */
class FailureDiagnosisUnitTest {
    private val at = Instant.parse("2026-01-01T10:00:00Z")

    // ---------------------------------------------------------------------------------------------
    // The architect's answer is untrusted: nothing is used as is
    // ---------------------------------------------------------------------------------------------

    private fun parse(text: String, ids: List<String> = listOf("E1", "E2"), complete: Boolean = true) = ArchitectAnswers.parse(text, ids, complete)

    private fun ok(text: String, ids: List<String> = listOf("E1", "E2"), complete: Boolean = true) =
        assertNotNull(parse(text, ids, complete) as? ArchitectAnswers.Parsed.Ok, "expected a valid answer")

    private fun json(
        classification: String = "TECHNICAL",
        refs: String = "\"E1\"",
        confidence: String = "ESTABLISHED",
        summary: String = "It broke.",
    ) = """{"classification":"$classification","summary":"$summary","cause":"c","causeConfidence":"$confidence","remediation":"r","evidenceRefs":[$refs]}"""

    @Test
    fun `an answer wrapped in prose or a fence is still read, anything else is refused with a reason`() {
        assertEquals(DiagnosisClass.TECHNICAL, ok("Here you go:\n```json\n${json()}\n```").classification)
        listOf("", "no json here", "{not json}", "[1,2]", "{}", json(classification = "MAYBE"), json(summary = "")).forEach {
            assertTrue(parse(it) is ArchitectAnswers.Parsed.Invalid, it)
        }
    }

    @Test
    fun `a classification is read tolerantly in case and separator`() {
        assertEquals(DiagnosisClass.NON_TECHNICAL, ok(json(classification = "non-technical")).classification)
        assertEquals(DiagnosisClass.NON_TECHNICAL, ok(json(classification = "Non technical")).classification)
    }

    @Test
    fun `a technical claim needs a cited reference that exists in the evidence, else it is undetermined`() {
        assertEquals(DiagnosisClass.TECHNICAL, ok(json(refs = "\"E1\", \"E2\"")).classification)
        val uncited = ok(json(refs = ""))
        assertEquals(DiagnosisClass.UNCERTAIN, uncited.classification)
        assertFalse(uncited.causeEstablished)
        val invented = ok(json(refs = "\"E7\", \"E8\""))
        assertEquals(DiagnosisClass.UNCERTAIN, invented.classification)
        assertTrue(invented.refs.isEmpty() && invented.notes.any { "not in the evidence" in it })
        // A non-technical verdict does not need evidence.
        assertEquals(DiagnosisClass.NON_TECHNICAL, ok(json(classification = "NON_TECHNICAL", refs = "")).classification)
    }

    @Test
    fun `no evidence at all makes every verdict undetermined`() {
        val none = ok(json(classification = "NON_TECHNICAL", refs = ""), ids = emptyList())
        assertEquals(DiagnosisClass.UNCERTAIN, none.classification)
        assertFalse(none.causeEstablished)
    }

    @Test
    fun `a cause is established only when claimed, cited and the evidence was complete`() {
        assertTrue(ok(json()).causeEstablished)
        assertFalse(ok(json(confidence = "HYPOTHESIS")).causeEstablished)
        assertFalse(ok(json(), complete = false).causeEstablished)
        assertFalse(ok(json(classification = "NON_TECHNICAL", refs = "")).causeEstablished)
    }

    @Test
    fun `texts are scrubbed, flat, free of fences and bounded`() {
        val parsed = ok(
            """{"classification":"NON_TECHNICAL","summary":"token=abc123 ```code``` a\nb","cause":"${"x".repeat(5000)}","evidenceRefs":[]}""",
        )
        assertFalse("abc123" in parsed.summary || "```" in parsed.summary || "\n" in parsed.summary, parsed.summary)
        assertTrue((parsed.cause?.length ?: 0) <= ArchitectAnswers.CAUSE_MAX)
        assertTrue(ok(json(refs = (1..30).joinToString(",") { "\"E$it\"" }), ids = (1..30).map { "E$it" }).refs.size <= ArchitectAnswers.MAX_REFS)
    }

    // ---------------------------------------------------------------------------------------------
    // Planner routing: only an opted-in Factory failure is analysed
    // ---------------------------------------------------------------------------------------------

    private fun item(kind: SourceKind, event: String, notified: String = "", status: IncidentStatus = IncidentStatus.FAILED) = WorkItem(
        id = "i-${kind.name}", watchId = "w", fingerprint = "fp", sourceKind = kind, status = status,
        attributes = mapOf(RunState.EVENT to event, RunState.NOTIFIED to notified),
        firstSeen = at, lastSeen = at, createdAt = at, updatedAt = at,
    )

    private fun planned(item: WorkItem, response: FailureResponse) =
        ActionPlanner.plan(listOf(item), WatchActions(failureAnalysis = FailureAnalysis(response)), 0, 0).actions.map { it.kind }

    @Test
    fun `a Factory failure is planned as an analysis only for a watch that asked for it`() {
        val failed = item(SourceKind.FACTORY_RUNS, "failed")
        assertEquals(listOf(ActionKind.NOTIFY), planned(failed, FailureResponse.ALERT_ONLY))
        assertEquals(listOf(ActionKind.DIAGNOSE_FAILURE), planned(failed, FailureResponse.DIAGNOSE))
        assertEquals(listOf(ActionKind.DIAGNOSE_FAILURE), planned(failed, FailureResponse.DIAGNOSE_AND_TICKET))
    }

    @Test
    fun `a human wait, a CI run and a told failure are never analysed`() {
        listOf(FailureResponse.DIAGNOSE, FailureResponse.DIAGNOSE_AND_TICKET).forEach { response ->
            assertEquals(listOf(ActionKind.NOTIFY), planned(item(SourceKind.FACTORY_RUNS, "wait:q:1", status = IncidentStatus.BLOCKED), response))
            assertEquals(listOf(ActionKind.NOTIFY), planned(item(SourceKind.GITHUB_ACTIONS, "failed"), response))
            assertTrue(planned(item(SourceKind.FACTORY_RUNS, "failed", notified = "failed"), response).isEmpty())
        }
    }

    @Test
    fun `the analysis is performed in code, never handed to the agent`() {
        assertTrue(ActionKind.DIAGNOSE_FAILURE.performedInCode)
        assertTrue(ActionKind.entries.filter { it.performedInCode }.containsAll(listOf(ActionKind.NOTIFY, ActionKind.DIAGNOSE_FAILURE)))
    }

    // ---------------------------------------------------------------------------------------------
    // Configuration: validated, required fields refused at start, no silent activation of an old watch
    // ---------------------------------------------------------------------------------------------

    private val watches = InMemoryWatchRepository()
    private val scheduler = object : AgentOsScheduler {
        val calls = mutableListOf<String>()
        override fun upsert(watch: Watch, enabled: Boolean): String = "sp-1".also { calls += "upsert" }
        override fun setEnabled(watch: Watch, enabled: Boolean) {
            calls += "enable"
        }
        override fun delete(watch: Watch) = Unit
        override fun schedule(watch: Watch): ScheduleState? = null
    }

    private fun service(properties: DurableProperties = DurableProperties()): WatchService {
        val factory = FakeFactorySupervision()
        return WatchService(
            watches,
            SourceAdapters(listOf(FactoryRunsAdapter(properties, factory, InMemoryIncidentRepository(), io.whozoss.durable.factory.FactoryScopes.namespaceOnly(properties, factory)))),
            scheduler, MutableClock(at), properties,
        )
    }

    private fun input(analysis: FailureAnalysis, kind: SourceKind = SourceKind.FACTORY_RUNS) =
        WatchInput(name = "Factory", namespaceId = "ns", kind = kind, dashboard = "factory", actions = WatchActions(failureAnalysis = analysis))

    private val stored = DiagnosisFixture().watch(response = FailureResponse.ALERT_ONLY, agent = null, project = null)

    @Test
    fun `the shape of the agent name and of the Jira project is checked, the response only fits Factory executions`() {
        listOf("Architect", "architect-ro", "Arch_2").forEach { assertNull(WatchService.failureAnalysisInvalid(SourceKind.FACTORY_RUNS, FailureAnalysis(FailureResponse.DIAGNOSE, it))) }
        // A dot or a space would make AgentOS read another mention: `@my.agent` is `@my`.
        listOf("my.agent", "two words", "a/b", "@Arch", "", "x".repeat(65)).filter { it.isNotEmpty() }.forEach {
            assertNotNull(WatchService.failureAnalysisInvalid(SourceKind.FACTORY_RUNS, FailureAnalysis(FailureResponse.DIAGNOSE, it)), it)
        }
        assertNotNull(WatchService.failureAnalysisInvalid(SourceKind.FACTORY_RUNS, FailureAnalysis(FailureResponse.DIAGNOSE_AND_TICKET, "Architect", "ops")))
        assertNull(WatchService.failureAnalysisInvalid(SourceKind.FACTORY_RUNS, FailureAnalysis(FailureResponse.DIAGNOSE_AND_TICKET, "Architect", "OPS")))
        listOf(SourceKind.JIRA, SourceKind.DATADOG_LOGS, SourceKind.GITHUB_ACTIONS, SourceKind.GITHUB_ISSUES).forEach {
            assertNotNull(WatchService.failureAnalysisInvalid(it, FailureAnalysis(FailureResponse.DIAGNOSE)), "$it")
            assertNull(WatchService.failureAnalysisInvalid(it, FailureAnalysis()), "$it keeps ALERT_ONLY")
        }
    }

    @Test
    fun `a watch that asks for an analysis without its required fields is refused at creation-free start, never half configured`() {
        val noAgent = stored.copy(actions = stored.actions.copy(failureAnalysis = FailureAnalysis(FailureResponse.DIAGNOSE)))
        watches.save(noAgent)
        val refusedAgent = assertFailsWith<IllegalArgumentException> { service().start(noAgent.id) }
        assertTrue("needs an architect agent" in refusedAgent.message!!, refusedAgent.message)

        val noProject = stored.copy(actions = stored.actions.copy(failureAnalysis = FailureAnalysis(FailureResponse.DIAGNOSE_AND_TICKET, "Architect")))
        watches.save(noProject)
        val refusedProject = assertFailsWith<IllegalArgumentException> { service().start(noProject.id) }
        assertTrue("jiraProjectKey" in refusedProject.message!!, refusedProject.message)
        assertTrue(scheduler.calls.isEmpty(), "nothing is scheduled for a watch that cannot run")

        // A bad shape stored by another path is refused too, not only a missing field.
        val badShape = stored.copy(actions = stored.actions.copy(failureAnalysis = FailureAnalysis(FailureResponse.DIAGNOSE_AND_TICKET, "my.agent", "OPS")))
        watches.save(badShape)
        assertFailsWith<IllegalArgumentException> { service().start(badShape.id) }
        assertTrue(scheduler.calls.isEmpty())
    }

    @Test
    fun `a service default architect satisfies the agent, and the ticket project is still never defaulted`() {
        val withDefault = DurableProperties(diagnosis = DurableProperties.Diagnosis(defaultArchitectAgent = "Architect"))
        val diagnose = stored.copy(actions = stored.actions.copy(failureAnalysis = FailureAnalysis(FailureResponse.DIAGNOSE)))
        watches.save(diagnose)

        assertEquals(WatchStatus.ACTIVE, service(withDefault).start(diagnose.id).status)

        val ticket = stored.copy(id = "w2", actions = stored.actions.copy(failureAnalysis = FailureAnalysis(FailureResponse.DIAGNOSE_AND_TICKET)))
        watches.save(ticket)
        assertFailsWith<IllegalArgumentException> { service(withDefault).start("w2") }
    }

    @Test
    fun `a watch stored before the analysis existed reads ALERT_ONLY and starts exactly as before, no Jira write is activated`() {
        val old = jacksonObjectMapper().registerModule(JavaTimeModule()).readValue<WatchActions>("""{"mode":"ALERT","slackChannel":"#f","workflowType":"bug-fix"}""")
        assertEquals(FailureAnalysis(), old.failureAnalysis)
        assertEquals(FailureResponse.ALERT_ONLY, old.failureAnalysis.response)

        val legacy = stored.copy(actions = old)
        watches.save(legacy)
        assertEquals(WatchStatus.ACTIVE, service().start(legacy.id).status)
        assertNull(service().failureAnalysisMissing(SourceKind.FACTORY_RUNS, old.failureAnalysis))
    }

    @Test
    fun `a new watch gets the analysis only from its input, the unknown fields of a stored one are ignored`() {
        val mapper = jacksonObjectMapper().registerModule(JavaTimeModule())
        val tolerant = mapper.readValue<WatchActions>("""{"failureAnalysis":{"response":"DIAGNOSE","architectAgent":"Architect","future":1}}""")
        assertEquals(FailureAnalysis(FailureResponse.DIAGNOSE, "Architect"), tolerant.failureAnalysis)
        val created = service().create(input(FailureAnalysis(FailureResponse.DIAGNOSE, "Architect")), "alice")
        assertEquals(FailureResponse.DIAGNOSE, created.actions.failureAnalysis.response)
        assertEquals(WatchMode.ALERT, created.actions.mode)
        assertFailsWith<IllegalArgumentException> { service().create(input(FailureAnalysis(FailureResponse.DIAGNOSE, "my.agent")), "alice") }
    }
}
