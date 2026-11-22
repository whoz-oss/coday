package io.whozoss.durable.factory

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.pipeline.RunState
import io.whozoss.durable.pipeline.WatchService
import io.whozoss.durable.support.FactoryRunsFixture
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A watch of Factory executions, end to end on the real engine: a failure alerts once, a human wait alerts after the delay (5 / 10 / 15, 10 by
 * default) with Factory's own date when there is one and the first-observed time ("at least") when there is not, never reset by a later sweep;
 * an answer clears the wait and a later question is a new alert; a parent Run and its fragments, and the steps blocked behind a wait, never alert
 * twice; reads are bounded and honest (an incomplete read advances and closes nothing); nothing but Slack is ever written.
 */
class FactoryRunsSweepTest {
    private val f = FactoryRunsFixture()
    private val run1 = "factory-run:ns:run-1"
    private val wf1 = "factory-workflow:ns:wf-1"

    private fun at(minutes: Long): Instant = f.start.plusSeconds(minutes * 60)

    // ---------------------------------------------------------------------------------------------
    // Failures
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a failed execution alerts once, whoever launched it, and never again after a restart`() {
        f.factory.runs += f.factory.run("run-1", "failed", fragments = listOf(FactoryFragment("run-1__f1", "implement", "failed")))
        f.factory.workflows += f.factory.workflow("wf-1", "failed")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "build", "failed", failure = "BUILD_FAILED"))
        f.watches.save(f.watch())

        val first = f.sweep(0)

        assertEquals(SweepStatus.COMPLETED, first.sweep.status)
        assertEquals(2, first.sweep.actions.size)
        assertTrue(first.sweep.actions.all { it.kind == ActionKind.NOTIFY })
        assertEquals(IncidentStatus.FAILED, f.item(run1).status)
        assertEquals(IncidentStatus.FAILED, f.item(wf1).status)
        assertEquals(2, f.notifier.sent.size)
        val run = f.notifier.sent.first { "run-1" in it.second }.second
        assertTrue("Run" in run && "failed" in run && "Fragment implement" in run && "<@U123>" in run, run)
        val workflow = f.notifier.sent.first { "wf-1" in it.second }.second
        assertTrue("Workflow" in workflow && "Step build failed (BUILD_FAILED)" in workflow, workflow)
        assertEquals("failed", f.item(run1).attributes[RunState.NOTIFIED])

        // Same state, again, and after a restart: nothing more is sent.
        f.sweep(1)
        val restarted = f.serviceFor(f.properties)
        f.sweep(2, restarted)
        f.sweep(3, restarted)
        assertEquals(2, f.notifier.sent.size)
        f.assertOnlyReadsAndSlack()
        assertTrue(f.incidents.items.values.all { it.sourceKind.profile == TriageProfile.RUN && !it.critical })
    }

    @Test
    fun `an execution that is running or finished and was never tracked needs no item, nothing is alerted`() {
        f.factory.runs += f.factory.run("run-1", "running")
        f.factory.workflows += f.factory.workflow("wf-1", "completed")
        f.factory.workflows += f.factory.workflow("wf-2", "cancelled")
        f.watches.save(f.watch())

        f.sweep(0)

        assertTrue(f.notifier.sent.isEmpty())
        assertTrue(f.incidents.items.isEmpty(), "a running, unwatched execution and a finished recorded-nowhere one need no item")
        assertTrue(f.factory.called("attempts").isEmpty() && f.factory.called("openInteractions").isEmpty())
    }

    @Test
    fun `a failed Slack message is sent again at the next sweep, and only once it went`() {
        f.factory.workflows += f.factory.workflow("wf-1", "failed")
        f.watches.save(f.watch())
        f.notifier.accept = false

        val refused = f.sweep(0)
        assertEquals(SweepStatus.STALLED, refused.sweep.status)
        assertTrue(f.notifier.sent.isEmpty())
        assertNull(f.item(wf1).attributes[RunState.NOTIFIED])

        f.notifier.accept = true
        f.sweep(1)
        f.sweep(2)
        assertEquals(1, f.notifier.sent.size)
        assertEquals("failed", f.item(wf1).attributes[RunState.NOTIFIED])
    }

    // ---------------------------------------------------------------------------------------------
    // Human waits: threshold, dates, dedupe
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a run escalation alerts after the delay counted from Factory's own openedAt, not before, and only once`() {
        f.factory.runs += f.factory.run(
            "run-1", "waiting_human_escalation", escalation = FactoryEscalation("esc-1", "Loop bound reached: retry?", at(-12)),
        )
        f.watches.save(f.watch())

        // Opened 12 minutes before the first sweep: already past the 10 minutes of the default delay.
        val first = f.sweep(0)

        assertEquals(1, first.sweep.actions.size)
        assertEquals(IncidentStatus.BLOCKED, f.item(run1).status)
        val slack = f.notifier.sent.single().second
        assertTrue("waits for a human" in slack && "for 12 min (since ${at(-12)})" in slack && "at least" !in slack, slack)
        assertTrue("Loop bound reached: retry?" in slack && "answered in Factory" in slack, slack)
        assertEquals("wait:e:esc-1", f.item(run1).attributes[RunState.NOTIFIED])

        f.sweep(1)
        f.sweep(20)
        assertEquals(1, f.notifier.sent.size, "a wait is told once, not every sweep")
        assertTrue(f.factory.called("attempts").isEmpty(), "an escalation is read from the run itself")
        f.assertOnlyReadsAndSlack()
    }

    @Test
    fun `a waiting attempt alerts only once it has waited the delay by its own waitingSince, 5, 10 or 15 minutes as configured`() {
        listOf(5 to 5L, 10 to 10L, 15 to 15L).forEach { (delay, minutes) ->
            val g = FactoryRunsFixture()
            g.factory.workflows += g.factory.workflow("wf-1", "waiting_human")
            g.factory.attempts["wf-1"] = listOf(g.factory.attempt("a1", "review", since = g.start.plusSeconds(60)))
            g.factory.questions["wf-1"] = listOf(g.factory.question("q-1", "review", "a1"))
            g.watches.save(g.watch(delay = delay))

            g.sweep(minutes) // waited minutes - 1: not yet
            assertTrue(g.notifier.sent.isEmpty(), "delay $delay: nothing before it elapsed")
            assertEquals(IncidentStatus.BLOCKED, g.item("factory-workflow:ns:wf-1").status)

            g.sweep(minutes + 1) // exactly the delay
            assertEquals(1, g.notifier.sent.size, "delay $delay")
            assertTrue("for $minutes min (since ${g.start.plusSeconds(60)})" in g.notifier.sent.single().second, g.notifier.sent.single().second)
        }
    }

    @Test
    fun `the default delay is 10 minutes and an unsupported delay is refused, never rounded`() {
        assertEquals(10, FactoryRunsAdapter.delayOf(f.watch().sources.single()))
        listOf(5, 10, 15).forEach {
            assertEquals(it, FactoryRunsAdapter.delayOf(f.watch(delay = it).sources.single()))
        }
        listOf(0, 1, 7, 20, 60).forEach { bad ->
            assertFailsWith<IllegalArgumentException>("$bad") { FactoryRunsAdapter.delayOf(f.watch(delay = bad).sources.single()) }
        }
        val adapter = FactoryRunsAdapter(f.properties, f.factory, f.incidents, f.scopes)
        assertFailsWith<IllegalArgumentException> { adapter.validate(f.watch().sources.single().copy(config = mapOf("waitDelayMinutes" to 10, "x" to 1))) }
        assertFailsWith<IllegalArgumentException> { adapter.validate(f.watch().sources.single().copy(config = mapOf("waitDelayMinutes" to "soon"))) }
        adapter.validate(f.watch().sources.single().copy(config = mapOf("waitDelayMinutes" to "15")))
    }

    @Test
    fun `when Factory gives no date the first observation is kept, never reset by a sweep, and the alert says at least`() {
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", since = null))
        f.factory.questions["wf-1"] = listOf(f.factory.question("q-1", "review", "a1"))
        f.watches.save(f.watch())

        f.sweep(0)
        assertEquals(mapOf("q:q-1" to at(0).toString()), f.item(wf1).attributes["waitObserved"])
        // Many sweeps later the first observation is still the first one: the wait is not young again each time.
        (1L..9L).forEach { f.sweep(it) }
        assertTrue(f.notifier.sent.isEmpty(), "9 minutes after the first observation: below the 10 minutes")
        assertEquals(mapOf("q:q-1" to at(0).toString()), f.item(wf1).attributes["waitObserved"])

        f.sweep(10)

        val slack = f.notifier.sent.single().second
        assertTrue("for at least 10 min (first observed at ${at(0)}: Factory gives no date for this question)" in slack, slack)
        assertFalse("(since" in slack)
        f.sweep(11)
        f.sweep(30)
        assertEquals(1, f.notifier.sent.size)
    }

    @Test
    fun `an answer clears the wait, a later question is a separate alert with its own delay`() {
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", since = at(-20)))
        f.factory.questions["wf-1"] = listOf(f.factory.question("q-1", "review", "a1", "First question?"))
        f.watches.save(f.watch())

        f.sweep(0)
        assertEquals(1, f.notifier.sent.size)
        assertTrue("First question?" in f.notifier.sent.single().second)
        assertEquals(IncidentStatus.BLOCKED, f.item(wf1).status)

        // Answered: the question is gone, the workflow runs again.
        f.factory.workflows[0] = f.factory.workflow("wf-1", "running")
        f.factory.questions["wf-1"] = emptyList()
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", status = "running"))
        f.sweep(1)
        val running = f.item(wf1)
        assertEquals(IncidentStatus.DETECTED, running.status)
        assertEquals(emptyMap<String, Any?>(), running.attributes["waitObserved"])
        assertEquals(1, f.notifier.sent.size)

        // A second, different question: its own wait, dated by the new attempt, alerted after its own delay.
        f.factory.workflows[0] = f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a2", "review", since = at(2), number = 2))
        f.factory.questions["wf-1"] = listOf(f.factory.question("q-2", "review", "a2", "Second question?"))
        f.sweep(5) // 3 minutes into the new wait: not yet
        assertEquals(1, f.notifier.sent.size)
        f.sweep(12) // 10 minutes into it

        assertEquals(2, f.notifier.sent.size)
        assertTrue("Second question?" in f.notifier.sent.last().second)
        assertEquals("wait:q:q-2", f.item(wf1).attributes[RunState.NOTIFIED])
        f.sweep(13)
        assertEquals(2, f.notifier.sent.size)
    }

    @Test
    fun `two questions open at once are two alerts, each once, the oldest first`() {
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(
            f.factory.attempt("a1", "review", since = at(-30)),
            f.factory.attempt("a2", "test", since = at(-15)),
        )
        f.factory.questions["wf-1"] = listOf(
            f.factory.question("q-2", "test", "a2", "Second?"),
            f.factory.question("q-1", "review", "a1", "First?"),
        )
        f.watches.save(f.watch())

        f.sweep(0)
        f.sweep(1)
        f.sweep(2)
        f.sweep(3)

        assertEquals(2, f.notifier.sent.size)
        assertTrue("First?" in f.notifier.sent[0].second && "Second?" in f.notifier.sent[1].second)
    }

    @Test
    fun `a step blocked behind a failed or waiting step is not a wait of its own, nor does a parent and its fragment alert twice`() {
        f.factory.runs += f.factory.run(
            "run-1", "waiting_human",
            fragments = listOf(FactoryFragment("run-1__f1", "implement", "waiting_human")),
        )
        // The fragment is also in the workflow list, and so is a lookalike of Factory's `<run>__f<n>` shape.
        f.factory.workflows += f.factory.workflow("run-1__f1", "waiting_human")
        f.factory.workflows += f.factory.workflow("run-1__f2", "failed")
        f.factory.attempts["run-1__f1"] = listOf(
            f.factory.attempt("a1", "review", since = at(-20)),
            // A blocked dependent step: not waiting for a human, no wait of its own.
            f.factory.attempt("a2", "deploy", status = "pending"),
        )
        f.factory.questions["run-1__f1"] = listOf(f.factory.question("q-1", "review", "a1"))
        f.watches.save(f.watch())

        f.sweep(0)
        f.sweep(1)

        assertEquals(listOf(run1), f.incidents.items.values.map { it.fingerprint }, "only the parent is an item")
        assertEquals(1, f.notifier.sent.size)
        assertEquals(1, FactoryRunStateWaits.of(f.item(run1)).size)
    }

    @Test
    fun `an interaction and an attempt waiting with no question are waits, an interaction without a date is dated by the attempt of its step`() {
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", since = at(-30)), f.factory.attempt("a2", "test", since = at(-5)))
        f.factory.interactions["wf-1"] = listOf(f.factory.interaction("i-1", "review", "Approve the plan?"))
        f.watches.save(f.watch())

        f.sweep(0)

        val waits = FactoryRunStateWaits.of(f.item(wf1)).map { it.id }.toSet()
        assertEquals(setOf("i:i-1", "a:a2@${at(-5)}"), waits, "the attempt of the interaction's step is covered by it, a2 waits alone")
        assertEquals(1, f.notifier.sent.size, "the interaction is due (30 min), the attempt a2 (5 min) is not yet")
        assertTrue("Approve the plan?" in f.notifier.sent.single().second)
        f.sweep(5)
        assertEquals(2, f.notifier.sent.size, "a2 has now waited 10 minutes")
    }

    // ---------------------------------------------------------------------------------------------
    // Recovery
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a wait that ends with the execution completed is closed quietly, a recovery is not an alert`() {
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", since = at(-20)))
        f.factory.questions["wf-1"] = listOf(f.factory.question("q-1", "review", "a1"))
        f.watches.save(f.watch())
        f.sweep(0)
        assertEquals(IncidentStatus.BLOCKED, f.item(wf1).status)

        f.factory.workflows[0] = f.factory.workflow("wf-1", "completed")
        f.sweep(1)
        f.sweep(2)

        assertEquals(IncidentStatus.RESOLVED, f.item(wf1).status)
        assertEquals(1, f.notifier.sent.size, "a recovery is not an alert")
        assertEquals(emptyMap<String, Any?>(), f.item(wf1).attributes["waitObserved"])
    }

    // ---------------------------------------------------------------------------------------------
    // Incomplete and failed reads
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a list that fails fails the sweep and advances nothing, the next sweep recovers`() {
        f.factory.workflows += f.factory.workflow("wf-1", "failed")
        f.watches.save(f.watch())
        f.factory.failing["listWorkflows"] = FactoryReadException("Factory 503 on the list of workflows")

        val failed = f.sweep(0)

        assertEquals(SweepStatus.FAILED, failed.sweep.status)
        assertTrue("503" in failed.sweep.error!!, failed.sweep.error)
        assertTrue(f.incidents.items.isEmpty() && f.notifier.sent.isEmpty())

        f.factory.failing.clear()
        assertEquals(SweepStatus.COMPLETED, f.sweep(1).sweep.status)
        assertEquals(1, f.notifier.sent.size)
    }

    @Test
    fun `details that cannot be read neither raise nor clear a wait, the item keeps its state and the sweep says so`() {
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", since = at(-20)))
        f.factory.questions["wf-1"] = listOf(f.factory.question("q-1", "review", "a1"))
        f.watches.save(f.watch())
        f.factory.failing["attempts"] = FactoryReadException("Factory 500 on the attempts of wf-1")

        val unread = f.sweep(0)

        assertEquals(SweepStatus.COMPLETED, unread.sweep.status)
        assertEquals(1, unread.sweep.counts.truncatedSources)
        assertTrue(f.incidents.items.isEmpty() && f.notifier.sent.isEmpty(), "nothing is decided from a read that did not complete")
        assertTrue("its waits are not decided this sweep" in unread.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!)

        // Read at last: the wait is alerted.
        f.factory.failing.clear()
        f.sweep(1)
        assertEquals(1, f.notifier.sent.size)
        assertEquals(IncidentStatus.BLOCKED, f.item(wf1).status)

        // Then the details fail again while the item is blocked: it stays blocked, nothing is cleared, nothing is repeated.
        f.factory.failing["attempts"] = FactoryReadException("Factory unreachable on the attempts of wf-1")
        f.sweep(2)
        assertEquals(IncidentStatus.BLOCKED, f.item(wf1).status)
        assertEquals(1, f.notifier.sent.size)
    }

    @Test
    fun `a truncated list is reported, never claimed exhaustive, and never makes an execution gone`() {
        f.factory.runs += f.factory.run("run-1", "waiting_human_escalation", escalation = FactoryEscalation("esc-1", "retry?", at(-30)))
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", since = at(-30)))
        f.factory.questions["wf-1"] = listOf(f.factory.question("q-1", "review", "a1"))
        f.watches.save(f.watch())
        f.sweep(0)
        assertEquals(2, f.incidents.items.size)

        // Factory caps its workflow list and flags it: wf-1 is not in it any more, and the run list is cut too.
        f.factory.workflows.clear()
        f.factory.workflowsCut = true
        f.factory.runsCut = 3
        val cut = f.sweep(1)

        assertEquals(1, cut.sweep.counts.truncatedSources)
        val note = cut.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!
        assertTrue("more workflows than" in note && "more runs than" in note, note)
        // wf-1 is read again by id: it exists, and stays blocked.
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.workflowsCut = true
        f.sweep(2)
        assertEquals(IncidentStatus.BLOCKED, f.item(wf1).status)
        assertTrue(f.factory.called("getWorkflow").isNotEmpty())
    }

    @Test
    fun `a known active execution that no list returned is read again by id, a 404 or an absent answer never closes it, only removed does`() {
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", since = at(-30)))
        f.factory.questions["wf-1"] = listOf(f.factory.question("q-1", "review", "a1"))
        f.watches.save(f.watch())
        f.sweep(0)

        // Not listed any more, Factory says "absent": ambiguous (mapping or access lost?): kept as it was, reported.
        f.factory.workflows.clear()
        f.factory.workflowState["wf-1"] = "absent"
        val absent = f.sweep(1)
        assertEquals(IncidentStatus.BLOCKED, f.item(wf1).status)
        assertEquals(1, absent.sweep.counts.truncatedSources)
        assertTrue("may be deleted, or the mapping or the access changed" in absent.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!)

        // A 404 on the read is the same: never a deletion.
        f.factory.workflowState.clear()
        f.factory.failing["getWorkflow"] = FactoryReadException("Factory 404 on the workflow wf-1", notFound = true)
        val notFound = f.sweep(2)
        assertEquals(IncidentStatus.BLOCKED, f.item(wf1).status)
        assertTrue("never taken for a deletion" in notFound.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!)
        assertEquals(1, f.notifier.sent.size)

        // Removed in Factory is definite: the item is closed.
        f.factory.failing.clear()
        f.factory.workflowState["wf-1"] = "removed"
        f.sweep(3)
        assertEquals(IncidentStatus.DONE, f.item(wf1).status)
    }

    @Test
    fun `the details read per sweep are bounded, an execution past the budget is left for the next sweep`() {
        (1..5).forEach { n ->
            f.factory.workflows += f.factory.workflow("wf-$n", "waiting_human")
            f.factory.attempts["wf-$n"] = listOf(f.factory.attempt("a$n", "review", since = at(-30)))
            f.factory.questions["wf-$n"] = listOf(f.factory.question("q-$n", "review", "a$n"))
        }
        f.watches.save(f.watch())
        // Each waiting workflow costs 1 detail read: a budget of 2 reads two of them.
        val tight = f.serviceFor(DurableProperties(factory = DurableProperties.Factory(maxDetailReads = 2)))

        val first = f.sweep(0, tight)

        assertEquals(1, first.sweep.counts.truncatedSources)
        assertEquals(2, f.incidents.items.size)
        assertEquals(2, f.notifier.sent.size)
        assertTrue("at most 2 execution(s) per sweep" in first.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!)
        f.sweep(1, tight)
        f.sweep(2, tight)
        assertEquals(5, f.incidents.items.size, "the others are read at the following sweeps")
        assertEquals(5, f.notifier.sent.size)
    }

    @Test
    fun `the executions tracked per sweep are capped and the rest is reported`() {
        (1..5).forEach { n -> f.factory.workflows += f.factory.workflow("wf-$n", "failed") }
        f.watches.save(f.watch())
        val capped = f.serviceFor(DurableProperties(factory = DurableProperties.Factory(maxRuns = 3)))

        val first = f.sweep(0, capped)

        assertEquals(1, first.sweep.counts.truncatedSources)
        assertEquals(3, f.incidents.items.size)
        assertTrue("2 execution(s) beyond the cap of 3" in first.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!)
        f.sweep(1, capped)
        assertEquals(5, f.incidents.items.size, "the failures already recorded are left alone, the others come in")
        assertEquals(5, f.notifier.sent.size)
    }

    // ---------------------------------------------------------------------------------------------
    // Partial reads and parallel waits
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a partial detail list is never used, whichever of the three is cut, and it erases neither the first observation nor the told marker`() {
        listOf("attempts", "openInteractions", "agentQuestions").forEach { op ->
            val g = FactoryRunsFixture()
            g.factory.workflows += g.factory.workflow("wf-1", "waiting_human")
            g.factory.attempts["wf-1"] = listOf(g.factory.attempt("a1", "review", since = null))
            g.factory.questions["wf-1"] = listOf(g.factory.question("q-1", "review", "a1"))
            g.watches.save(g.watch())
            g.sweep(0)
            g.sweep(10)
            assertEquals(1, g.notifier.sent.size, op)
            val before = g.item(wf1).attributes

            // The cut list shows a wait of its own and none of q-1: used, it would drop q-1's markers and date q-2 from a partial picture.
            g.factory.cutDetails += op
            g.factory.questions["wf-1"] = listOf(g.factory.question("q-2", "review", "a1", "Other?"))
            val cut = g.sweep(11)

            assertEquals(1, cut.sweep.counts.truncatedSources, op)
            assertTrue("Factory cut the list of its" in cut.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!, op)
            val after = g.item(wf1)
            assertEquals(IncidentStatus.BLOCKED, after.status, op)
            assertEquals(mapOf("q:q-1" to g.start.toString()), after.attributes["waitObserved"], op)
            assertEquals(before["waitTold"], after.attributes["waitTold"], op)
            assertEquals(before[RunState.NOTIFIED], after.attributes[RunState.NOTIFIED], op)
            assertEquals(1, g.notifier.sent.size, op)
        }
    }

    @Test
    fun `more waiting fragments than are read are refused with a warning and the item keeps its waits`() {
        fun fragments(n: Int) = (1..n).map { FactoryFragment("run-1__f$it", "implement", "waiting_human") }
        (1..4).forEach { n ->
            f.factory.attempts["run-1__f$n"] = listOf(f.factory.attempt("a$n", "review$n", since = at(-20)))
            f.factory.questions["run-1__f$n"] = listOf(f.factory.question("q-$n", "review$n", "a$n"))
        }
        f.factory.runs += f.factory.run("run-1", "waiting_human", fragments = fragments(2))
        f.watches.save(f.watch())
        f.sweep(0)
        assertEquals(2, FactoryRunStateWaits.of(f.item(run1)).size)
        assertEquals(1, f.notifier.sent.size)
        val detailReads = f.factory.called("attempts").size

        // Four fragments wait now: deciding from the first three would drop the markers of the others and alert the second wait.
        f.factory.runs[0] = f.factory.run("run-1", "waiting_human", fragments = fragments(4))
        val over = f.sweep(1)

        assertEquals(1, over.sweep.counts.truncatedSources)
        assertTrue("4 fragments wait for a human, more than the 3" in over.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!)
        assertEquals(2, FactoryRunStateWaits.of(f.item(run1)).size, "the item is not advanced")
        assertEquals(1, f.notifier.sent.size)
        assertEquals(detailReads, f.factory.called("attempts").size, "nothing was read for it")
    }

    @Test
    fun `a new waiting interval of the same attempt is a new wait, even with no sweep seeing it run in between`() {
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", since = at(-20)))
        f.watches.save(f.watch())
        f.sweep(0)
        assertEquals(1, f.notifier.sent.size)
        assertEquals(setOf("a:a1@${at(-20)}"), FactoryRunStateWaits.of(f.item(wf1)).map { it.id }.toSet())

        // Resumed and waiting again between two sweeps: same attempt id, another waitingSince.
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", since = at(2)))
        f.sweep(5)
        assertEquals(1, f.notifier.sent.size, "3 minutes into the new interval")
        f.sweep(12)

        assertEquals(2, f.notifier.sent.size)
        assertEquals(setOf("a:a1@${at(2)}"), FactoryRunStateWaits.of(f.item(wf1)).map { it.id }.toSet())
        f.sweep(13)
        assertEquals(2, f.notifier.sent.size)
    }

    @Test
    fun `a parent Run whose status says running but whose fragment waits is seen waiting, from the list alone`() {
        f.factory.runs += f.factory.run(
            "run-1", "running",
            fragments = listOf(FactoryFragment("run-1__f1", "implement", "waiting_human"), FactoryFragment("run-1__f2", "test", "running")),
        )
        f.factory.attempts["run-1__f1"] = listOf(f.factory.attempt("a1", "review", since = at(-20)))
        f.factory.questions["run-1__f1"] = listOf(f.factory.question("q-1", "review", "a1"))
        f.watches.save(f.watch())

        f.sweep(0)

        assertEquals(IncidentStatus.BLOCKED, f.item(run1).status)
        assertEquals(1, f.notifier.sent.size)
        assertEquals(listOf("run-1__f1"), f.factory.called("attempts").map { it.second }.distinct())
    }

    @Test
    fun `a tracked wait is not cleared by an aggregate status that says running while its question is still open, and an untracked parallel wait is a documented limit`() {
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", since = at(-20)))
        f.factory.questions["wf-1"] = listOf(f.factory.question("q-1", "review", "a1"))
        // Another workflow runs while one of its branches waits: the list says running, and shows no step.
        f.factory.workflows += f.factory.workflow("wf-2", "running")
        f.factory.attempts["wf-2"] = listOf(f.factory.attempt("b1", "review", since = at(-20)))
        f.factory.questions["wf-2"] = listOf(f.factory.question("q-2", "review", "b1"))
        f.watches.save(f.watch())
        f.sweep(0)
        assertEquals(1, f.notifier.sent.size)
        assertTrue(f.incidents.items.values.none { it.fingerprint == "factory-workflow:ns:wf-2" }, "limit: a running workflow is not read for a parallel wait")

        // wf-1 now says running too (another branch runs), its question is still open: it stays blocked, nothing is repeated.
        f.factory.workflows[0] = f.factory.workflow("wf-1", "running")
        f.sweep(1)
        f.sweep(2)

        assertEquals(IncidentStatus.BLOCKED, f.item(wf1).status)
        assertEquals(1, f.notifier.sent.size)
        assertEquals(setOf("q:q-1"), FactoryRunStateWaits.of(f.item(wf1)).map { it.id }.toSet())
    }

    // ---------------------------------------------------------------------------------------------
    // ALERT only, security
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `nothing is ever started, retried, answered or cancelled, whatever the mode a stored watch carries`() {
        f.factory.workflows += f.factory.workflow("wf-1", "failed")
        f.factory.runs += f.factory.run("run-1", "waiting_human_escalation", escalation = FactoryEscalation("esc-1", "retry?", at(-30)))
        f.watches.save(f.watch(mode = WatchMode.FIX))

        val run = f.sweep(0)

        assertTrue(run.sweep.actions.all { it.kind == ActionKind.NOTIFY }, run.sweep.actions.toString())
        f.assertOnlyReadsAndSlack()
        assertTrue(f.workflows.starts.isEmpty())
        assertEquals(2, f.notifier.sent.size)
    }

    @Test
    fun `a mode other than ALERT is refused for Factory executions, with the reason, at creation and activation`() {
        listOf(WatchMode.TICKET, WatchMode.FIX).forEach { mode ->
            val reason = WatchService.unsupportedActionReason(io.whozoss.durable.domain.SourceKind.FACTORY_RUNS, mode)
            assertTrue(reason != null && "only ALERT" in reason && "answers or cancels" in reason, reason)
        }
        assertNull(WatchService.unsupportedActionReason(io.whozoss.durable.domain.SourceKind.FACTORY_RUNS, WatchMode.ALERT))
        assertTrue(io.whozoss.durable.domain.SourceKind.FACTORY_RUNS.alertOnly)
    }

    @Test
    fun `only the word factory is inspected, an address is never taken from data, and the ids that reach a URL are validated`() {
        val adapter = FactoryRunsAdapter(f.properties, f.factory, f.incidents, f.scopes)
        assertTrue(adapter.recognizes("factory") && adapter.recognizes(" Factory runs ") && !adapter.recognizes("https://evil.example/factory"))
        assertFailsWith<IllegalArgumentException> { adapter.inspect("ns", "alice", "https://evil.example/api/factory/runs") }
        assertTrue(f.factory.calls.isEmpty(), "a refused address reads nothing")

        val inspected = adapter.inspect("ns", "alice", "factory")
        assertEquals(io.whozoss.durable.domain.SourceKind.FACTORY_RUNS, inspected.origin.kind)
        assertTrue(f.factory.calls.isEmpty(), "inspecting reads nothing: which namespaces are read is decided per watch, by its scope, never by a text")

        // The client refuses an id that is not a Factory id before any request (no path traversal, no query smuggling).
        val client = FactoryClient(DurableProperties(factory = DurableProperties.Factory(url = "http://127.0.0.1:1")))
        listOf("../x", "a/b", "a?b=1", "a b", "").forEach { bad ->
            val e = assertFailsWith<FactoryReadException>(bad) { client.getWorkflow("ns", bad) }
            assertTrue("Invalid workflow id" in e.message!!, e.message)
            assertFailsWith<FactoryReadException> { client.listRuns(bad, 10) }
        }
    }

    @Test
    fun `each execution has one item per Factory namespace, and a watch never reads another namespace than its own`() {
        val destination = "0f8fad5b-d9cb-469f-a165-70867728950e"
        f.factory.workflows += f.factory.workflow("wf-1", "failed")
        f.watches.save(f.watch().let { it.copy(actions = it.actions.copy(factoryNamespaceId = destination)) })

        f.sweep(0)

        assertTrue(f.factory.calls.all { it.first in setOf("listRuns", "listWorkflows", "attempts") && it.second in setOf(destination, "wf-1") }, f.factory.calls.toString())
        assertTrue(f.factory.called("listRuns").all { it.second == destination } && f.factory.called("listWorkflows").all { it.second == destination })
        assertEquals("factory-workflow:$destination:wf-1", f.incidents.items.values.single().fingerprint)
    }

    @Test
    fun `a Factory execution is never baselined - a failure the watch finds is treated whatever baseline a stored watch carries, a wait on a running one too`() {
        f.factory.workflows += f.factory.workflow("wf-old", "failed")
        f.factory.workflows += f.factory.workflow("wf-1", "waiting_human")
        f.factory.attempts["wf-1"] = listOf(f.factory.attempt("a1", "review", since = at(-30)))
        f.factory.questions["wf-1"] = listOf(f.factory.question("q-1", "review", "a1"))
        // `true` is what every Factory watch used to be created with (the cockpit sent it from a hidden field, the service defaulted to it).
        f.watches.save(f.watch(baseline = true))

        f.sweep(0)
        f.sweep(1)

        assertEquals(IncidentStatus.FAILED, f.item("factory-workflow:ns:wf-old").status)
        assertEquals(2, f.notifier.sent.size)
        assertTrue(f.notifier.sent.any { "wf-old" in it.second } && f.notifier.sent.any { "wf-1" in it.second })
        assertEquals("failed", f.item("factory-workflow:ns:wf-old").attributes[RunState.NOTIFIED])
        assertTrue(f.incidents.items.values.none { it.status == IncidentStatus.BASELINE })
    }

    /** What an earlier version stored for a failure it hid as history: BASELINE, no event, never told. */
    private fun historyItem(id: String, updatedAt: Instant = at(-60), ns: String = "ns") = io.whozoss.durable.domain.WorkItem(
        id = "i-$ns-$id", watchId = FactoryRunsFixture.WATCH_ID, fingerprint = "factory-workflow:$ns:$id",
        sourceKind = io.whozoss.durable.domain.SourceKind.FACTORY_RUNS, sourceId = FactoryRunsAdapter.SOURCE_ID, title = "Fix the export", externalKey = id,
        attributes = mapOf(
            RunState.STATE to "FAILURE", RunState.EVENT to "", "namespace" to ns,
            io.whozoss.durable.pipeline.FactoryRunState.KIND to "workflow", io.whozoss.durable.pipeline.FactoryRunState.FACTORY_ID to id,
        ),
        status = IncidentStatus.BASELINE,
        history = listOf(io.whozoss.durable.domain.StatusChange(IncidentStatus.BASELINE, updatedAt, "baseline: finished before the watch started")),
        firstSeen = updatedAt, lastSeen = updatedAt, createdAt = updatedAt, updatedAt = updatedAt,
    )

    @Test
    fun `failures an earlier version hid as baseline are released within a bound per sweep, each treated once and never again`() {
        (1..5).forEach { n ->
            f.factory.workflows += f.factory.workflow("wf-$n", "failed")
            f.incidents.save(historyItem("wf-$n", at(-60L + n)))
        }
        // A finished execution of the same history that did not fail stays what it was, and so does an unrelated tracked one.
        f.factory.workflows += f.factory.workflow("wf-done", "completed")
        f.incidents.save(historyItem("wf-done"))
        f.watches.save(f.watch(baseline = true).let { it.copy(lastSweepAt = at(-30)) })
        val bounded = f.serviceFor(DurableProperties(factory = DurableProperties.Factory(maxBaselineReleases = 2)))

        val first = f.sweep(0, bounded)
        assertEquals(2, f.incidents.items.values.count { it.status == IncidentStatus.FAILED }, "at most 2 released per sweep")
        assertEquals(2, f.notifier.sent.size)
        assertEquals(1, first.sweep.counts.truncatedSources)
        assertTrue("wait to be treated at the next sweeps" in first.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!)
        val released = f.incidents.items.values.filter { it.status == IncidentStatus.FAILED }
        assertTrue(released.all { it.history.last().note == io.whozoss.durable.pipeline.FactoryRunState.RELEASED_NOTE })
        assertTrue(released.all { it.attributes[RunState.NOTIFIED] == "failed" })

        // The next sweeps release the following ones, and nothing is ever sent twice.
        f.sweep(1, bounded)
        f.sweep(2, bounded)
        f.sweep(3, bounded)
        f.sweep(4, bounded)
        assertEquals(5, f.incidents.items.values.count { it.status == IncidentStatus.FAILED })
        assertEquals(5, f.notifier.sent.size)
        assertEquals(IncidentStatus.BASELINE, f.item("factory-workflow:ns:wf-done").status, "only a FAILED execution is released")
        f.assertOnlyReadsAndSlack()

        // And after a restart: nothing more.
        f.sweep(5, f.serviceFor(f.properties))
        assertEquals(5, f.notifier.sent.size)
    }

    @Test
    fun `the release bound is one budget for the whole sweep, never a share rounded up per namespace`() {
        val a = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val b = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
        val c = "cccccccc-cccc-cccc-cccc-cccccccccccc"
        val owner = "alice@example.com"
        f.access.allowed = mapOf(owner to setOf(a, b, c))
        listOf(a to "w-a", b to "w-b", c to "w-c").forEach { (ns, id) -> f.factory.workstreams += FactoryWorkstream(id, id.uppercase(), "active", ns) }
        // Two hidden failures in each of THREE namespaces: more namespaces (3) than the cap (2), which a per-namespace share rounded up to 1 would exceed (3 released).
        listOf(a, b, c).forEach { ns ->
            (1..2).forEach { n ->
                val id = "wf-${ns.take(1)}$n"
                f.factory.workflowsByNamespace.getOrPut(ns) { mutableListOf() } += f.factory.workflow(id, "failed")
                f.incidents.save(historyItem(id, at(-60L + n), ns))
            }
        }
        f.watches.save(f.watch().let { it.copy(actions = it.actions.copy(factoryScope = io.whozoss.durable.domain.FactoryScope.ALL)) })
        val bounded = f.serviceFor(DurableProperties(factory = DurableProperties.Factory(maxBaselineReleases = 2)))

        val first = f.sweep(0, bounded)

        assertEquals(2, f.incidents.items.values.count { it.status == IncidentStatus.FAILED }, "two in all, whatever the number of namespaces")
        assertEquals(2, f.notifier.sent.size)
        assertEquals(4, f.incidents.items.values.count { it.status == IncidentStatus.BASELINE })
        assertTrue("at most 2 per sweep, all namespaces together" in first.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!)

        // Never more than 2 at a time, none lost, none told twice.
        f.sweep(1, bounded)
        assertEquals(4, f.incidents.items.values.count { it.status == IncidentStatus.FAILED })
        f.sweep(2, bounded)
        f.sweep(3, bounded)
        assertEquals(6, f.incidents.items.values.count { it.status == IncidentStatus.FAILED })
        assertEquals(6, f.notifier.sent.size)
        assertTrue(f.incidents.items.values.none { it.status == IncidentStatus.BASELINE })
    }

    @Test
    fun `the shares of a bound add up to the bound, never more, whatever the number of namespaces`() {
        assertEquals(listOf(100), FactoryRunsAdapter.allocate(100, 1))
        assertEquals(listOf(34, 33, 33), FactoryRunsAdapter.allocate(100, 3))
        assertEquals(listOf(1, 1, 0), FactoryRunsAdapter.allocate(2, 3), "a bound lower than the namespaces: nobody gets a share rounded up")
        assertEquals(listOf(0, 0), FactoryRunsAdapter.allocate(0, 2))
        assertEquals(listOf(0, 0), FactoryRunsAdapter.allocate(-5, 2))
        assertEquals(listOf(7), FactoryRunsAdapter.allocate(7, 0))
        listOf(1 to 1, 2 to 5, 7 to 3, 30 to 20, 60 to 7, 100 to 100).forEach { (total, n) ->
            val shares = FactoryRunsAdapter.allocate(total, n)
            assertEquals(n, shares.size)
            assertEquals(total, shares.sum(), "$total over $n")
            assertTrue(shares.maxOrNull()!! - shares.minOrNull()!! <= 1, "fair: $shares")
        }
    }

    @Test
    fun `with more namespaces than a per-sweep bound, no more than the bound is tracked in all, and the namespaces left out are read at the following sweeps`() {
        val a = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val b = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
        val c = "cccccccc-cccc-cccc-cccc-cccccccccccc"
        f.access.allowed = mapOf("alice@example.com" to setOf(a, b, c))
        listOf(a to "w-a", b to "w-b", c to "w-c").forEach { (ns, id) -> f.factory.workstreams += FactoryWorkstream(id, id.uppercase(), "active", ns) }
        // Three failures in each of THREE namespaces, and a bound of 2 executions per sweep: a share rounded up to 1 per namespace would track 3.
        listOf(a, b, c).forEach { ns ->
            (1..3).forEach { n -> f.factory.workflowsByNamespace.getOrPut(ns) { mutableListOf() } += f.factory.workflow("wf-${ns.take(1)}$n", "failed") }
        }
        f.watches.save(f.watch().let { it.copy(actions = it.actions.copy(factoryScope = io.whozoss.durable.domain.FactoryScope.ALL)) })
        val capped = f.serviceFor(DurableProperties(factory = DurableProperties.Factory(maxRuns = 2)))

        val first = f.sweep(0, capped)

        assertEquals(2, f.incidents.items.size, "two executions in all, whatever the number of namespaces")
        assertEquals(2, f.notifier.sent.size)
        assertEquals(1, first.sweep.counts.truncatedSources)
        val note = first.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!
        assertTrue("1 of 3 workstream(s) are not read this sweep" in note && "is 2" in note, note)
        assertEquals(setOf(a, b), f.incidents.items.values.map { it.attributes["namespace"] }.toSet(), "the first two of the ring")

        // The ring moves on: the namespace left out is read next, nothing is lost, and the bound still holds for every sweep.
        f.sweep(1, capped)
        assertTrue(f.incidents.items.values.any { it.attributes["namespace"] == c }, "the third namespace is read at the next sweep")
        (2..12).forEach { f.sweep(it.toLong(), capped) }
        assertEquals(9, f.incidents.items.size)
        assertEquals(9, f.notifier.sent.size)
    }

    @Test
    fun `a released failure that Slack refuses is told again, and only once it went`() {
        f.factory.workflows += f.factory.workflow("wf-1", "failed")
        f.incidents.save(historyItem("wf-1"))
        f.watches.save(f.watch())
        f.notifier.accept = false

        val refused = f.sweep(0)
        assertEquals(SweepStatus.STALLED, refused.sweep.status)
        assertEquals(IncidentStatus.FAILED, f.item(wf1).status, "released: it is the message that is pending, not the release")
        assertNull(f.item(wf1).attributes[RunState.NOTIFIED])

        f.notifier.accept = true
        f.sweep(1)
        f.sweep(2)
        assertEquals(1, f.notifier.sent.size)
        assertEquals("failed", f.item(wf1).attributes[RunState.NOTIFIED])
    }

    @Test
    fun `a Factory execution is never baselined by the policy, a GitHub Actions run still is`() {
        val policy = io.whozoss.durable.pipeline.RunTriagePolicy(f.incidents)
        val watch = f.watch(baseline = true)
        fun candidate(kind: io.whozoss.durable.domain.SourceKind) = io.whozoss.durable.pipeline.Candidate(
            fingerprint = "fp-$kind", sourceId = "s", sourceKind = kind, title = "t", count = 1, firstSeen = f.start, lastSeen = f.start,
            attributes = mapOf(RunState.STATE to "FAILURE"),
        )
        val gated = policy.gate(
            listOf(candidate(io.whozoss.durable.domain.SourceKind.FACTORY_RUNS), candidate(io.whozoss.durable.domain.SourceKind.GITHUB_ACTIONS)),
            watch, io.whozoss.durable.judge.JudgeScope("s"),
        )

        assertFalse(gated[0].baseline)
        assertTrue(gated[1].baseline)
    }
}

/** Reads the waits stored on an item, for the assertions above. */
private object FactoryRunStateWaits {
    fun of(item: io.whozoss.durable.domain.WorkItem) = io.whozoss.durable.pipeline.FactoryRunState.waitsOf(item.attributes)
}
