package io.whozoss.durable.github

import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.mockk.mockk
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.pipeline.SteeringWatchRequest
import io.whozoss.durable.pipeline.WatchInput
import io.whozoss.durable.pipeline.WatchService
import io.whozoss.durable.store.LegacyDocuments
import io.whozoss.durable.support.GithubSweepFixture
import io.whozoss.durable.support.SteeringFixture
import io.whozoss.durable.support.SteeringFixture.Companion.DEST
import io.whozoss.durable.support.SteeringFixture.Companion.NS
import io.whozoss.durable.web.WatchController
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The steering contract for the GitHub kinds: inspect_source -> propose_watch -> create_watch -> start_watch work without hand-made JSON,
 * a mode a GitHub kind does not support (TICKET for both, FIX for Actions) is refused at preview, creation, activation and edit with the
 * reason (never downgraded), GitHub issues accept FIX (a Factory run per ready, unassigned issue), the options are validated, and what the
 * cockpit reads about the kinds is exact.
 */
class GithubSteeringTest {
    private val f = SteeringFixture()

    private fun issuesRequest(url: String = "https://github.com/acme/app/issues?q=is%3Aopen+label%3Abug") =
        SteeringWatchRequest(name = "App bugs", namespaceId = NS, url = url, slackChannel = "#dev")

    private fun actionsRequest(url: String = "https://github.com/acme/app/actions/workflows/ci.yml?query=branch%3Amain") =
        SteeringWatchRequest(name = "App CI", namespaceId = NS, url = url, slackChannel = "#ci")

    @Test
    fun `inspect, propose, create and start work for GitHub issues without hand-made JSON`() {
        f.github.issues += f.github.issue(1)

        val inspected = f.service.inspectSource("alice", NS, "https://github.com/acme/app/issues?q=is%3Aopen+label%3Abug", null)
        assertEquals(SourceKind.GITHUB_ISSUES, inspected.origin.kind)
        val sourceId = inspected.sources.single().id

        val proposal = f.service.proposeWatch("alice", issuesRequest().copy(sourceIds = listOf(sourceId)))
        assertTrue(proposal.ready, proposal.missing.toString())
        assertFalse(proposal.persisted)
        assertEquals(SourceKind.GITHUB_ISSUES, proposal.resolved.kind)
        assertEquals(WatchMode.ALERT, proposal.resolved.mode)
        assertEquals("repo:acme/app is:open label:bug is:issue no:assignee", proposal.resolved.sources.single().query)
        // Like Jira, a GitHub issues watch treats what is already there (the unassigned open issues), it hides nothing by default.
        assertFalse(proposal.resolved.baseline)
        assertTrue(proposal.warnings.any { "GitHub is read-only" in it }, proposal.warnings.toString())
        assertTrue(f.watches.items.isEmpty() && f.scheduler.calls.isEmpty())

        val created = f.service.createWatch("alice", issuesRequest())
        assertEquals(WatchStatus.PAUSED, created.status)
        assertEquals(SourceKind.GITHUB_ISSUES, created.kind)
        assertEquals(SourceKind.GITHUB_ISSUES, f.watches.items.values.single().sources.single().kind)
        assertTrue(f.scheduler.calls.isEmpty())

        assertEquals(WatchStatus.ACTIVE, f.service.startWatch("alice", created.id).status)
        // Everything read went through the app tool call as the owner, nothing else was called.
        assertTrue(f.github.calls.all { it.first == "alice" && it.second == "searchIssues" })
        assertTrue(f.jira.calls.isEmpty() && f.appTools.calls.isEmpty())
    }

    @Test
    fun `inspect, propose, create and start work for GitHub Actions, with the filters of the address and the options of the request`() {
        f.github.runs += f.github.run(1)

        val inspected = f.service.inspectSource("alice", NS, "https://github.com/acme/app/actions/workflows/ci.yml?query=branch%3Amain", null)
        assertEquals(SourceKind.GITHUB_ACTIONS, inspected.origin.kind)
        assertEquals("main", inspected.sources.single().config["branch"])

        val request = actionsRequest().copy(options = mapOf("event" to "push", "notifySuccess" to true))
        val proposal = f.service.proposeWatch("alice", request)
        assertTrue(proposal.ready, proposal.missing.toString())
        val config = proposal.resolved.sources.single().config
        assertEquals("ci.yml", config["workflow"])
        assertEquals("main", config["branch"])
        assertEquals("push", config["event"])
        assertEquals(true, config["notifySuccess"])

        val created = f.service.createWatch("alice", request)
        assertEquals(SourceKind.GITHUB_ACTIONS, created.kind)
        assertEquals(WatchStatus.ACTIVE, f.service.startWatch("alice", created.id).status)
    }

    @Test
    fun `a mode GitHub does not support is refused at preview, creation, activation and edit, with the reason`() {
        // TICKET makes no sense for an issue (it already is the ticket); a CI run gets neither a ticket nor a Factory run.
        listOf(issuesRequest() to WatchMode.TICKET, actionsRequest() to WatchMode.TICKET, actionsRequest() to WatchMode.FIX).forEach { (base, mode) ->
            val request = base.copy(mode = mode, destinationNamespaceId = DEST, jiraProjectKey = "BUG")
            val preview = assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", request) }
            assertTrue("not supported" in preview.message!! && "ALERT" in preview.message!!, preview.message)
            assertFailsWith<IllegalArgumentException> { f.service.createWatch("alice", request) }
        }
        assertTrue(f.watches.items.isEmpty() && f.scheduler.calls.isEmpty())
        assertTrue(f.github.calls.isEmpty(), "refused before anything is read: ${f.github.calls}")

        // A cockpit edit to TICKET is refused too, and the watch keeps its mode.
        f.github.issues += f.github.issue(1)
        val id = f.service.createWatch("alice", issuesRequest()).id
        val input = WatchInput(
            name = "App bugs", namespaceId = NS, kind = SourceKind.GITHUB_ISSUES,
            actions = f.watches.findById(id)!!.actions.copy(mode = WatchMode.TICKET),
        )
        assertFailsWith<IllegalArgumentException> { f.watchService.update(id, input) }
        assertEquals(WatchMode.ALERT, f.watches.findById(id)!!.actions.mode)

        // A stored watch that already carries TICKET is refused at activation, before any schedule is created.
        f.watches.save(f.watches.findById(id)!!.let { it.copy(actions = it.actions.copy(mode = WatchMode.TICKET, factoryNamespaceId = DEST)) })
        val refused = assertFailsWith<IllegalArgumentException> { f.service.startWatch("alice", id) }
        assertTrue("Mode TICKET is not supported for GITHUB_ISSUES" in refused.message!!, refused.message)
        assertEquals(WatchStatus.PAUSED, f.watches.findById(id)!!.status)
        assertTrue(f.scheduler.calls.isEmpty())
    }

    @Test
    fun `a GitHub issues watch can be proposed, created, edited and started in mode FIX, with its Factory destination`() {
        f.github.issues += f.github.issue(1)

        val proposal = f.service.proposeWatch("alice", issuesRequest().copy(mode = WatchMode.FIX, destinationNamespaceId = DEST))

        assertTrue(proposal.ready, proposal.missing.toString())
        assertEquals(WatchMode.FIX, proposal.resolved.mode)
        assertEquals(DEST, proposal.resolved.destinationNamespaceId)
        assertFalse(proposal.resolved.baseline)
        assertTrue(proposal.warnings.any { "Mode FIX starts Factory workflows" in it }, proposal.warnings.toString())
        assertTrue(proposal.warnings.any { "never comments on, assigns or labels" in it }, proposal.warnings.toString())

        val created = f.service.createWatch("alice", issuesRequest().copy(mode = WatchMode.FIX, destinationNamespaceId = DEST))
        assertEquals(WatchMode.FIX, created.mode)
        val edited = WatchInput(
            name = "App bugs", namespaceId = NS, kind = SourceKind.GITHUB_ISSUES,
            actions = f.watches.findById(created.id)!!.actions.copy(mode = WatchMode.FIX),
        )
        assertEquals(WatchMode.FIX, f.watchService.update(created.id, edited).actions.mode)
        assertEquals(WatchStatus.ACTIVE, f.service.startWatch("alice", created.id).status)
    }

    @Test
    fun `a new GitHub issues watch starts without a baseline like a Jira one, GitHub Actions keeps it`() {
        f.github.issues += f.github.issue(1)
        f.github.runs += f.github.run(1)

        val issues = f.watchService.create(WatchInput(name = "i", namespaceId = NS, kind = SourceKind.GITHUB_ISSUES, dashboard = "repo:acme/app label:bug"), "alice")
        val runs = f.watchService.create(WatchInput(name = "r", namespaceId = NS, kind = SourceKind.GITHUB_ACTIONS, dashboard = "https://github.com/acme/app/actions"), "alice")

        assertEquals(false, issues.rules.baseline)
        assertEquals(true, runs.rules.baseline)
        assertEquals(true, f.watchService.create(WatchInput(name = "b", namespaceId = NS, kind = SourceKind.GITHUB_ISSUES, dashboard = "repo:acme/app label:bug", rules = io.whozoss.durable.domain.WatchRules(baseline = true)), "alice").rules.baseline)
    }

    @Test
    fun `Jira and Datadog keep every mode, the refusal is only for the GitHub kinds`() {
        assertNull(WatchService.unsupportedActionReason(SourceKind.JIRA, WatchMode.FIX))
        assertNull(WatchService.unsupportedActionReason(SourceKind.DATADOG_LOGS, WatchMode.TICKET))
        assertNull(WatchService.unsupportedActionReason(SourceKind.GITHUB_ISSUES, WatchMode.ALERT))
        assertNull(WatchService.unsupportedActionReason(SourceKind.GITHUB_ISSUES, WatchMode.FIX))
        assertNull(WatchService.unsupportedActionReason(SourceKind.GITHUB_ACTIONS, WatchMode.ALERT))
        assertEquals(
            "Mode TICKET is not supported for GITHUB_ISSUES: use ALERT (Slack only) or FIX (Slack + Factory workflow).",
            WatchService.unsupportedActionReason(SourceKind.GITHUB_ISSUES, WatchMode.TICKET),
        )
        assertTrue(WatchService.unsupportedActionReason(SourceKind.GITHUB_ACTIONS, WatchMode.FIX)!!.contains("Use mode ALERT"))
        assertTrue(WatchService.unsupportedActionReason(SourceKind.GITHUB_ACTIONS, WatchMode.TICKET)!!.contains("Use mode ALERT"))

        // The Jira steering flow of before is unchanged (FIX still needs its destination, and is accepted).
        val jira = f.service.proposeWatch(
            "alice",
            SteeringWatchRequest(name = "CSM", namespaceId = NS, url = "project = CS AND type = Bug", slackChannel = "#csm", mode = WatchMode.FIX, destinationNamespaceId = DEST),
        )
        assertTrue(jira.ready)
        assertEquals(SourceKind.JIRA, jira.resolved.kind)
    }

    @Test
    fun `options are validated - an unknown or malformed one is refused, GitHub issues take none`() {
        f.github.runs += f.github.run(1)
        f.github.issues += f.github.issue(1)

        val unknown = assertFailsWith<IllegalArgumentException> {
            f.service.proposeWatch("alice", actionsRequest().copy(options = mapOf("cancelStale" to true)))
        }
        assertTrue("Unknown option(s) for GitHub Actions: cancelStale" in unknown.message!!, unknown.message)
        assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", actionsRequest().copy(options = mapOf("branch" to "a b; rm -rf"))) }
        assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", actionsRequest().copy(options = mapOf("workflow" to "../x"))) }
        assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", actionsRequest().copy(options = mapOf("notifySuccess" to 3))) }
        assertFailsWith<IllegalArgumentException> { f.service.proposeWatch("alice", issuesRequest().copy(options = mapOf("onlyMine" to true))) }
        assertTrue(f.watches.items.isEmpty())
    }

    @Test
    fun `a missing integration, grant or token fails inspect and propose with what to do, not an empty success`() {
        f.github.failEvery = io.whozoss.durable.agentos.AppToolResult(false, "", errorType = "TOOL_NOT_AVAILABLE", errorMessage = "No tool")

        val inspect = assertFailsWith<GithubApiException> { f.service.inspectSource("alice", NS, "repo:acme/app label:bug", null) }
        assertTrue("not installed" in inspect.message!!, inspect.message)
        assertFailsWith<GithubApiException> { f.service.proposeWatch("alice", issuesRequest()) }
        assertTrue(f.watches.items.isEmpty())
    }

    @Test
    fun `the owner is the one of the credential for the GitHub read, and a namespace outside the catalogue is refused before any read`() {
        assertFailsWith<io.whozoss.durable.pipeline.ForbiddenException> {
            f.service.inspectSource("alice", "ns-bob", "repo:acme/app label:bug", null)
        }
        assertTrue(f.github.calls.isEmpty())
    }

    // ---------------------------------------------------------------------------------------------
    // What the cockpit reads
    // ---------------------------------------------------------------------------------------------

    private fun controller() = WatchController(
        f.watchService, mockk(relaxed = true), f.adapters, f.sweeps, f.incidents, mockk(relaxed = true), f.clock, f.scheduler,
    )

    @Test
    fun `the kinds endpoint exposes the GitHub kinds, their options, examples, modes and the reason for the refused ones`() {
        val views = controller().sourceKinds().associateBy { it.kind }

        // Only the kinds that have an adapter in this context are listed (the fixture registers Jira and the two GitHub kinds).
        val issues = views.getValue(SourceKind.GITHUB_ISSUES)
        assertEquals("GitHub issues", issues.label)
        assertEquals(io.whozoss.durable.domain.TriageProfile.ISSUE, issues.profile)
        assertEquals(listOf(WatchMode.ALERT, WatchMode.FIX), issues.modes)
        assertNull(issues.modesNote)
        assertEquals(listOf("mode", "slackChannel", "notifyUser", "workflowType"), issues.actionFields)
        assertTrue(issues.examples.isNotEmpty() && issues.inspectHint.contains("github.com"))

        val actions = views.getValue(SourceKind.GITHUB_ACTIONS)
        assertEquals(io.whozoss.durable.domain.TriageProfile.RUN, actions.profile)
        assertEquals(listOf(WatchMode.ALERT), actions.modes)
        assertTrue(actions.modesNote!!.contains("Use mode ALERT"))
        assertEquals(listOf("mode", "slackChannel", "notifyUser"), actions.actionFields)
        assertEquals(setOf("workflow", "branch", "event", "actor", "notifySuccess"), actions.options.map { it.key }.toSet())
        assertEquals("boolean", actions.options.single { it.key == "notifySuccess" }.type)
        assertEquals("string", actions.options.single { it.key == "branch" }.type)

        val jira = views.getValue(SourceKind.JIRA)
        assertEquals(WatchMode.entries, jira.modes)
        assertNull(jira.modesNote)
        assertTrue("ticketTransitions.onStart" in jira.actionFields)
    }

    @Test
    fun `detect labels a pasted GitHub address with the kind the cockpit shows`() {
        val view = controller().detect(io.whozoss.durable.web.DetectRequest("https://github.com/acme/app/actions"))
        assertEquals(SourceKind.GITHUB_ACTIONS, view.kind)
        assertEquals("GitHub Actions runs", view.label)
        assertEquals(SourceKind.GITHUB_ISSUES, controller().detect(io.whozoss.durable.web.DetectRequest("repo:acme/app label:bug")).kind)
        assertNull(controller().detect(io.whozoss.durable.web.DetectRequest("hello")).kind)
    }

    // ---------------------------------------------------------------------------------------------
    // Documents written before: still readable
    // ---------------------------------------------------------------------------------------------

    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    @Test
    fun `a Jira and a Datadog document stored before the GitHub kinds read unchanged, the new kinds round-trip`() {
        val watch = mapper.readValue<Watch>(LegacyDocuments.WATCH)
        assertEquals(SourceKind.DATADOG_LOGS, watch.sources.single().kind)
        assertEquals(watch, mapper.readValue<Watch>(mapper.writeValueAsString(watch)))

        val jira = mapper.readValue<WatchSource>("""{"id":"s","kind":"JIRA","title":"t","query":"project = X","config":{"onlyMine":true}}""")
        assertEquals(SourceKind.JIRA, jira.kind)
        assertEquals(true, jira.config["onlyMine"])

        val now = Instant.parse("2026-01-01T10:00:00Z")
        val github = GithubSweepFixture().runsWatch(config = mapOf("repo" to "acme/app", "branch" to "main", "notifySuccess" to true))
            .copy(createdAt = now, updatedAt = now)
        assertEquals(github, mapper.readValue<Watch>(mapper.writeValueAsString(github)))
        assertEquals(SourceKind.GITHUB_ACTIONS, mapper.readValue<Watch>(mapper.writeValueAsString(github)).sources.single().kind)

        // The existing profiles and flags did not move.
        assertEquals(io.whozoss.durable.domain.TriageProfile.LOG, SourceKind.DATADOG_LOGS.profile)
        assertEquals(io.whozoss.durable.domain.TriageProfile.TICKET, SourceKind.JIRA.profile)
        assertFalse(SourceKind.JIRA.alertOnly || SourceKind.DATADOG_LOGS.alertOnly)
        assertTrue(SourceKind.GITHUB_ACTIONS.alertOnly)
        // GitHub issues take part in the Factory flow (FIX), only a CI run is alert-only.
        assertFalse(SourceKind.GITHUB_ISSUES.alertOnly)
        assertEquals(
            listOf("DATADOG_LOGS", "JIRA", "TESTRAIL", "FACTORY_RUNS", "KIBANA", "GITHUB_ISSUES", "GITHUB_ACTIONS", "SLACK_CHANNEL"),
            SourceKind.entries.map { it.name },
        )
    }
}
