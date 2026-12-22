package io.whozoss.durable.pipeline

import io.whozoss.durable.agentos.AgentOsScheduler
import io.whozoss.durable.agentos.ScheduleState
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.ReadinessCriterion
import io.whozoss.durable.domain.ReadinessRules
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchRules
import io.whozoss.durable.jira.JiraAdapter
import io.whozoss.durable.support.FakeAppTools
import io.whozoss.durable.support.FakeJira
import io.whozoss.durable.support.InMemoryWatchRepository
import io.whozoss.durable.support.MutableClock
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The baseline default of a new watch, and the readiness criteria a watch is given. */
class WatchServiceBaselineTest {
    private val now = Instant.parse("2026-01-01T10:00:00Z")
    private val watches = InMemoryWatchRepository()
    private val scheduler = object : AgentOsScheduler {
        override fun upsert(watch: Watch, enabled: Boolean): String = "sp-1"
        override fun setEnabled(watch: Watch, enabled: Boolean) = Unit
        override fun delete(watch: Watch) = Unit
        override fun schedule(watch: Watch): ScheduleState? = null
    }
    private val service = WatchService(
        watches,
        SourceAdapters(listOf(JiraAdapter(DurableProperties(), FakeJira(), FakeAppTools()))),
        scheduler,
        MutableClock(now),
    )

    private fun input(rules: WatchRules = WatchRules()) = WatchInput(
        name = "CSM bugs", namespaceId = "ns", kind = SourceKind.JIRA, dashboard = "project = CS AND type = Bug", rules = rules,
    )

    @Test
    fun `a new Jira watch starts without a baseline, another kind with one, unless the input says otherwise`() {
        assertEquals(false, service.create(input(), "me").rules.baseline)
        assertEquals(false, service.create(input(WatchRules(baseline = false)), "me").rules.baseline)
        assertEquals(true, service.create(input(WatchRules(baseline = true)), "me").rules.baseline)
    }

    @Test
    fun `a new watch gets the default criteria, an edit that does not mention the baseline keeps it`() {
        val created = service.create(input(), "me")
        assertTrue(created.rules.readiness.enabled)
        assertEquals(
            listOf("symptom", "reproduction", "location", "expected", "environment"),
            created.rules.readiness.criteria.map { it.id },
        )

        assertEquals(false, service.update(created.id, input()).rules.baseline)
        assertEquals(false, service.update(created.id, input(WatchRules(baseline = false))).rules.baseline)
        assertEquals(true, service.update(created.id, input(WatchRules(baseline = true))).rules.baseline)
        // The cockpit form does not send it: the stored value stays.
        assertEquals(true, service.update(created.id, input()).rules.baseline)

        // A watch stored before baselines existed has none, and an edit does not invent one.
        val legacy = created.copy(id = "legacy", rules = created.rules.copy(baseline = null))
        watches.save(legacy)
        assertNull(service.update("legacy", input()).rules.baseline)
    }

    @Test
    fun `a Factory executions watch has no baseline unless asked - false by default, an explicit true is honoured at creation and by an edit, an edit that says nothing keeps it`() {
        val factoryService = WatchService(
            watches,
            SourceAdapters(listOf(io.whozoss.durable.support.FactoryRunsFixture().let { fixture ->
                io.whozoss.durable.factory.FactoryRunsAdapter(fixture.properties, fixture.factory, fixture.incidents, fixture.scopes)
            })),
            scheduler,
            MutableClock(now),
        )
        fun factoryInput(rules: WatchRules = WatchRules()) = WatchInput(
            name = "Factory", namespaceId = "ns", kind = SourceKind.FACTORY_RUNS,
            actions = io.whozoss.durable.domain.WatchActions(factoryScope = io.whozoss.durable.domain.FactoryScope.NAMESPACE),
            rules = rules,
        )

        // Nothing said: off. Explicitly false: off. Explicitly true: on (the opt-in).
        assertEquals(false, factoryService.create(factoryInput(), "me").rules.baseline)
        assertEquals(false, factoryService.create(factoryInput(WatchRules(baseline = false)), "me").rules.baseline)
        val created = factoryService.create(factoryInput(WatchRules(baseline = true)), "me")
        assertEquals(true, created.rules.baseline)

        // An edit that does not mention it keeps what is stored; an explicit value is honoured, true or false. No stored watch is migrated by the service.
        assertEquals(true, factoryService.update(created.id, factoryInput()).rules.baseline)
        assertEquals(false, factoryService.update(created.id, factoryInput(WatchRules(baseline = false))).rules.baseline)
        assertEquals(true, factoryService.update(created.id, factoryInput(WatchRules(baseline = true))).rules.baseline)
        val stored = created.copy(id = "legacy", rules = created.rules.copy(baseline = null))
        watches.save(stored)
        assertNull(factoryService.update("legacy", factoryInput()).rules.baseline)

        // Every other kind keeps its default and its explicit value.
        assertEquals(true, service.create(input(WatchRules(baseline = true)), "me").rules.baseline)
        assertEquals(false, service.create(input(), "me").rules.baseline)
    }

    @Test
    fun `criteria need unique ids, and at least one while readiness is on`() {
        val duplicated = WatchRules(readiness = ReadinessRules(criteria = listOf(ReadinessCriterion("a"), ReadinessCriterion("a"))))
        assertFailsWith<IllegalArgumentException> { service.create(input(duplicated), "me") }

        val blank = WatchRules(readiness = ReadinessRules(criteria = listOf(ReadinessCriterion(" "))))
        assertFailsWith<IllegalArgumentException> { service.create(input(blank), "me") }

        val none = WatchRules(readiness = ReadinessRules(enabled = true, criteria = emptyList()))
        assertFailsWith<IllegalArgumentException> { service.create(input(none), "me") }
        // Switched off, no criterion is needed.
        service.create(input(WatchRules(readiness = ReadinessRules(enabled = false, criteria = emptyList()))), "me")
    }
}
