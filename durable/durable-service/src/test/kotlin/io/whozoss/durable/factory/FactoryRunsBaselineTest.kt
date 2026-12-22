package io.whozoss.durable.factory

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.FactoryScope
import io.whozoss.durable.domain.FailureResponse
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SweepPhase
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.pipeline.DiagnosisPhase
import io.whozoss.durable.pipeline.FailureDiagnosisState
import io.whozoss.durable.pipeline.RunState
import io.whozoss.durable.support.DiagnosisFixture
import io.whozoss.durable.support.FactoryRunsFixture
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The explicit baseline of a watch of Factory executions (`rules.baseline` = true, off by default), end to end on the real sweep engine: the FAILED
 * executions a namespace lists at its first SUCCESSFUL read are recorded as silent history in that same sweep, outside the operational caps; everything else
 * (running, waiting, a failure that appears afterwards) is treated normally, and history never comes back.
 */
class FactoryRunsBaselineTest {
    private val f = FactoryRunsFixture()
    private val owner = "alice@example.com"
    private val a = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val b = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val c = "cccccccc-cccc-cccc-cccc-cccccccccccc"

    private fun at(minutes: Long): Instant = f.start.plusSeconds(minutes * 60)

    private fun wf(id: String, ns: String = "ns") = "factory-workflow:$ns:$id"

    private fun cursor() = f.watches.findById(FactoryRunsFixture.WATCH_ID)!!.sources.single().cursor

    /** Namespaces already read, persisted as `last|seen`. */
    private fun seenOf(raw: String? = cursor()): List<String> =
        raw?.substringAfter('|').orEmpty().split(',').filter { it.isNotBlank() }

    private fun statuses() = f.incidents.items.values.groupingBy { it.status }.eachCount()

    /** A watch of every workstream of [namespaces] the owner may read, with the baseline. */
    private fun allScope(vararg namespaces: String, baseline: Boolean = true) {
        f.access.allowed = mapOf(owner to namespaces.toSet())
        namespaces.forEach { ns -> f.factory.workstreams += FactoryWorkstream("w-${ns.take(1)}", "W-${ns.take(1)}", "active", ns) }
        f.watches.save(f.watch(baseline = baseline).let { it.copy(actions = it.actions.copy(factoryScope = FactoryScope.ALL)) })
    }

    private fun fail(ns: String, id: String) {
        f.factory.workflowsByNamespace.getOrPut(ns) { mutableListOf() } += f.factory.workflow(id, "failed")
    }

    // ---------------------------------------------------------------------------------------------
    // The snapshot
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `the failures listed at the first read are silent history, kept for good, and what happens afterwards is treated`() {
        f.factory.runs += f.factory.run("run-old", "failed", fragments = listOf(FactoryFragment("run-old__f1", "implement", "failed")))
        f.factory.workflows += f.factory.workflow("wf-old", "failed")
        f.factory.workflows += f.factory.workflow("wf-done", "completed")
        f.factory.workflows += f.factory.workflow("wf-run", "running")
        f.watches.save(f.watch(baseline = true))

        val first = f.sweep(0)

        assertEquals(SweepStatus.COMPLETED, first.sweep.status)
        assertEquals(IncidentStatus.BASELINE, f.item("factory-run:ns:run-old").status)
        assertEquals(IncidentStatus.BASELINE, f.item(wf("wf-old")).status)
        assertEquals(2, f.incidents.items.size, "a completed one and a running one nobody waits on need no item")
        assertEquals("", f.item(wf("wf-old")).attributes[RunState.EVENT])
        assertTrue(f.notifier.sent.isEmpty(), "history is never told")
        assertTrue(f.factory.calls.all { it.first in setOf("listRuns", "listWorkflows") }, "no detail read for history: ${f.factory.calls}")
        assertTrue("recorded as history" in first.sweep.phase(SweepPhase.GATHER).note!!, first.sweep.phase(SweepPhase.GATHER).note)
        assertEquals(listOf("ns"), seenOf(), "the namespace is remembered after its snapshot is checkpointed")
        f.assertOnlyReadsAndSlack()

        // Later sweeps and a restart: history is never read again, never told, and the namespace is never baselined twice.
        f.sweep(1)
        assertEquals("|ns", cursor(), "the namespace is never baselined twice")
        f.sweep(2, f.serviceFor(f.properties))
        f.sweep(3, f.serviceFor(f.properties))
        assertTrue(f.notifier.sent.isEmpty())
        assertEquals(mapOf(IncidentStatus.BASELINE to 2), statuses())

        // A failure that appears AFTER the first read is a new failure: told, never hidden.
        f.factory.workflows += f.factory.workflow("wf-new", "failed")
        f.factory.attempts["wf-new"] = listOf(f.factory.attempt("a1", "build", "failed", failure = "BUILD_FAILED"))
        f.sweep(4, f.serviceFor(f.properties))
        assertEquals(IncidentStatus.FAILED, f.item(wf("wf-new")).status)
        assertEquals(1, f.notifier.sent.size)
        assertTrue("wf-new" in f.notifier.sent.single().second)

        // The execution that was running at the first read fails: told too. And what was history stays history even when Factory changes its mind.
        f.factory.workflows[2] = f.factory.workflow("wf-run", "failed")
        f.factory.workflows[0] = f.factory.workflow("wf-old", "running")
        f.sweep(5)
        f.factory.workflows[0] = f.factory.workflow("wf-old", "failed")
        f.sweep(6)

        assertEquals(IncidentStatus.FAILED, f.item(wf("wf-run")).status)
        assertEquals(2, f.notifier.sent.size)
        assertEquals(IncidentStatus.BASELINE, f.item(wf("wf-old")).status)
        assertEquals(IncidentStatus.BASELINE, f.item("factory-run:ns:run-old").status)
        f.assertOnlyReadsAndSlack()
    }

    @Test
    fun `an execution waiting at the first read is followed and alerted, and when it fails later it is alerted again`() {
        f.factory.workflows += f.factory.workflow("wf-old", "failed")
        f.factory.workflows += f.factory.workflow("wf-wait", "waiting_human")
        f.factory.attempts["wf-wait"] = listOf(f.factory.attempt("a1", "review", since = at(-20)))
        f.factory.questions["wf-wait"] = listOf(f.factory.question("q-1", "review", "a1"))
        f.watches.save(f.watch(baseline = true))

        f.sweep(0)

        assertEquals(IncidentStatus.BASELINE, f.item(wf("wf-old")).status)
        assertEquals(IncidentStatus.BLOCKED, f.item(wf("wf-wait")).status)
        assertEquals(1, f.notifier.sent.size, "the human wait is told as usual, the history is not")
        assertTrue("wf-wait" in f.notifier.sent.single().second && "wf-old" !in f.notifier.sent.single().second)

        f.factory.workflows[1] = f.factory.workflow("wf-wait", "failed")
        f.sweep(1)

        assertEquals(IncidentStatus.FAILED, f.item(wf("wf-wait")).status)
        assertEquals("failed", f.item(wf("wf-wait")).attributes[RunState.NOTIFIED])
        assertEquals(2, f.notifier.sent.size)
        assertEquals(IncidentStatus.BASELINE, f.item(wf("wf-old")).status)
    }

    @Test
    fun `the snapshot is whole whatever the caps - history bypasses them, and later failures are still capped`() {
        (1..5).forEach { n -> f.factory.workflows += f.factory.workflow("old-$n", "failed") }
        f.watches.save(f.watch(baseline = true))
        val tight = f.serviceFor(DurableProperties(factory = DurableProperties.Factory(maxRuns = 2, maxDetailReads = 2, maxFollowUps = 2)))

        val first = f.sweep(0, tight)

        assertEquals(mapOf(IncidentStatus.BASELINE to 5), statuses(), "all five, in ONE sweep, with a cap of 2")
        assertEquals(0, first.sweep.counts.truncatedSources, "the snapshot itself is not a truncation")
        assertTrue(f.notifier.sent.isEmpty() && f.factory.called("attempts").isEmpty())

        // Three new failures: the operational cap (2 per sweep) still applies to them, none is baselined.
        (1..3).forEach { n -> f.factory.workflows += f.factory.workflow("new-$n", "failed") }
        val second = f.sweep(1, tight)
        assertEquals(1, second.sweep.counts.truncatedSources)
        assertEquals(2, f.notifier.sent.size)
        f.sweep(2, tight)
        f.sweep(3, tight)

        assertEquals(3, f.notifier.sent.size)
        assertEquals(5, f.incidents.items.values.count { it.status == IncidentStatus.BASELINE })
        assertEquals(3, f.incidents.items.values.count { it.status == IncidentStatus.FAILED })
    }

    @Test
    fun `a list Factory or the bound cut is said, the baseline covers what was returned, and a failure listed later is treated`() {
        f.factory.workflows += f.factory.workflow("wf-old", "failed")
        f.factory.workflowsCut = true
        f.watches.save(f.watch(baseline = true))

        val first = f.sweep(0)

        assertEquals(1, first.sweep.counts.truncatedSources)
        val note = first.sweep.phase(SweepPhase.GATHER).note!!
        assertTrue("baseline: Factory or the read bound cut the list(s)" in note && "covers only the 1 failed" in note && "not a date guarantee" in note, note)
        assertEquals(IncidentStatus.BASELINE, f.item(wf("wf-old")).status)

        f.factory.workflows += f.factory.workflow("wf-late", "failed")
        f.factory.workflowsCut = false
        f.sweep(1)
        assertEquals(IncidentStatus.FAILED, f.item(wf("wf-late")).status)
        assertEquals(1, f.notifier.sent.size)
    }

    // ---------------------------------------------------------------------------------------------
    // When the baseline is taken, and when it never is
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a read that fails initialises nothing, the next sweep is the first read`() {
        f.factory.workflows += f.factory.workflow("wf-old", "failed")
        f.factory.failing["listWorkflows"] = FactoryReadException("Factory 503 on the list of workflows")
        f.watches.save(f.watch(baseline = true))

        val failed = f.sweep(0)

        assertEquals(SweepStatus.FAILED, failed.sweep.status)
        assertTrue(f.incidents.items.isEmpty() && f.notifier.sent.isEmpty())
        assertNull(cursor(), "nothing was remembered")

        f.factory.failing.clear()
        f.sweep(1)
        assertEquals(IncidentStatus.BASELINE, f.item(wf("wf-old")).status)
        assertTrue(f.notifier.sent.isEmpty())
        assertEquals(listOf("ns"), seenOf())
        f.sweep(2)
        assertEquals("|ns", cursor())
        assertTrue(f.notifier.sent.isEmpty())
    }

    @Test
    fun `turning the baseline on later never baselines what the watch already read`() {
        f.factory.workflows += f.factory.workflow("wf-1", "failed")
        f.watches.save(f.watch(baseline = false))
        f.sweep(0)
        assertEquals(1, f.notifier.sent.size)

        f.watches.save(f.watches.findById(FactoryRunsFixture.WATCH_ID)!!.let { it.copy(rules = it.rules.copy(baseline = true)) })
        f.factory.workflows += f.factory.workflow("wf-2", "failed")
        f.sweep(1)
        f.sweep(2, f.serviceFor(f.properties))

        assertEquals(IncidentStatus.FAILED, f.item(wf("wf-1")).status)
        assertEquals(IncidentStatus.FAILED, f.item(wf("wf-2")).status)
        assertEquals(2, f.notifier.sent.size, "the failure that appeared after is told, not hidden")
        assertTrue(f.incidents.items.values.none { it.status == IncidentStatus.BASELINE })
    }

    @Test
    fun `a watch stored before the cursor was kept, already swept, is never baselined`() {
        f.factory.workflows += f.factory.workflow("wf-1", "failed")
        f.watches.save(f.watch(baseline = true).copy(lastSweepAt = at(-30)))

        f.sweep(0)

        assertEquals(IncidentStatus.FAILED, f.item(wf("wf-1")).status)
        assertEquals(1, f.notifier.sent.size)
    }

    @Test
    fun `by default there is no baseline, every failure the watch finds is treated`() {
        f.factory.workflows += f.factory.workflow("wf-old", "failed")
        f.watches.save(f.watch())

        f.sweep(0)

        assertEquals(IncidentStatus.FAILED, f.item(wf("wf-old")).status)
        assertEquals(1, f.notifier.sent.size)
        assertEquals("|ns", cursor(), "the read is remembered even without a baseline")
    }

    // ---------------------------------------------------------------------------------------------
    // Several namespaces
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `namespaces left out by the bound are baselined at their own first read, in turn, with nothing hidden in between`() {
        allScope(a, b, c)
        listOf(a, b, c).forEach { ns -> (1..3).forEach { n -> fail(ns, "old-${ns.take(1)}$n") } }
        // A smallest bound of 2: two of the three namespaces are read per sweep, the third at the next one.
        val tight = f.serviceFor(DurableProperties(factory = DurableProperties.Factory(maxRuns = 2, maxDetailReads = 2, maxFollowUps = 2)))

        f.sweep(0, tight)
        assertEquals(6, f.incidents.items.values.count { it.status == IncidentStatus.BASELINE })
        // A failure that appears in a namespace already read, while the third is still waiting for its turn: told.
        fail(a, "new-a")
        f.sweep(1, tight)

        assertEquals(9, f.incidents.items.values.count { it.status == IncidentStatus.BASELINE }, "the third namespace is baselined at its first read")
        assertEquals(IncidentStatus.FAILED, f.item(wf("new-a", a)).status)
        assertEquals(1, f.notifier.sent.size)
        (2..8).forEach { f.sweep(it.toLong(), tight) }
        assertEquals(1, f.notifier.sent.size)
        assertEquals(9, f.incidents.items.values.count { it.status == IncidentStatus.BASELINE })
        f.assertOnlyReadsAndSlack()
    }

    @Test
    fun `a workstream that joins later is baselined at its first read while the others keep treating their new failures`() {
        allScope(a)
        fail(a, "wf-a1")
        f.sweep(0)
        assertEquals(IncidentStatus.BASELINE, f.item(wf("wf-a1", a)).status)

        f.access.allowed = mapOf(owner to setOf(a, b))
        f.factory.workstreams += FactoryWorkstream("w-b", "W-b", "active", b)
        fail(b, "wf-b1")
        fail(a, "wf-a2")
        f.sweep(1)

        assertEquals(IncidentStatus.BASELINE, f.item(wf("wf-b1", b)).status, "the new workstream is history at its first read")
        assertEquals(IncidentStatus.FAILED, f.item(wf("wf-a2", a)).status)
        assertEquals(1, f.notifier.sent.size)
    }

    @Test
    fun `a namespace that cannot be read is not baselined, it is at its first successful read`() {
        allScope(a, b)
        fail(a, "wf-a1")
        fail(b, "wf-b1")
        f.factory.failingNamespaces += b

        val first = f.sweep(0)

        assertEquals(SweepStatus.COMPLETED, first.sweep.status)
        assertEquals(IncidentStatus.BASELINE, f.item(wf("wf-a1", a)).status)
        assertTrue(f.incidents.items.values.none { "wf-b1" in it.fingerprint })
        assertEquals(listOf(a), seenOf(), "only the namespace actually read is remembered, b is not")
        assertTrue(b !in seenOf())

        fail(a, "wf-a2")
        f.sweep(1)
        assertEquals(1, f.notifier.sent.size, "the failure that appeared in the readable namespace is told")

        f.factory.failingNamespaces.clear()
        f.sweep(2)
        assertEquals(IncidentStatus.BASELINE, f.item(wf("wf-b1", b)).status)
        assertEquals(1, f.notifier.sent.size)
    }

    // ---------------------------------------------------------------------------------------------
    // A sweep that dies after the cursor was saved and before GATHER is marked done
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a sweep that dies after the cursor was saved, before GATHER is done, never turns its snapshot into alerts, analyses or tickets, resumed in its slot or at the next one`() {
        listOf(FailureResponse.DIAGNOSE, FailureResponse.DIAGNOSE_AND_TICKET).forEach { response ->
            listOf(0L, 1L).forEach { resumeAt ->
                val label = "$response, resumed at minute $resumeAt"
                val g = DiagnosisFixture()
                g.fail("old-1")
                g.fail("old-2")
                g.watches.save(g.watch(response = response, project = if (response == FailureResponse.DIAGNOSE) null else "OPS", baseline = true))
                g.faulty.failOnGatherDone = true

                // The service dies: GATHER saved its checkpoint and moved the cursor, the phase is not marked done, TRIAGE never ran.
                val crashed = g.sweep(0)
                assertEquals(SweepStatus.FAILED, crashed.sweep.status, label)
                assertTrue(g.incidents.items.isEmpty(), "$label: nothing was triaged")
                val stored = g.watches.findById(DiagnosisFixture.WATCH_ID)!!
                assertNull(stored.lastSweepAt, "$label: a sweep that did not complete sets no lastSweepAt")
                assertEquals(listOf("ns"), seenOf(stored.sources.single().cursor), "$label: candidates were checkpointed before the cursor moved")

                // This failure did NOT belong to the snapshot. Recovery must not collect again and silently add it to history.
                g.fail("new-1")
                val readsBeforeResume = g.factory.calls.toList()
                val recovered = g.sweep(resumeAt, g.serviceFor(g.properties))
                assertEquals(crashed.sweep.id, recovered.sweep.id, "$label: even the next slot resumes the unfinished baseline")
                assertEquals(SweepStatus.COMPLETED, recovered.sweep.status, label)
                assertEquals(readsBeforeResume, g.factory.calls, "$label: recovery must not reread Factory")

                assertEquals(IncidentStatus.BASELINE, g.item("old-1").status, label)
                assertEquals(IncidentStatus.BASELINE, g.item("old-2").status, label)
                assertEquals(2, g.incidents.items.size, label)
                assertEquals(0, g.notifier.attempts, "$label: Slack was not even asked")
                assertTrue(g.journal.isEmpty(), "$label: ${g.journal}")
                assertTrue(g.agentOs.cases.isEmpty() && g.agentOs.openCalls.isEmpty() && g.agentOs.postAttempts.isEmpty(), "$label: no AgentOS case")
                assertTrue(g.jira.finds.isEmpty() && g.jira.creates.isEmpty() && g.jira.issues.isEmpty(), "$label: no Jira")
                assertTrue(g.factory.called("attempts").isEmpty() && g.factory.called("evidence").isEmpty(), "$label: no detail read")
                assertEquals("|ns", g.watches.findById(DiagnosisFixture.WATCH_ID)!!.sources.single().cursor, label)

                // The next fresh read treats the failure that appeared DURING the interruption.
                g.sweep(resumeAt + 1)
                assertEquals(1, g.agentOs.cases.size, label)
                assertEquals(DiagnosisPhase.ANALYSING, g.state("new-1").phase, label)
                assertEquals(IncidentStatus.BASELINE, g.item("old-1").status, label)
                assertEquals(IncidentStatus.BASELINE, g.item("old-2").status, label)
                g.assertNoFactoryWrite()
            }
        }
    }

    @Test
    fun `replaying interrupted TRIAGE reuses historical items without duplicating them`() {
        val g = DiagnosisFixture()
        g.fail("old-1")
        g.fail("old-2")
        g.watches.save(g.watch(baseline = true))
        g.faulty.failOnTriageDone = true

        val crashed = g.sweep(0)
        assertEquals(SweepStatus.FAILED, crashed.sweep.status)
        val ids = g.incidents.items.keys.toSet()
        assertEquals(2, ids.size)
        g.fail("new-1")

        val recovered = g.sweep(1, g.serviceFor(g.properties))
        assertEquals(crashed.sweep.id, recovered.sweep.id)
        assertEquals(SweepStatus.COMPLETED, recovered.sweep.status)
        assertEquals(ids, g.incidents.items.keys.toSet())
        assertTrue(g.incidents.items.values.all { it.status == IncidentStatus.BASELINE })
        assertTrue(g.journal.isEmpty())

        g.sweep(2)
        assertEquals(1, g.agentOs.cases.size)
        assertEquals(DiagnosisPhase.ANALYSING, g.state("new-1").phase)
        assertEquals(IncidentStatus.BASELINE, g.item("old-1").status)
        g.assertNoFactoryWrite()
    }

    // ---------------------------------------------------------------------------------------------
    // No Slack, AgentOS case or Jira ticket for history, with the failure analysis on
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `with DIAGNOSE or DIAGNOSE_AND_TICKET history costs no Slack, no AgentOS case and no Jira ticket, at the first sweep and later, and a later failure is analysed`() {
        listOf(FailureResponse.DIAGNOSE, FailureResponse.DIAGNOSE_AND_TICKET).forEach { response ->
            val g = DiagnosisFixture()
            g.fail("old-1")
            g.fail("old-2")
            g.factory.workflows += g.factory.workflow("run-1", "running")
            g.watches.save(g.watch(response = response, project = if (response == FailureResponse.DIAGNOSE) null else "OPS", baseline = true))

            (0L..3L).forEach { g.sweep(it) }
            g.sweep(4, g.serviceFor(g.properties))

            assertEquals(IncidentStatus.BASELINE, g.item("old-1").status, "$response")
            assertEquals(IncidentStatus.BASELINE, g.item("old-2").status, "$response")
            assertEquals(0, g.notifier.attempts, "$response: Slack was not even asked")
            assertTrue(g.journal.isEmpty(), "$response: ${g.journal}")
            assertTrue(g.agentOs.cases.isEmpty() && g.agentOs.openCalls.isEmpty() && g.agentOs.postAttempts.isEmpty(), "$response: no AgentOS case")
            assertTrue(g.jira.finds.isEmpty() && g.jira.creates.isEmpty() && g.jira.issues.isEmpty(), "$response: no Jira")
            assertTrue(g.factory.called("attempts").isEmpty() && g.factory.called("evidence").isEmpty() && g.factory.called("blockers").isEmpty(), "$response: no detail read")

            // The execution that was running fails: analysed. A failure that appears afterwards too. The history stays untouched.
            g.factory.workflows[2] = g.factory.workflow("run-1", "failed")
            g.factory.attempts["run-1"] = listOf(g.factory.attempt("a-run-1", "build", "failed", failure = "BUILD_FAILED"))
            g.withEvidence("run-1", "build exited with 1")
            g.sweep(5)
            assertEquals(1, g.agentOs.cases.size, response.name)
            assertEquals(DiagnosisPhase.ANALYSING, g.state("run-1").phase, response.name)

            g.fail("new-1")
            g.sweep(6)
            assertEquals(2, g.agentOs.cases.size, response.name)
            assertNotNull(FailureDiagnosisState.of(g.item("new-1").attributes))
            assertNull(FailureDiagnosisState.of(g.item("old-1").attributes), "$response: history is never analysed")
            assertNull(FailureDiagnosisState.of(g.item("old-2").attributes), "$response: history is never analysed")

            g.agentOs.respond(g.caseOf("run-1"), g.answer("TECHNICAL"))
            g.sweep(7)
            assertEquals(if (response == FailureResponse.DIAGNOSE_AND_TICKET) 1 else 0, g.jira.creates.size, response.name)
            assertEquals(1, g.notifier.sent.size, response.name)
            assertEquals(IncidentStatus.BASELINE, g.item("old-1").status, response.name)
            g.assertNoFactoryWrite()
        }
    }
}
