package io.whozoss.durable.github

import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.support.GithubSweepFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A watch of GitHub Actions runs, end to end on the real engine: running -> failure alerts once, an unchanged run never repeats (nor after a
 * restart), a rerun (attempt + 1) is a new event, a run already seen running still alerts when it fails after it left the page, jobs are read
 * only for a failure not yet told, pages are bounded, a run is never "gone" because of a partial page, an error fails the sweep, and nothing is
 * ever rerun, cancelled, dispatched, ticketed or sent to Factory.
 */
class GithubActionsSweepTest {
    private val f = GithubSweepFixture()
    private val run1 = "github-run:acme/app#1"

    private fun failedWithJobs(id: Long = 1, attempt: Int = 1) {
        f.github.replaceRun(f.github.run(id, "completed", "failure", attempt = attempt))
        f.github.jobs[id] = listOf(f.github.job("build", "failure", failedStep = "Run tests"), f.github.job("lint", "success"))
    }

    @Test
    fun `a run seen running then failed alerts once with the run link and the failing job, an unchanged run never repeats`() {
        f.github.runs += f.github.run(1, "in_progress", null)
        f.watches.save(f.runsWatch())

        val running = f.sweep(0)
        assertEquals(SweepStatus.COMPLETED, running.sweep.status)
        assertEquals(IncidentStatus.DETECTED, f.item(run1).status)
        assertTrue(f.notifier.sent.isEmpty(), "a run that is only running is not an event")
        assertTrue(f.github.called("listWorkflowRunJobs").isEmpty())

        failedWithJobs()
        val failed = f.sweep(15)

        assertEquals(listOf(ActionKind.NOTIFY), failed.sweep.actions.map { it.kind })
        assertEquals(IncidentStatus.FAILED, f.item(run1).status)
        val slack = f.notifier.sent.single().second
        assertTrue("failed (failure)" in slack, slack)
        assertTrue("https://github.com/acme/app/actions/runs/1" in slack, slack)
        assertTrue("failing job: build" in slack && "Run tests" in slack, slack)
        assertTrue("CI #1" in slack && "on main" in slack && "<@U123>" in slack, slack)
        assertEquals("1:failure", f.item(run1).attributes["runNotified"])
        assertEquals(1, f.github.called("listWorkflowRunJobs").size)

        // Same state, again: no message, and the jobs are not read again.
        f.sweep(30)
        f.sweep(45)
        assertEquals(1, f.notifier.sent.size)
        assertEquals(1, f.github.called("listWorkflowRunJobs").size)
        f.assertOnlyReadsAndSlack()
        assertTrue(f.incidents.items.values.all { it.sourceKind.profile == TriageProfile.RUN && !it.critical })
    }

    @Test
    fun `a restart does not repeat the alert`() {
        f.github.runs += f.github.run(1, "in_progress", null)
        f.watches.save(f.runsWatch())
        f.sweep(0)
        failedWithJobs()
        f.sweep(15)
        assertEquals(1, f.notifier.sent.size)

        val restarted = f.serviceFor(f.properties)
        f.sweep(30, restarted)
        f.sweep(45, restarted)

        assertEquals(1, f.notifier.sent.size)
        assertEquals(1, f.incidents.items.size)
    }

    @Test
    fun `a rerun is a new event of the same item, a success after a rerun is told, an attempt is never told twice`() {
        f.github.runs += f.github.run(1, "in_progress", null)
        f.watches.save(f.runsWatch())
        f.sweep(0)
        failedWithJobs()
        f.sweep(15)
        assertEquals(1, f.notifier.sent.size)

        // Rerun in progress (attempt 2): the item is open again, nothing to tell yet.
        f.github.replaceRun(f.github.run(1, "in_progress", null, attempt = 2))
        f.sweep(30)
        assertEquals(IncidentStatus.DETECTED, f.item(run1).status)
        assertEquals(1, f.notifier.sent.size)

        // Attempt 2 fails too: a second message, for attempt 2.
        failedWithJobs(attempt = 2)
        f.sweep(45)
        assertEquals(2, f.notifier.sent.size)
        assertTrue("attempt 2" in f.notifier.sent.last().second)
        assertEquals("2:failure", f.item(run1).attributes["runNotified"])
        f.sweep(60)
        assertEquals(2, f.notifier.sent.size)

        // Attempt 3 succeeds: the recovery is told, once.
        f.github.replaceRun(f.github.run(1, "completed", "success", attempt = 3))
        f.sweep(75)
        f.sweep(90)
        assertEquals(3, f.notifier.sent.size)
        assertTrue("succeeded" in f.notifier.sent.last().second && "attempt 3" in f.notifier.sent.last().second)
        assertEquals(IncidentStatus.RESOLVED, f.item(run1).status)
        f.assertOnlyReadsAndSlack()
    }

    @Test
    fun `a first-attempt success is told only when the source asks for it, cancelled and skipped never are`() {
        f.github.runs += f.github.run(1, "completed", "success")
        f.github.runs += f.github.run(2, "completed", "cancelled")
        f.github.runs += f.github.run(3, "completed", "skipped")
        f.watches.save(f.runsWatch())
        f.sweep(0)
        assertTrue(f.notifier.sent.isEmpty())
        assertEquals(IncidentStatus.RESOLVED, f.item(run1).status)
        assertEquals(IncidentStatus.DONE, f.item("github-run:acme/app#2").status)

        val g = GithubSweepFixture()
        g.github.runs += g.github.run(1, "completed", "success")
        g.watches.save(g.runsWatch(config = mapOf("repo" to "acme/app", "notifySuccess" to true)))
        g.sweep(0)
        assertEquals(1, g.notifier.sent.size)
        assertTrue("succeeded" in g.notifier.sent.single().second)
    }

    @Test
    fun `a baseline hides the finished runs, still alerts for a run that was running, and a rerun of an old run is live`() {
        f.github.runs += f.github.run(3, "in_progress", null)
        f.github.runs += f.github.run(2, "completed", "failure")
        f.github.runs += f.github.run(1, "completed", "success")
        f.watches.save(f.runsWatch(baseline = true))

        f.sweep(0)

        assertEquals(IncidentStatus.BASELINE, f.item(run1).status)
        assertEquals(IncidentStatus.BASELINE, f.item("github-run:acme/app#2").status)
        assertEquals(IncidentStatus.DETECTED, f.item("github-run:acme/app#3").status)
        assertTrue(f.notifier.sent.isEmpty())
        assertTrue(f.github.called("listWorkflowRunJobs").isEmpty(), "a baseline failure is history: its jobs are not read")

        // The run that was in progress fails later: told. The old failed run is still history.
        failedWithJobs(id = 3)
        f.sweep(15)
        assertEquals(1, f.notifier.sent.size)
        assertTrue("#3" in f.notifier.sent.single().second)
        f.sweep(30)
        assertEquals(1, f.notifier.sent.size)
        assertEquals(IncidentStatus.BASELINE, f.item("github-run:acme/app#2").status)

        // Somebody reruns the old failed run and it fails again: live, told once.
        failedWithJobs(id = 2, attempt = 2)
        f.sweep(45)
        f.sweep(60)
        assertEquals(2, f.notifier.sent.size)
        assertTrue("attempt 2" in f.notifier.sent.last().second)
    }

    @Test
    fun `a run that left the newest page is followed by id, and still alerts when it fails`() {
        f.github.runs += f.github.run(2, "in_progress", null)
        f.github.runs += f.github.run(1, "in_progress", null)
        f.watches.save(f.runsWatch())
        f.sweep(0)
        assertEquals(2, f.incidents.items.size)

        // Three newer runs push the two out of a page of 1; run 1 failed meanwhile, run 2 still runs.
        val narrow = f.serviceFor(DurableProperties(github = DurableProperties.Github(maxRuns = 1)))
        f.github.replaceRun(f.github.run(1, "completed", "failure"))
        f.github.jobs[1] = listOf(f.github.job("build", "failure", "Run tests"))
        f.github.runs.add(0, f.github.run(3, "in_progress", null))
        val run = f.sweep(15, narrow)

        assertEquals(1, run.sweep.counts.truncatedSources)
        assertEquals(IncidentStatus.FAILED, f.item(run1).status)
        assertEquals(1, f.told("failed (failure)"))
        assertEquals(IncidentStatus.DETECTED, f.item("github-run:acme/app#2").status)
        assertEquals(2, f.github.called("getWorkflowRun").size)
    }

    @Test
    fun `a 404 on the follow-up of a run is never taken for its absence, the sweep fails with what to check and every item keeps its state`() {
        f.github.runs += f.github.run(2, "in_progress", null)
        f.github.runs += f.github.run(1, "in_progress", null)
        f.watches.save(f.runsWatch())
        f.sweep(0)
        val narrow = f.serviceFor(DurableProperties(github = DurableProperties.Github(maxRuns = 1)))

        // Run 1 fell off the page and GitHub now answers 404 for it (deleted, or the token lost its access: it cannot tell).
        f.github.runs.removeAll { it.path("id").asLong() == 1L }
        f.github.runs.add(0, f.github.run(3, "in_progress", null))
        val failed = f.sweep(15, narrow)

        assertEquals(SweepStatus.FAILED, failed.sweep.status)
        assertTrue("GITHUB_TOKEN" in failed.sweep.error!! && "mute its item" in failed.sweep.error!!, failed.sweep.error)
        assertEquals(IncidentStatus.DETECTED, f.item(run1).status, "not muted: the state is preserved")
        assertEquals(IncidentStatus.DETECTED, f.item("github-run:acme/app#2").status)
        assertTrue(f.notifier.sent.isEmpty())
        assertTrue(f.incidents.items.values.none { it.fingerprint.endsWith("#3") }, "nothing of the failed sweep is stored")

        // A 500 is no different: failed, preserved, asked again. Once access is back the run that failed meanwhile is told.
        f.github.failOperation["getWorkflowRun"] = AppToolResult(false, "HTTP 500", errorType = "HTTP_SERVER_ERROR", errorMessage = "HTTP 500")
        assertEquals(SweepStatus.FAILED, f.sweep(30, narrow).sweep.status)
        f.github.failOperation.clear()
        f.github.replaceRun(f.github.run(1, "completed", "failure"))
        f.github.jobs[1] = listOf(f.github.job("build", "failure", "Run tests"))
        assertEquals(SweepStatus.COMPLETED, f.sweep(45, narrow).sweep.status)
        assertEquals(IncidentStatus.FAILED, f.item(run1).status)
        assertEquals(1, f.told("failed (failure)"))
    }

    @Test
    fun `a partial page of runs is bounded by the cap and never makes a run gone`() {
        (1L..60L).reversed().forEach { f.github.runs += f.github.run(it, "completed", "success") }
        f.watches.save(f.runsWatch())

        val run = f.sweep(0)

        assertEquals(1, run.sweep.counts.truncatedSources)
        assertEquals(50, f.incidents.items.size)
        assertEquals(2, f.github.called("listWorkflowRuns").size, "two pages of 25, then the cap")
        assertTrue(f.incidents.items.values.all { it.status == IncidentStatus.RESOLVED })

        // The oldest ones are not on the page next time either: they are not gone.
        f.sweep(15)
        assertEquals(50, f.incidents.items.size)
        assertTrue(f.incidents.items.values.none { it.status == IncidentStatus.MUTED })
    }

    @Test
    fun `the jobs of failed runs are read within their quota, the alert never depends on them`() {
        (1L..3L).forEach { f.github.runs += f.github.run(it, "in_progress", null) }
        f.watches.save(f.runsWatch())
        f.sweep(0)
        (1L..3L).forEach { failedWithJobs(it) }
        val one = f.serviceFor(DurableProperties(github = DurableProperties.Github(maxJobLookups = 1)))

        f.sweep(15, one)

        assertEquals(1, f.github.called("listWorkflowRunJobs").size)
        assertEquals(3, f.told("failed (failure)"))
        assertEquals(1, f.notifier.sent.count { "failing job: build" in it.second })

        // Jobs that cannot be read leave a note, the failure is told anyway.
        val g = GithubSweepFixture()
        g.github.runs += g.github.run(1, "in_progress", null)
        g.watches.save(g.runsWatch())
        g.sweep(0)
        g.github.replaceRun(g.github.run(1, "completed", "failure"))
        g.github.failOperation["listWorkflowRunJobs"] = AppToolResult(false, "HTTP 403", errorType = "FORBIDDEN", errorMessage = "HTTP 403")
        g.sweep(15)
        assertEquals(1, g.told("failed (failure)"))
        assertTrue("jobs not read" in g.notifier.sent.single().second)
    }

    @Test
    fun `a refused Slack message is sent again at the next sweep, and only once it went`() {
        f.github.runs += f.github.run(1, "in_progress", null)
        f.watches.save(f.runsWatch())
        f.sweep(0)
        failedWithJobs()
        f.notifier.accept = false

        val refused = f.sweep(15)
        assertEquals(SweepStatus.STALLED, refused.sweep.status)
        assertNull(f.item(run1).attributes["runNotified"])
        assertTrue(f.notifier.sent.isEmpty())

        f.notifier.accept = true
        f.sweep(30)
        f.sweep(45)
        assertEquals(1, f.told("failed (failure)"))
        assertEquals("1:failure", f.item(run1).attributes["runNotified"])
    }

    @Test
    fun `an API error fails the sweep with what to do, nothing is advanced, the next sweep recovers`() {
        f.github.runs += f.github.run(1, "completed", "failure")
        f.github.jobs[1] = listOf(f.github.job("build", "failure", "Run tests"))
        f.watches.save(f.runsWatch())
        f.github.failEvery = AppToolResult(false, "", errorType = "TOOL_NOT_AVAILABLE", errorMessage = "No tool GITHUB_API__listWorkflowRuns")

        val failed = f.sweep(0)

        assertEquals(SweepStatus.FAILED, failed.sweep.status)
        assertTrue("GITHUB_API is not installed" in failed.sweep.error!!, failed.sweep.error)
        assertTrue(f.incidents.items.isEmpty() && f.notifier.sent.isEmpty())

        f.github.failEvery = null
        val recovered = f.sweep(15)
        assertEquals(SweepStatus.COMPLETED, recovered.sweep.status)
        assertEquals(1, f.told("failed (failure)"))
    }

    @Test
    fun `a run is never ticketed, sent to Factory, rerun, cancelled or dispatched, whatever the watch carries`() {
        f.github.runs += f.github.run(1, "in_progress", null)
        val risky = f.runsWatch().let { it.copy(actions = it.actions.copy(mode = WatchMode.FIX, jiraProjectKey = "BUG")) }
        f.watches.save(risky)
        f.sweep(0)
        failedWithJobs()

        val run = f.sweep(15)

        assertTrue(run.sweep.actions.all { it.kind == ActionKind.NOTIFY }, run.sweep.actions.toString())
        f.assertOnlyReadsAndSlack()
        assertFalse(f.github.calls.any { it.second.contains("rerun", true) || it.second.contains("cancel", true) || it.second.contains("dispatch", true) })
    }
}
