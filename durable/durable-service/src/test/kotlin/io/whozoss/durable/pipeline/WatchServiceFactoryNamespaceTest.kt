package io.whozoss.durable.pipeline

import io.whozoss.durable.agentos.AgentOsScheduler
import io.whozoss.durable.agentos.ScheduleState
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.datadog.DatadogLogsAdapter
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.support.FakeDatadog
import io.whozoss.durable.support.InMemoryWatchRepository
import io.whozoss.durable.support.MutableClock
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Factory destination namespace of a watch (`actions.factoryNamespaceId`) as the cockpit sends it. */
class WatchServiceFactoryNamespaceTest {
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
        SourceAdapters(listOf(DatadogLogsAdapter(FakeDatadog(), DurableProperties()))),
        scheduler,
        MutableClock(now),
    )

    private val watch = Watch(
        id = "w1", name = "Prod API", namespaceId = "ns",
        origin = WatchOrigin(SourceKind.DATADOG_LOGS, "abc-def-ghi", "API errors"),
        createdAt = now, updatedAt = now,
    )

    private fun input(factoryNamespaceId: String?) = WatchInput(
        name = "Prod API", namespaceId = "ns", actions = WatchActions(factoryNamespaceId = factoryNamespaceId),
    )

    @Test
    fun `a blank destination is stored as none, a UUID is kept trimmed`() {
        watches.save(watch)

        assertNull(service.update("w1", input("   ")).actions.factoryNamespaceId)
        val id = "0f8fad5b-d9cb-469f-a165-70867728950e"
        assertEquals(id, service.update("w1", input(" $id ")).actions.factoryNamespaceId)
    }

    @Test
    fun `a destination that is not a UUID is refused with a clear message, on create and on update`() {
        watches.save(watch)

        val onUpdate = assertFailsWith<IllegalArgumentException> { service.update("w1", input("my-repo-namespace")) }
        assertTrue("actions.factoryNamespaceId must be a namespace id (UUID)" in onUpdate.message!!)
        assertFailsWith<IllegalArgumentException> { service.create(input("nope").copy(dashboard = "abc-def-ghi"), "me") }
        assertNull(watches.findById("w1")!!.actions.factoryNamespaceId)
    }

    @Test
    fun `the supervisor instructions are kept trimmed, blank is none, too long is refused`() {
        watches.save(watch)
        fun with(text: String?) = WatchInput(name = "Prod API", namespaceId = "ns", actions = WatchActions(supervisorInstructions = text))

        assertEquals("Group by component.", service.update("w1", with("  Group by component. ")).actions.supervisorInstructions)
        assertNull(service.update("w1", with("   ")).actions.supervisorInstructions)
        val tooLong = assertFailsWith<IllegalArgumentException> { service.update("w1", with("x".repeat(1501))) }
        assertTrue("at most 1500 characters" in tooLong.message!!)
    }
}
