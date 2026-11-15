package io.whozoss.durable.factory

import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.domain.WatchMode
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
import kotlin.test.assertTrue

/**
 * The steering contract of the Factory executions kind: the word `factory` is detected, the namespace watched is the destination (checked like any
 * namespace, before anything is read), the delay option is validated, TICKET and FIX are refused with the reason, and a manual sweep only reads
 * Factory and tells Slack.
 */
class FactorySteeringTest {
    private val f = SteeringFixture()

    private fun request(url: String = "factory") =
        SteeringWatchRequest(name = "Factory", namespaceId = NS, url = url, slackChannel = "#factory")

    @Test
    fun `the word factory is proposed as a Factory executions watch on the destination namespace, ALERT, with the default delay`() {
        val proposal = f.service.proposeWatch("alice", request().copy(destinationNamespaceId = DEST))

        assertTrue(proposal.ready, proposal.missing.toString())
        assertFalse(proposal.persisted)
        assertEquals(SourceKind.FACTORY_RUNS, proposal.resolved.kind)
        assertEquals(WatchMode.ALERT, proposal.resolved.mode)
        assertEquals(DEST, proposal.resolved.destinationNamespaceId)
        assertEquals(10, proposal.resolved.sources.single().config["waitDelayMinutes"])
        assertTrue(proposal.warnings.any { "never starts, retries, answers, repairs or cancels" in it && "10 minutes" in it && DEST in it }, proposal.warnings.toString())
        // The read went to the namespace watched, and was only a read.
        assertEquals(listOf("listRuns" to DEST, "listWorkflows" to DEST), f.factorySupervision.calls)
        assertTrue(f.watches.items.isEmpty() && f.scheduler.calls.isEmpty() && f.factory.starts.isEmpty())
    }

    @Test
    fun `without a destination the Factory namespace watched is the one of the watch`() {
        f.service.proposeWatch("alice", request().copy(kind = SourceKind.FACTORY_RUNS))

        assertEquals(listOf("listRuns" to NS, "listWorkflows" to NS), f.factorySupervision.calls)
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
            val refused = assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", request().copy(mode = mode, destinationNamespaceId = DEST)) }
            assertTrue("only ALERT" in refused.message!! && "answers or cancels" in refused.message!!, refused.message)
            assertFailsWith<IllegalArgumentException> { f.service.createWatch("alice", request().copy(mode = mode, destinationNamespaceId = DEST)) }
        }
        assertTrue(f.factorySupervision.calls.isEmpty() && f.watches.items.isEmpty())
    }

    @Test
    fun `a namespace outside the catalogue of the owner is refused before any Factory read, and a name that is not an id is refused`() {
        assertFailsWith<ForbiddenException> {
            f.service.proposeWatch("alice", request().copy(destinationNamespaceId = "11111111-1111-1111-1111-111111111111"))
        }
        assertFailsWith<ForbiddenException> { f.service.proposeWatch("bob", request()) }
        assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", request().copy(destinationNamespaceId = "../factory")) }
        assertTrue(f.factorySupervision.calls.isEmpty(), f.factorySupervision.calls.toString())
    }

    @Test
    fun `an address is never accepted, only the word factory`() {
        assertFailsWith<IllegalArgumentException> { f.service.inspectSource("alice", NS, "https://evil.example/api/factory/runs", SourceKind.FACTORY_RUNS) }
        assertTrue(f.factorySupervision.calls.isEmpty())
    }

    @Test
    fun `create, start and a manual sweep only read Factory and tell Slack`() {
        f.factorySupervision.workflows += f.factorySupervision.workflow("wf-1", "failed")

        val created = f.service.createWatch("alice", request().copy(destinationNamespaceId = DEST, baseline = false))
        assertEquals(WatchStatus.PAUSED, created.status)
        assertEquals(SourceKind.FACTORY_RUNS, created.kind)
        assertEquals(WatchStatus.ACTIVE, f.service.startWatch("alice", created.id).status)

        val swept = f.service.sweepWatch("alice", created.id)

        assertEquals(SweepStatus.COMPLETED.name, swept.status)
        assertEquals(1, f.notifier.messages.size)
        assertTrue("wf-1" in f.notifier.messages.single().second && "failed" in f.notifier.messages.single().second)
        assertTrue(f.factory.starts.isEmpty() && f.tickets.created.isEmpty() && f.jira.calls.isEmpty())
        val allowed = setOf("listRuns", "listWorkflows", "getWorkflow", "getRun", "attempts", "openInteractions", "agentQuestions")
        assertTrue(f.factorySupervision.calls.all { it.first in allowed }, f.factorySupervision.calls.toString())
    }

    // ---------------------------------------------------------------------------------------------
    // Failure analysis fields
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a proposal without failureResponse is ALERT_ONLY and carries no agent and no project`() {
        val proposal = f.service.proposeWatch("alice", request().copy(destinationNamespaceId = DEST))

        assertEquals(io.whozoss.durable.domain.FailureResponse.ALERT_ONLY, proposal.resolved.failureAnalysis.response)
        assertTrue(proposal.resolved.failureAnalysis.architectAgent == null && proposal.resolved.failureAnalysis.jiraProjectKey == null)
        assertTrue(proposal.warnings.any { "failureResponse is ALERT_ONLY" in it }, proposal.warnings.toString())
    }

    @Test
    fun `DIAGNOSE lists the missing architect agent, DIAGNOSE_AND_TICKET also the Jira project, and nothing is guessed`() {
        val diagnose = f.service.proposeWatch(
            "alice", request().copy(failureResponse = io.whozoss.durable.domain.FailureResponse.DIAGNOSE),
        )
        assertFalse(diagnose.ready)
        assertEquals(setOf("architectAgent"), diagnose.missing.map { it.field }.toSet())

        val ticket = f.service.proposeWatch(
            "alice",
            request().copy(failureResponse = io.whozoss.durable.domain.FailureResponse.DIAGNOSE_AND_TICKET, architectAgent = "Architect"),
        )
        assertFalse(ticket.ready)
        assertEquals(setOf("failureJiraProjectKey"), ticket.missing.map { it.field }.toSet())

        val refused = assertFailsWith<IllegalArgumentException> {
            f.service.createWatch("alice", request().copy(failureResponse = io.whozoss.durable.domain.FailureResponse.DIAGNOSE))
        }
        assertTrue("architectAgent" in refused.message!!, refused.message)
        assertTrue(f.watches.items.isEmpty())
    }

    @Test
    fun `a complete DIAGNOSE_AND_TICKET watch is stored with its analysis and the preview says what it will do`() {
        val request = request().copy(
            failureResponse = io.whozoss.durable.domain.FailureResponse.DIAGNOSE_AND_TICKET,
            architectAgent = " Architect ",
            failureJiraProjectKey = "OPS",
        )

        val proposal = f.service.proposeWatch("alice", request)
        assertTrue(proposal.ready, proposal.missing.toString())
        assertTrue(
            proposal.warnings.any { "architect agent 'Architect'" in it && "ONLY when the diagnosis is a technical issue" in it && "OPS" in it },
            proposal.warnings.toString(),
        )

        val created = f.service.createWatch("alice", request)
        val stored = f.watches.findById(created.id)!!.actions
        assertEquals(io.whozoss.durable.domain.FailureResponse.DIAGNOSE_AND_TICKET, stored.failureAnalysis.response)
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

        val diagnose = service.proposeWatch("alice", request().copy(failureResponse = io.whozoss.durable.domain.FailureResponse.DIAGNOSE))
        assertTrue(diagnose.ready, diagnose.missing.toString())
        assertTrue(diagnose.warnings.any { "architect agent 'Architect'" in it }, diagnose.warnings.toString())

        val ticket = service.proposeWatch("alice", request().copy(failureResponse = io.whozoss.durable.domain.FailureResponse.DIAGNOSE_AND_TICKET))
        assertFalse(ticket.ready)
        assertEquals(setOf("failureJiraProjectKey"), ticket.missing.map { it.field }.toSet())
    }

    @Test
    fun `a stored watch that asks for an analysis without its required fields is refused at start and never scheduled`() {
        val id = f.service.createWatch("alice", request().copy(destinationNamespaceId = DEST, baseline = false)).id
        val stored = f.watches.findById(id)!!
        f.watches.save(
            stored.copy(
                actions = stored.actions.copy(
                    failureAnalysis = io.whozoss.durable.domain.FailureAnalysis(io.whozoss.durable.domain.FailureResponse.DIAGNOSE_AND_TICKET, "Architect"),
                ),
            ),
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
                    failureResponse = io.whozoss.durable.domain.FailureResponse.DIAGNOSE, architectAgent = "Architect",
                ),
            )
        }
        assertTrue("only supported for FACTORY_RUNS" in jira.message!!, jira.message)

        listOf("my.agent", "two words", "@Arch").forEach { bad ->
            assertFailsWith<IllegalArgumentException>(bad) {
                f.service.proposeWatch(
                    "alice", request().copy(failureResponse = io.whozoss.durable.domain.FailureResponse.DIAGNOSE, architectAgent = bad),
                )
            }
        }
        assertFailsWith<IllegalArgumentException> {
            f.service.proposeWatch(
                "alice",
                request().copy(
                    failureResponse = io.whozoss.durable.domain.FailureResponse.DIAGNOSE_AND_TICKET,
                    architectAgent = "Architect", failureJiraProjectKey = "ops",
                ),
            )
        }
        assertTrue(f.watches.items.isEmpty())
    }
}
