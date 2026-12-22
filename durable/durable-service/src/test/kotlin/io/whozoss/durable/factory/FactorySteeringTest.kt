package io.whozoss.durable.factory

import io.whozoss.durable.domain.FactoryScope
import io.whozoss.durable.domain.FailureAnalysis
import io.whozoss.durable.domain.FailureResponse
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchRules
import io.whozoss.durable.domain.WatchSchedule
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.pipeline.ForbiddenException
import io.whozoss.durable.pipeline.SteeringWatchRequest
import io.whozoss.durable.support.SteeringFixture
import io.whozoss.durable.support.SteeringFixture.Companion.DEST
import io.whozoss.durable.support.SteeringFixture.Companion.NS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The steering contract of the Factory executions kind. The Factory is the configured one: no URL is ever asked. By default a new watch reads every Factory
 * workstream its OWNER may read (decided by the server, namespace by namespace), with an optional filter on ONE workstream; the namespace of the watch only
 * hosts its schedule. A watch stored before scopes existed keeps reading its one namespace.
 */
class FactorySteeringTest {
    private val f = SteeringFixture()

    /** A workstream the owner (alice) may read: DEST is in her catalogue. */
    private val allowedWs = FactoryWorkstream("payments", "Payments", "active", DEST)

    /** A workstream of the same Factory tenant that she may NOT read. */
    private val otherNs = "22222222-2222-2222-2222-222222222222"
    private val deniedWs = FactoryWorkstream("billing", "Billing", "active", otherNs)

    /** No URL, no destination: what the cockpit and an agent send by default. */
    private fun request() =
        SteeringWatchRequest(name = "Factory", namespaceId = NS, url = "", kind = SourceKind.FACTORY_RUNS, slackChannel = "#factory")

    private fun registry(vararg ws: FactoryWorkstream) {
        f.factorySupervision.workstreams += ws
    }

    @Test
    fun `no URL and no destination - the default reads every workstream the owner may read, the host namespace is not what is read`() {
        registry(allowedWs, deniedWs)

        val proposal = f.service.proposeWatch("alice", request())

        assertTrue(proposal.ready, proposal.missing.toString())
        assertFalse(proposal.persisted)
        assertEquals(SourceKind.FACTORY_RUNS, proposal.resolved.kind)
        assertEquals(WatchMode.ALERT, proposal.resolved.mode)
        assertEquals(FactoryScope.ALL, proposal.resolved.factoryScope)
        assertNull(proposal.resolved.factoryWorkstream)
        assertNull(proposal.resolved.destinationNamespaceId)
        assertEquals(10, proposal.resolved.sources.single().config["waitDelayMinutes"])
        assertTrue(proposal.warnings.any { "every Factory workstream you may read" in it && "authorizes nobody" in it }, proposal.warnings.toString())
        assertTrue(proposal.warnings.any { "only hosts the schedule" in it && "does not limit which Factory workstreams" in it }, proposal.warnings.toString())
        // Authorization is checked per namespace, as the owner; only the registry was read, no run or workflow of any namespace.
        assertEquals(listOf("listWorkstreams" to ""), f.factorySupervision.calls)
        assertTrue(f.access.checks.containsAll(listOf(DEST to "alice", otherNs to "alice")))
        assertTrue(f.watches.items.isEmpty() && f.scheduler.calls.isEmpty() && f.factory.starts.isEmpty())
    }

    @Test
    fun `the baseline of a Factory executions watch is an explicit opt-in - off by default, honoured when true, said in the preview, and nothing is stored by a proposal`() {
        val asked = f.service.proposeWatch("alice", request().copy(baseline = true))
        val default = f.service.proposeWatch("alice", request())
        val off = f.service.proposeWatch("alice", request().copy(baseline = false))

        assertTrue(asked.resolved.baseline)
        assertFalse(default.resolved.baseline)
        assertFalse(off.resolved.baseline)
        assertTrue(asked.warnings.any { "Baseline is ON" in it && "never alerted, analysed nor ticketed" in it && "not a date guarantee" in it }, asked.warnings.toString())
        assertTrue(default.warnings.any { "Baseline is off" in it && "every FAILED execution" in it }, default.warnings.toString())
        assertTrue(default.warnings.none { "baseline is off:" in it }, "the generic warning of other kinds is not repeated")
        assertTrue(f.watches.items.isEmpty())

        assertEquals(true, f.watches.findById(f.service.createWatch("alice", request().copy(baseline = true)).id)!!.rules.baseline)
        assertEquals(false, f.watches.findById(f.service.createWatch("alice", request()).id)!!.rules.baseline)
        assertEquals(false, f.watches.findById(f.service.createWatch("alice", request().copy(baseline = false)).id)!!.rules.baseline)
    }

    @Test
    fun `the legacy word factory is still accepted and means the same default, an address never is`() {
        val proposal = f.service.proposeWatch("alice", request().copy(url = "factory", kind = null))
        assertEquals(FactoryScope.ALL, proposal.resolved.factoryScope)

        assertFailsWith<IllegalArgumentException> { f.service.inspectSource("alice", NS, "https://evil.example/api/factory/runs", SourceKind.FACTORY_RUNS) }
        assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", request().copy(url = "https://evil.example/api/factory/runs")) }
        // Inspecting a Factory watch needs no text and reads nothing.
        f.factorySupervision.calls.clear()
        val inspected = f.service.inspectSource("alice", NS, "", SourceKind.FACTORY_RUNS)
        assertEquals(SourceKind.FACTORY_RUNS, inspected.origin.kind)
        assertTrue(f.factorySupervision.calls.isEmpty(), "inspecting reads nothing: what is read is decided per watch, by its scope")
    }

    @Test
    fun `the optional workstream filter restricts the watch to ONE workstream, found by id, name or namespace id, and only its namespace is read`() {
        registry(allowedWs, deniedWs)
        listOf("payments", "PAYMENTS", "Payments", DEST).forEach { filter ->
            f.factorySupervision.calls.clear()
            val proposal = f.service.proposeWatch("alice", request().copy(factoryWorkstream = filter))
            assertEquals(FactoryScope.WORKSTREAM, proposal.resolved.factoryScope, filter)
            assertEquals(filter, proposal.resolved.factoryWorkstream)
            // The workstream is resolved, then a real read of both lists of ITS namespace only.
            assertEquals(listOf("listWorkstreams" to "", "listRuns" to DEST, "listWorkflows" to DEST), f.factorySupervision.calls, filter)
        }
    }

    @Test
    fun `a filter the owner may not read, that matches nothing, or that is ambiguous is refused, and nothing of it is read`() {
        registry(allowedWs, deniedWs, FactoryWorkstream("b-1", "Twin", "active", DEST.replace('0', '1')), FactoryWorkstream("b-2", "twin", "active", DEST.replace('0', '3')))

        assertFailsWith<ForbiddenException> { f.service.proposeWatch("alice", request().copy(factoryWorkstream = "billing")) }
        assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", request().copy(factoryWorkstream = "nope")) }
        val ambiguous = assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", request().copy(factoryWorkstream = "Twin")) }
        assertTrue("Several Factory workstreams match" in ambiguous.message!!, ambiguous.message)
        // The Factory credential lists the whole tenant: it authorizes nobody, so not even the allowed namespace of another workstream was read.
        assertTrue(f.factorySupervision.called("listRuns").isEmpty() && f.factorySupervision.called("listWorkflows").isEmpty())
        assertTrue(f.watches.items.isEmpty())
    }

    @Test
    fun `a watch whose owner may read none of the workstreams is refused (fail closed), while an empty Factory is allowed`() {
        registry(deniedWs)
        assertFailsWith<ForbiddenException> { f.service.proposeWatch("alice", request()) }
        assertTrue(f.watches.items.isEmpty())

        // Nothing listed yet: nothing is watched, and the sweep will say so, but the watch is allowed.
        val empty = SteeringFixture()
        assertTrue(empty.service.proposeWatch("alice", request()).ready)
    }

    @Test
    fun `a destination namespace is not a Factory executions notion - it is refused, the filter is what narrows the watch`() {
        val refused = assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", request().copy(destinationNamespaceId = DEST)) }
        assertTrue("destinationNamespaceId is not used for Factory executions" in refused.message!! && "factoryWorkstream" in refused.message!!, refused.message)
        assertFailsWith<IllegalArgumentException> { f.service.createWatch("alice", request().copy(destinationNamespaceId = DEST)) }
        // And a workstream filter is for Factory executions only.
        val jira = assertFailsWith<IllegalArgumentException> {
            f.service.proposeWatch("alice", f.request().copy(factoryWorkstream = "payments"))
        }
        assertTrue("only for Factory executions" in jira.message!!, jira.message)
        assertTrue(f.factorySupervision.calls.isEmpty() && f.watches.items.isEmpty())
    }

    @Test
    fun `the namespace that hosts the watch is still checked against the owner catalogue`() {
        assertFailsWith<ForbiddenException> { f.service.proposeWatch("alice", request().copy(namespaceId = "ns-bob")) }
        assertFailsWith<ForbiddenException> { f.service.proposeWatch("bob", request()) }
        assertTrue(f.factorySupervision.calls.isEmpty(), f.factorySupervision.calls.toString())
    }

    @Test
    fun `the delay option is 5, 10 or 15 and anything else, or any other option, is refused`() {
        listOf(5, 10, 15, "15").forEach {
            val config = f.service.proposeWatch("alice", request().copy(options = mapOf("waitDelayMinutes" to it))).resolved.sources.single().config
            assertEquals(it.toString(), config["waitDelayMinutes"].toString())
        }
        listOf<Any>(0, 7, 20, "soon").forEach { bad ->
            assertFailsWith<IllegalArgumentException>("$bad") { f.service.proposeWatch("alice", request().copy(options = mapOf("waitDelayMinutes" to bad))) }
        }
        val unknown = assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", request().copy(options = mapOf("retry" to true))) }
        assertTrue("Unknown option(s) for Factory executions" in unknown.message!!, unknown.message)
        assertTrue(f.watches.items.isEmpty())
    }

    @Test
    fun `TICKET and FIX are refused with the reason before anything is read, never downgraded`() {
        listOf(WatchMode.TICKET, WatchMode.FIX).forEach { mode ->
            val refused = assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", request().copy(mode = mode)) }
            assertTrue("only ALERT" in refused.message!! && "answers or cancels" in refused.message!!, refused.message)
            assertFailsWith<IllegalArgumentException> { f.service.createWatch("alice", request().copy(mode = mode)) }
        }
        assertTrue(f.factorySupervision.calls.isEmpty() && f.watches.items.isEmpty())
    }

    @Test
    fun `create, start and a manual sweep read only the workstreams the owner may read, tag each item with its namespace and workstream, and only tell Slack`() {
        registry(allowedWs, deniedWs)
        f.factorySupervision.workflows += f.factorySupervision.workflow("wf-1", "failed")

        val created = f.service.createWatch("alice", request().copy(baseline = false))
        assertEquals(WatchStatus.PAUSED, created.status)
        assertEquals(FactoryScope.ALL, created.factoryScope)
        assertEquals(WatchStatus.ACTIVE, f.service.startWatch("alice", created.id).status)
        f.factorySupervision.calls.clear()

        val swept = f.service.sweepWatch("alice", created.id)

        assertEquals("COMPLETED", swept.status)
        // Only the namespace the owner may read was listed: the other one of the tenant was never touched.
        assertTrue(f.factorySupervision.calls.all { it.second in setOf("", DEST, "wf-1") }, f.factorySupervision.calls.toString())
        assertTrue(f.factorySupervision.called("listRuns").all { it.second == DEST })
        assertFalse(f.factorySupervision.calls.any { it.second == otherNs })
        val item = f.incidents.items.values.single()
        assertEquals("factory-workflow:$DEST:wf-1", item.fingerprint)
        assertEquals(DEST, item.attributes["namespace"])
        assertEquals("Payments", item.attributes["workstream"])
        assertEquals(1, f.notifier.messages.size)
        assertTrue("wf-1" in f.notifier.messages.single().second && "workstream Payments" in f.notifier.messages.single().second)
        assertTrue(f.factory.starts.isEmpty() && f.tickets.created.isEmpty() && f.jira.calls.isEmpty())
        val allowed = setOf("listWorkstreams", "listRuns", "listWorkflows", "getWorkflow", "getRun", "attempts", "openInteractions", "agentQuestions")
        assertTrue(f.factorySupervision.calls.all { it.first in allowed }, f.factorySupervision.calls.toString())
    }

    @Test
    fun `a revoked access stops the read at the next sweep, it is not remembered from creation`() {
        registry(allowedWs)
        f.factorySupervision.workflows += f.factorySupervision.workflow("wf-1", "failed")
        val id = f.service.createWatch("alice", request().copy(baseline = false)).id
        f.service.startWatch("alice", id)
        assertEquals("COMPLETED", f.service.sweepWatch("alice", id).status)
        val readsBefore = f.factorySupervision.called("listRuns").size

        // The catalogue no longer lists the workstream namespace for alice.
        f.access.allowed = mapOf("alice" to setOf(NS))
        f.clock.now = f.clock.now.plusSeconds(20 * 60)
        val after = f.service.sweepWatch("alice", id)

        assertEquals("FAILED", after.status)
        assertTrue("may read none" in (after.error ?: ""), after.error)
        assertEquals(readsBefore, f.factorySupervision.called("listRuns").size, "nothing was read for the namespace that is no longer allowed")
    }

    @Test
    fun `a watch stored before scopes existed keeps reading its one namespace, with no authorization and no registry read`() {
        f.access.allowed = emptyMap()
        f.factorySupervision.workflows += f.factorySupervision.workflow("wf-1", "failed")
        val now = f.clock.instant()
        val legacy = Watch(
            id = "legacy", name = "Old", namespaceId = NS, owner = "alice",
            origin = WatchOrigin(SourceKind.FACTORY_RUNS, "factory", "Factory executions"),
            sources = listOf(WatchSource(id = FactoryRunsAdapter.SOURCE_ID, kind = SourceKind.FACTORY_RUNS, title = "Factory executions", query = "factory")),
            schedule = WatchSchedule(everyMinutes = 15), rules = WatchRules(baseline = false),
            // No factoryScope: the shape of every watch stored before it existed.
            actions = WatchActions(slackChannel = "#factory", factoryNamespaceId = DEST),
            status = WatchStatus.ACTIVE, createdAt = now, updatedAt = now,
        )
        assertNull(legacy.actions.factoryScope)
        f.watches.save(legacy)

        val run = f.sweepService.run("legacy", SweepTrigger.MANUAL)

        assertEquals("COMPLETED", run.sweep.status.name)
        assertTrue(f.factorySupervision.called("listWorkstreams").isEmpty(), "a legacy watch never reads the registry")
        assertTrue(f.factorySupervision.called("listRuns").all { it.second == DEST })
        assertEquals("factory-workflow:$DEST:wf-1", f.incidents.items.values.single().fingerprint)
        assertTrue(f.access.checks.isEmpty(), "and asks no authorization, exactly as before")
        // An edit through the service is never widened: it keeps no scope unless the input asks for one.
        val edited = f.watchService.update(
            "legacy",
            io.whozoss.durable.pipeline.WatchInput(
                name = "Old", namespaceId = NS, kind = SourceKind.FACTORY_RUNS,
                actions = WatchActions(slackChannel = "#factory", factoryNamespaceId = DEST),
            ),
        )
        assertNull(edited.actions.factoryScope)
        assertEquals(DEST, edited.actions.factoryNamespaceId)
    }

    @Test
    fun `a watch without an identified owner reads no workstream`() {
        registry(allowedWs)
        val now = f.clock.instant()
        f.watches.save(
            Watch(
                id = "orphan", name = "No owner", namespaceId = NS, owner = null,
                origin = WatchOrigin(SourceKind.FACTORY_RUNS, "factory", "Factory executions"),
                sources = listOf(WatchSource(id = FactoryRunsAdapter.SOURCE_ID, kind = SourceKind.FACTORY_RUNS, title = "Factory executions", query = "factory")),
                schedule = WatchSchedule(everyMinutes = 15), rules = WatchRules(baseline = false),
                actions = WatchActions(slackChannel = "#factory", factoryScope = FactoryScope.ALL),
                status = WatchStatus.ACTIVE, createdAt = now, updatedAt = now,
            ),
        )

        val run = f.sweepService.run("orphan", SweepTrigger.MANUAL)

        assertEquals("FAILED", run.sweep.status.name)
        assertTrue("no identified owner" in run.sweep.error.orEmpty(), run.sweep.error)
        assertTrue(f.factorySupervision.calls.isEmpty())
        assertFailsWith<ForbiddenException> { f.watchService.start("orphan") }
    }

    // ---------------------------------------------------------------------------------------------
    // Failure analysis fields
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a proposal without failureResponse is ALERT_ONLY and carries no agent and no project`() {
        val proposal = f.service.proposeWatch("alice", request())

        assertEquals(FailureResponse.ALERT_ONLY, proposal.resolved.failureAnalysis.response)
        assertTrue(proposal.resolved.failureAnalysis.architectAgent == null && proposal.resolved.failureAnalysis.jiraProjectKey == null)
        assertTrue(proposal.warnings.any { "failureResponse is ALERT_ONLY" in it }, proposal.warnings.toString())
    }

    @Test
    fun `DIAGNOSE lists the missing architect agent, DIAGNOSE_AND_TICKET also the Jira project, and nothing is guessed`() {
        val diagnose = f.service.proposeWatch("alice", request().copy(failureResponse = FailureResponse.DIAGNOSE))
        assertFalse(diagnose.ready)
        assertEquals(setOf("architectAgent"), diagnose.missing.map { it.field }.toSet())

        val ticket = f.service.proposeWatch(
            "alice", request().copy(failureResponse = FailureResponse.DIAGNOSE_AND_TICKET, architectAgent = "Architect"),
        )
        assertFalse(ticket.ready)
        assertEquals(setOf("failureJiraProjectKey"), ticket.missing.map { it.field }.toSet())

        val refused = assertFailsWith<IllegalArgumentException> {
            f.service.createWatch("alice", request().copy(failureResponse = FailureResponse.DIAGNOSE))
        }
        assertTrue("architectAgent" in refused.message!!, refused.message)
        assertTrue(f.watches.items.isEmpty())
    }

    @Test
    fun `a complete DIAGNOSE_AND_TICKET watch is stored with its analysis and the preview says what it will do`() {
        val request = request().copy(failureResponse = FailureResponse.DIAGNOSE_AND_TICKET, architectAgent = " Architect ", failureJiraProjectKey = "OPS")

        val proposal = f.service.proposeWatch("alice", request)
        assertTrue(proposal.ready, proposal.missing.toString())
        assertTrue(
            proposal.warnings.any { "architect agent 'Architect'" in it && "ONLY when the diagnosis is a technical issue" in it && "OPS" in it },
            proposal.warnings.toString(),
        )

        val created = f.service.createWatch("alice", request)
        val stored = f.watches.findById(created.id)!!.actions
        assertEquals(FailureResponse.DIAGNOSE_AND_TICKET, stored.failureAnalysis.response)
        assertEquals("Architect", stored.failureAnalysis.architectAgent)
        assertEquals("OPS", stored.failureAnalysis.jiraProjectKey)
        // Still ALERT: the analysis is the one thing it adds, nothing starts or retries.
        assertEquals(WatchMode.ALERT, stored.mode)
    }

    @Test
    fun `a service default architect satisfies the agent but never the Jira project`() {
        val withDefault = io.whozoss.durable.config.DurableProperties(
            diagnosis = io.whozoss.durable.config.DurableProperties.Diagnosis(defaultArchitectAgent = "Architect"),
        )
        val service = io.whozoss.durable.pipeline.SteeringService(
            f.watchService, f.access, f.incidents, f.sweeps, f.judge, withDefault, sweepService = f.sweepService,
        )

        val diagnose = service.proposeWatch("alice", request().copy(failureResponse = FailureResponse.DIAGNOSE))
        assertTrue(diagnose.ready, diagnose.missing.toString())
        assertTrue(diagnose.warnings.any { "architect agent 'Architect'" in it }, diagnose.warnings.toString())

        val ticket = service.proposeWatch("alice", request().copy(failureResponse = FailureResponse.DIAGNOSE_AND_TICKET))
        assertFalse(ticket.ready)
        assertEquals(setOf("failureJiraProjectKey"), ticket.missing.map { it.field }.toSet())
    }

    @Test
    fun `a stored watch that asks for an analysis without its required fields is refused at start and never scheduled`() {
        val id = f.service.createWatch("alice", request().copy(baseline = false)).id
        val stored = f.watches.findById(id)!!
        f.watches.save(
            stored.copy(actions = stored.actions.copy(failureAnalysis = FailureAnalysis(FailureResponse.DIAGNOSE_AND_TICKET, "Architect"))),
        )

        val refused = assertFailsWith<IllegalArgumentException> { f.service.startWatch("alice", id) }

        assertTrue("failureJiraProjectKey" in refused.message!!, refused.message)
        assertEquals(WatchStatus.PAUSED, f.watches.findById(id)!!.status)
        assertTrue(f.scheduler.calls.isEmpty(), f.scheduler.calls.toString())
    }

    @Test
    fun `the failure response is refused for another kind, and a bad agent name or project is refused`() {
        val jira = assertFailsWith<IllegalArgumentException> {
            f.service.proposeWatch(
                "alice",
                SteeringWatchRequest(
                    name = "x", namespaceId = NS, url = "project = CS AND type = Bug", slackChannel = "#c",
                    failureResponse = FailureResponse.DIAGNOSE, architectAgent = "Architect",
                ),
            )
        }
        assertTrue("only supported for FACTORY_RUNS" in jira.message!!, jira.message)

        listOf("my.agent", "two words", "@Arch").forEach { bad ->
            assertFailsWith<IllegalArgumentException>(bad) {
                f.service.proposeWatch("alice", request().copy(failureResponse = FailureResponse.DIAGNOSE, architectAgent = bad))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            f.service.proposeWatch(
                "alice",
                request().copy(failureResponse = FailureResponse.DIAGNOSE_AND_TICKET, architectAgent = "Architect", failureJiraProjectKey = "ops"),
            )
        }
        assertTrue(f.watches.items.isEmpty())
    }
}
