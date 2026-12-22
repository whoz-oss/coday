package io.whozoss.durable.domain

import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.whozoss.durable.pipeline.GatherResult
import io.whozoss.durable.store.LegacyDocuments
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Documents written before the generalisation (LogSource, Incident, Watch.dashboard) must stay readable. */
class ReadCompatibilityTest {
    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val at = Instant.parse("2026-01-01T10:00:00Z")

    @Test
    fun `a stored watch reads with its dashboard as origin, its source as DATADOG_LOGS and defaults for the new fields`() {
        val watch = mapper.readValue<Watch>(LegacyDocuments.WATCH)

        assertEquals(WatchOrigin(SourceKind.DATADOG_LOGS, "abc-def-ghi", "API errors", "https://app.datadoghq.eu/dashboard/abc-def-ghi"), watch.origin)
        assertEquals(WatchLifecycle.RECURRING, watch.lifecycle)
        assertNull(watch.actions.notifyUser)
        val source = watch.sources.single()
        assertEquals(SourceKind.DATADOG_LOGS, source.kind)
        assertEquals("1", source.config["widgetId"])
        assertEquals("env:prod", source.query)
        assertEquals(at, source.cursorInstant)
    }

    @Test
    fun `a watch written by the new version keeps the dashboard field for the cockpit and round-trips`() {
        val watch = mapper.readValue<Watch>(LegacyDocuments.WATCH)

        val json = mapper.readTree(mapper.writeValueAsString(watch))
        assertEquals("abc-def-ghi", json.path("dashboard").path("dashboardId").asText())
        assertEquals("DATADOG_LOGS", json.path("sources").path(0).path("kind").asText())
        assertEquals("1", json.path("sources").path(0).path("widgetId").asText())
        assertEquals("2026-01-01T10:00:00Z", json.path("sources").path(0).path("cursor").asText())

        assertEquals(watch, mapper.readValue<Watch>(mapper.writeValueAsString(watch)))
    }

    @Test
    fun `a source cursor stored as an Instant reads as text or as epoch seconds`() {
        fun cursorOf(json: String) = mapper.readValue<WatchSource>(json).cursorInstant

        assertEquals(at, cursorOf("""{"id":"1","title":"t","query":"q","cursor":"2026-01-01T10:00:00Z"}"""))
        assertEquals(at, cursorOf("""{"id":"1","title":"t","query":"q","cursor":1767261600}"""))
        assertEquals(at.plusMillis(500), cursorOf("""{"id":"1","title":"t","query":"q","cursor":1767261600.500000000}"""))
        assertNull(cursorOf("""{"id":"1","title":"t","query":"q"}"""))
        // An opaque cursor of another kind stays as it is and is simply not an instant.
        val offset = mapper.readValue<WatchSource>("""{"id":"1","kind":"TESTRAIL","title":"t","query":"q","cursor":"offset=50"}""")
        assertEquals(SourceKind.TESTRAIL, offset.kind)
        assertEquals("offset=50", offset.cursor)
        assertNull(offset.cursorInstant)
    }

    @Test
    fun `a stored incident reads as a WorkItem of a Datadog source with its log fields`() {
        val item = mapper.readValue<WorkItem>(LegacyDocuments.INCIDENT)

        assertEquals(SourceKind.DATADOG_LOGS, item.sourceKind)
        assertEquals(IncidentStatus.TICKETED, item.status)
        assertEquals("api", item.service)
        assertEquals("BUG-1", item.jiraKey)
        assertEquals("Order failed", item.samples.single().message)
        assertTrue(item.samples.single().attributes.isEmpty())
        assertTrue(item.attributes.isEmpty())
        assertNull(item.externalKey)
        assertNull(item.title)
    }

    @Test
    fun `new statuses exist, BLOCKED counts as open and DONE does not`() {
        assertTrue(IncidentStatus.BLOCKED.open)
        assertTrue(!IncidentStatus.DONE.open)
        assertEquals(IncidentStatus.DONE, mapper.readValue<IncidentStatus>("\"DONE\""))
    }

    @Test
    fun `NEEDS_INFO is open and BASELINE is closed, both read back`() {
        assertTrue(IncidentStatus.NEEDS_INFO.open)
        assertTrue(!IncidentStatus.BASELINE.open)
        assertEquals(IncidentStatus.NEEDS_INFO, mapper.readValue<IncidentStatus>("\"NEEDS_INFO\""))
        assertEquals(IncidentStatus.BASELINE, mapper.readValue<IncidentStatus>("\"BASELINE\""))
    }

    @Test
    fun `a watch stored before readiness and baseline existed reads with the default criteria and no baseline`() {
        val watch = mapper.readValue<Watch>(LegacyDocuments.WATCH)

        assertTrue(watch.rules.readiness.enabled)
        assertEquals(
            listOf("symptom", "reproduction", "location", "expected", "environment"),
            watch.rules.readiness.criteria.map { it.id },
        )
        assertEquals(listOf(true, true, true, false, false), watch.rules.readiness.criteria.map { it.required })
        // Never set: the watch behaves as before (no baseline), it is not an explicit `false` either.
        assertNull(watch.rules.baseline)
        assertTrue(!watch.rules.baselineEnabled)
        // An unknown key inside `readiness` or a criterion does not break the read.
        val tolerant = mapper.readValue<WatchRules>(
            """{"readiness":{"enabled":false,"future":1,"criteria":[{"id":"symptom","required":false,"x":2}]},"baseline":true}""",
        )
        assertTrue(!tolerant.readiness.enabled)
        assertEquals(ReadinessCriterion("symptom", "", required = false), tolerant.readiness.criteria.single())
        assertTrue(tolerant.baselineEnabled)
    }

    @Test
    fun `a stored item without readiness attributes reads, a watch with readiness round-trips`() {
        val item = mapper.readValue<WorkItem>(LegacyDocuments.INCIDENT)
        assertNull(item.attributes["contentHash"])
        assertNull(item.attributes["readinessHash"])

        val watch = mapper.readValue<Watch>(LegacyDocuments.WATCH)
            .let { it.copy(rules = it.rules.copy(baseline = true, readiness = ReadinessRules(criteria = listOf(ReadinessCriterion("a", "b", false))))) }
        assertEquals(watch, mapper.readValue<Watch>(mapper.writeValueAsString(watch)))
    }

    @Test
    fun `a GATHER checkpoint written before the generalisation reads its groups as candidates`() {
        val gathered = mapper.readValue<GatherResult>(LegacyDocuments.GATHER_CHECKPOINT)

        assertTrue(gathered.sourceCursors.isEmpty())
        assertTrue(gathered.warnings.isEmpty())
        val candidate = gathered.candidates.single()
        assertEquals("fp", candidate.fingerprint)
        assertEquals(5, candidate.count)
        assertEquals("Order failed", candidate.evidence.single().message)
        assertEquals(SourceKind.DATADOG_LOGS, candidate.sourceKind)
    }

    @Test
    fun `a Factory baseline checkpoint preserves its exact snapshot cursors and warnings`() {
        val gathered = mapper.readValue<GatherResult>(LegacyDocuments.GATHER_CHECKPOINT)
        val snapshot = gathered.copy(
            candidates = gathered.candidates.map { it.copy(sourceKind = SourceKind.FACTORY_RUNS, baseline = true) },
            sourceCursors = mapOf("factory-executions" to "|ns"),
            warnings = listOf("baseline covers only returned failures"),
        )
        assertEquals(snapshot, mapper.readValue<GatherResult>(mapper.writeValueAsString(snapshot)))
    }
}
