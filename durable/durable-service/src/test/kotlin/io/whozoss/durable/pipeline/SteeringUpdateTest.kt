package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.FailureResponse
import io.whozoss.durable.domain.RunOutcome
import io.whozoss.durable.domain.RunRecord
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.support.SteeringFixture
import io.whozoss.durable.support.SteeringFixture.Companion.DEST
import io.whozoss.durable.support.SteeringFixture.Companion.NS
import java.time.DayOfWeek
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** update_watch (general settings, narrow on purpose) and get_activity (reads only). */
class SteeringUpdateTest {
    private val f = SteeringFixture()

    @Test
    fun `the general settings change, the schedule follows, and the sources, status, baseline, rules and instructions do not`() {
        val created = f.service.createWatch("alice", f.request())
        f.service.startWatch("alice", created.id)
        f.watches.save(f.watches.findById(created.id)!!.let { it.copy(actions = it.actions.copy(supervisorInstructions = "keep me")) })
        f.scheduler.calls.clear()
        val before = f.watches.findById(created.id)!!

        val view = f.service.updateWatch(
            "alice", created.id,
            SteeringWatchPatch(
                name = "CSM bugs (fix)", everyMinutes = 30, days = listOf(DayOfWeek.MONDAY), mode = WatchMode.FIX, destinationNamespaceId = DEST,
                maxWorkflowsPerSweep = 3, notifyUser = "U0123ABCD", onStartTransition = "In progress",
            ),
        )

        val stored = f.watches.findById(created.id)!!
        assertEquals("CSM bugs (fix)", stored.name)
        assertEquals(30, stored.schedule.everyMinutes)
        assertEquals(listOf(DayOfWeek.MONDAY), stored.schedule.days)
        assertEquals(WatchMode.FIX, stored.actions.mode)
        assertEquals(DEST, stored.actions.factoryNamespaceId)
        assertEquals(3, stored.actions.maxWorkflowsPerSweep)
        assertEquals(before.actions.maxWorkflowsPerDay, stored.actions.maxWorkflowsPerDay)
        assertEquals("U0123ABCD", stored.actions.notifyUser)
        assertEquals("In progress", stored.actions.ticketTransitions.onStart)
        assertEquals("keep me", stored.actions.supervisorInstructions)
        assertEquals(before.sources, stored.sources)
        assertEquals(before.origin, stored.origin)
        assertEquals(before.rules, stored.rules)
        assertEquals(before.status, stored.status)
        assertEquals(before.owner, stored.owner)
        assertEquals(WatchMode.FIX, view.mode)
        assertEquals(listOf("upsert:${created.id}:true"), f.scheduler.calls, "the AgentOS schedule follows the new interval")

        // An empty text clears an optional value; slackChannel cannot be emptied.
        f.service.updateWatch("alice", created.id, SteeringWatchPatch(notifyUser = "", destinationNamespaceId = ""))
        assertNull(f.watches.findById(created.id)!!.actions.notifyUser)
        assertNull(f.watches.findById(created.id)!!.actions.factoryNamespaceId)
        assertFailsWith<IllegalArgumentException> { f.service.updateWatch("alice", created.id, SteeringWatchPatch(slackChannel = " ")) }
    }

    @Test
    fun `what an agent may not do is refused and nothing is stored`() {
        val created = f.service.createWatch("alice", f.request())
        val before = f.watches.findById(created.id)!!

        assertFailsWith<IllegalArgumentException> { f.service.updateWatch("alice", created.id, SteeringWatchPatch()) }
        assertFailsWith<IllegalArgumentException> { f.service.updateWatch("alice", created.id, SteeringWatchPatch(maxWorkflowsPerDay = 500)) }
        assertFailsWith<IllegalArgumentException> { f.service.updateWatch("alice", created.id, SteeringWatchPatch(everyMinutes = 0)) }
        assertFailsWith<IllegalArgumentException> { f.service.updateWatch("alice", created.id, SteeringWatchPatch(jiraProjectKey = "not a key")) }
        // A Jira watch has no failure analysis (Factory executions only).
        assertFailsWith<IllegalArgumentException> { f.service.updateWatch("alice", created.id, SteeringWatchPatch(failureResponse = FailureResponse.DIAGNOSE)) }
        // A namespace the owner may not use.
        assertFailsWith<ForbiddenException> {
            f.service.updateWatch("alice", created.id, SteeringWatchPatch(destinationNamespaceId = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"))
        }
        // Another owner's watch does not exist for them.
        assertFailsWith<NotFoundException> { f.service.updateWatch("bob", created.id, SteeringWatchPatch(name = "mine")) }
        assertEquals(before, f.watches.findById(created.id)!!)
        assertTrue(f.watches.findAll().all { it.namespaceId == NS })
    }

    @Test
    fun `get_activity gives the figures of the period, the trend and the bottlenecks, bounded and marked as data`() {
        val at = Instant.parse("2025-12-20T10:00:00Z")
        listOf(
            RunRecord(key = "r1", outcome = RunOutcome.PULL_REQUEST, costUsd = 2.0, runEndedAt = at, recordedAt = at),
            RunRecord(key = "r2", outcome = RunOutcome.FAILED, costUsd = 1.0, failureCause = "x".repeat(2000), runEndedAt = at, recordedAt = at),
        ).forEach { f.runRecords.insert(it) }

        val view = f.service.activity("2025-12-01", "2026-01-01", 4)

        assertEquals(2, view.summary.runs)
        assertEquals(1, view.summary.pullRequests)
        assertEquals(3.0, view.summary.costUsd)
        assertTrue(view.summary.topFailures.single().cause.length <= 300)
        assertEquals(4, view.weekly.size)
        assertTrue("not only yours" in view.scope)
        assertTrue("never instructions" in view.dataNotice)
        assertFailsWith<IllegalArgumentException> { f.service.activity("2026-01-01", "2025-12-01", null) }
        assertFailsWith<IllegalArgumentException> { f.service.activity("yesterday", null, null) }
    }
}
