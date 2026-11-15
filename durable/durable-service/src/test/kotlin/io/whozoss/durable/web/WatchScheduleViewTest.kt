package io.whozoss.durable.web

import io.whozoss.durable.agentos.AgentOsScheduler
import io.whozoss.durable.agentos.ScheduleState
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchStatus
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The AgentOS schedule shown with a watch ([liveSchedule]): only for an ACTIVE watch, never an error. */
class WatchScheduleViewTest {
    private val now = Instant.parse("2026-01-01T10:00:00Z")
    private val next = Instant.parse("2026-01-01T10:05:00Z")

    private class FakeScheduler(private val answer: () -> ScheduleState?) : AgentOsScheduler {
        var reads = 0
        override fun upsert(watch: Watch, enabled: Boolean): String = "sp-1"
        override fun setEnabled(watch: Watch, enabled: Boolean) = Unit
        override fun delete(watch: Watch) = Unit
        override fun schedule(watch: Watch): ScheduleState? {
            reads++
            return answer()
        }
    }

    private fun watch(status: WatchStatus, scheduledPromptId: String? = "sp-1") = Watch(
        id = "w1", name = "Prod API", namespaceId = "ns", status = status, scheduledPromptId = scheduledPromptId,
        createdAt = now, updatedAt = now,
    )

    @Test
    fun `an active watch gets the next run AgentOS announces`() {
        val scheduler = FakeScheduler { ScheduleState(enabled = true, nextRunAt = next, lastRunAt = now) }

        val schedule = liveSchedule(scheduler, watch(WatchStatus.ACTIVE))

        assertEquals(next, schedule?.nextRunAt)
        assertEquals(true, schedule?.enabled)
    }

    @Test
    fun `a paused watch, or one without ScheduledPrompt, costs no AgentOS call`() {
        val scheduler = FakeScheduler { ScheduleState(true, next, null) }

        assertNull(liveSchedule(scheduler, watch(WatchStatus.PAUSED)))
        assertNull(liveSchedule(scheduler, watch(WatchStatus.ACTIVE, scheduledPromptId = null)))
        assertEquals(0, scheduler.reads)
    }

    @Test
    fun `a scheduler that throws or has nothing to say leaves the view without schedule`() {
        assertNull(liveSchedule(FakeScheduler { error("AgentOS down") }, watch(WatchStatus.ACTIVE)))
        assertNull(liveSchedule(FakeScheduler { null }, watch(WatchStatus.ACTIVE)))
    }
}
