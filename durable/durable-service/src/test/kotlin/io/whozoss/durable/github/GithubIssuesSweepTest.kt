package io.whozoss.durable.github

import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.ReadinessAnswer
import io.whozoss.durable.domain.ReadinessVerdict
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.pipeline.Readiness
import io.whozoss.durable.support.GithubSweepFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A watch of GitHub issues, end to end on the real engine: pull requests are left out, the identity is stable, a baseline hides what was
 * there, readiness is judged again only when the text changes, an incomplete issue is told on Slack and NEVER written anywhere (no Jira,
 * no GitHub), pages are bounded and a partial read never concludes that an issue is gone, an API error fails the sweep.
 */
class GithubIssuesSweepTest {
    private val f = GithubSweepFixture()
    private val first = "github-issue:acme/app#1"

    private val incomplete = ReadinessAnswer(ReadinessVerdict.INCOMPLETE, listOf("reproduction"), "no steps")
    private val ready = ReadinessAnswer(ReadinessVerdict.READY, emptyList(), "all there")

    @Test
    fun `the issues of the search are gathered, a pull request is never one, the identity is repository and number`() {
        f.github.issues += f.github.issue(3, repo = "Acme/App")
        f.github.issues += f.github.issue(2, pullRequest = true)
        f.github.issues += f.github.issue(1)
        f.watches.save(f.issuesWatch())

        val run = f.sweep(0)

        assertEquals(SweepStatus.COMPLETED, run.sweep.status)
        assertEquals(setOf("github-issue:acme/app#3", first), f.incidents.items.values.map { it.fingerprint }.toSet())
        val one = f.item(first)
        assertEquals("acme/app#1", one.externalKey)
        assertEquals(IncidentStatus.DETECTED, one.status)
        assertNull(one.jiraKey)
        assertEquals("https://github.com/acme/app/issues/1", one.datadogUrl)
        // No Factory run exists for a GitHub issue: the READY message IS the outcome, one per issue, and it says so.
        assertEquals(2, f.notifier.sent.size)
        assertEquals(2, f.told("complète"))
        val slackOne = f.notifier.sent.single { "acme/app#1" in it.second }.second
        assertTrue("https://github.com/acme/app/issues/1|ouvrir" in slackOne && "Aucun correctif automatique" in slackOne, slackOne)
        f.assertOnlyReadsAndSlack()
        // The search itself carries is:issue, whatever was pasted.
        assertTrue(f.github.called("searchIssues").all { "is:issue" in it.third["q"].toString() })
        assertTrue(f.judge.readinessAsked.map { it.externalKey }.containsAll(listOf("Acme/App#3", "acme/app#1")))
    }

    @Test
    fun `the body, the comments and the priority label are read, the evidence is scrubbed`() {
        f.github.issues += f.github.issue(
            1, labels = listOf("bug", "priority: high"), commentCount = 2, body = "Export fails, contact jane@acme.com, HTTP 500",
        )
        f.github.comments[1] = listOf("bob" to "Same on tenant beta", "jane" to "Still failing")
        f.watches.save(f.issuesWatch())

        f.sweep(0)

        val item = f.item(first)
        assertEquals("priority: high", item.attributes["priority"])
        assertEquals(listOf("bug", "priority: high"), item.attributes["labels"])
        val evidence = item.samples.single().message
        assertTrue("HTTP 500" in evidence && "comment by bob" in evidence && "Same on tenant beta" in evidence, evidence)
        assertTrue("<email>" in evidence && "jane@acme.com" !in evidence, evidence)
        assertEquals(1, f.github.called("getIssue").size)
        assertEquals(1, f.github.called("listIssueComments").size)
        assertTrue("priority: high" in f.notifier.sent.single().second)
    }

    @Test
    fun `a baseline watch records the issues already there at its first sweep, then treats them like the new ones`() {
        f.github.issues += f.github.issue(2)
        f.github.issues += f.github.issue(1)
        f.watches.save(f.issuesWatch(baseline = true))

        val firstRun = f.sweep(0)

        assertEquals(SweepStatus.COMPLETED, firstRun.sweep.status)
        assertEquals(setOf(IncidentStatus.BASELINE), f.incidents.items.values.map { it.status }.toSet())
        assertTrue(f.notifier.sent.isEmpty())
        assertTrue(f.judge.readinessAsked.isEmpty())
        assertTrue(f.github.called("getIssue").isEmpty(), "a baseline issue is not judged at the first sweep, so its body is not read")

        // An open, unassigned issue is work to do: the ones recorded as BASELINE leave it at the next sweep, judged like a new one.
        f.github.issues.add(0, f.github.issue(3))
        val second = f.sweep(15)

        assertEquals(SweepStatus.COMPLETED, second.sweep.status)
        listOf("github-issue:acme/app#3", first, "github-issue:acme/app#2").forEach { assertEquals(IncidentStatus.DETECTED, f.item(it).status, it) }
        assertEquals(setOf("acme/app#1", "acme/app#2", "acme/app#3"), f.judge.readinessAsked.map { it.externalKey }.toSet())
        assertEquals(3, f.notifier.sent.size)
        assertTrue(f.notifier.sent.all { "complète" in it.second })
        assertEquals("ready: left the baseline", f.item(first).history.last().note)

        // Nothing changed: nothing is told again, nothing is read again.
        val reads = f.github.called("getIssue").size
        f.sweep(30)
        assertEquals(3, f.notifier.sent.size)
        assertEquals(reads, f.github.called("getIssue").size)
        f.assertOnlyReadsAndSlack()
    }

    @Test
    fun `an issue recorded as BASELINE by an earlier version heals when it is unassigned, and stays out while somebody is on it`() {
        f.github.issues += f.github.issue(2)
        f.github.issues += f.github.issue(1)
        f.watches.save(f.issuesWatch(baseline = true))
        f.sweep(0)
        assertEquals(setOf(IncidentStatus.BASELINE), f.incidents.items.values.map { it.status }.toSet())
        // Somebody takes #2 in the meantime.
        (f.github.issues[0].get("assignees") as com.fasterxml.jackson.databind.node.ArrayNode).addObject().put("login", "bob")

        f.sweep(15)

        assertEquals(IncidentStatus.DETECTED, f.item(first).status)
        assertEquals(IncidentStatus.BASELINE, f.item("github-issue:acme/app#2").status)
        assertEquals(listOf("acme/app#1"), f.judge.readinessAsked.map { it.externalKey })
        assertEquals(1, f.notifier.sent.size)
        assertEquals(1, f.github.called("getIssue").size, "the text of an assigned issue is not read")
    }

    @Test
    fun `an incomplete issue is told once on Slack, judged again when its text changes, ready once complete, and no Jira or GitHub write ever happens`() {
        f.github.issues += f.github.issue(1, body = "it is broken")
        f.watches.save(f.issuesWatch())
        f.judge.readinessAnswer = { incomplete }

        val firstRun = f.sweep(0)

        assertEquals(listOf(ActionKind.NOTIFY), firstRun.sweep.actions.map { it.kind })
        val waiting = f.item(first)
        assertEquals(IncidentStatus.NEEDS_INFO, waiting.status)
        assertFalse(waiting.critical)
        assertEquals(listOf("reproduction"), waiting.attributes[Readiness.MISSING])
        val firstHash = waiting.attributes[Readiness.CONTENT_HASH] as String
        assertEquals(firstHash, waiting.attributes[Readiness.NOTIFIED_HASH])
        val slack = f.notifier.sent.single().second
        assertTrue("issue acme/app#1 incomplet: manque" in slack && "<@U123>" in slack, slack)
        assertEquals(1, f.judge.readinessAsked.size)

        // Unchanged: no judge call, no message, and the body is not even read again.
        f.sweep(15)
        assertEquals(1, f.judge.readinessAsked.size)
        assertEquals(1, f.notifier.sent.size)
        assertEquals(1, f.github.called("getIssue").size)

        // Edited but still incomplete: a new hash, judged again, told again (once).
        f.github.issues[0].put("updated_at", "2026-01-02T08:00:00Z")
        f.github.bodies[1] = "it is still broken, no idea since when"
        f.sweep(30)
        assertEquals(2, f.judge.readinessAsked.size)
        assertEquals(2, f.told("incomplet"))
        assertNotEquals(firstHash, f.item(first).attributes[Readiness.CONTENT_HASH])

        // Completed: back to the normal path, announced like a new issue, once.
        f.github.issues[0].put("updated_at", "2026-01-03T08:00:00Z")
        f.github.bodies[1] = "Click Export on the Orders page: HTTP 500 since 2026-01-01, tenant acme"
        f.judge.readinessAnswer = { ready }
        val completed = f.sweep(45)

        assertEquals(SweepStatus.COMPLETED, completed.sweep.status)
        val item = f.item(first)
        assertEquals(IncidentStatus.DETECTED, item.status)
        assertTrue(item.critical)
        assertTrue(item.history.any { it.note == "ready: the ticket was completed" })
        assertEquals(1, f.told("complète"))
        assertEquals(3, f.judge.readinessAsked.size)

        f.sweep(60)
        assertEquals(3, f.judge.readinessAsked.size)
        assertEquals(3, f.notifier.sent.size)
        // The point: never a Jira ticket, never a Jira comment, never a Factory run, and GitHub was only read.
        f.assertOnlyReadsAndSlack()
    }

    @Test
    fun `an issue that is not a bug is muted and told once`() {
        f.github.issues += f.github.issue(1, title = "Add dark mode")
        f.watches.save(f.issuesWatch())
        f.judge.readinessAnswer = { ReadinessAnswer(ReadinessVerdict.NOT_A_BUG, emptyList(), "feature request") }

        f.sweep(0)
        f.sweep(15)

        assertEquals(IncidentStatus.MUTED, f.item(first).status)
        assertEquals(1, f.told("feature request"))
        assertTrue("issue acme/app#1" in f.notifier.sent.single().second)
        f.assertOnlyReadsAndSlack()
    }

    @Test
    fun `a restart does not repeat what was told, nor judge again`() {
        f.github.issues += f.github.issue(1)
        f.watches.save(f.issuesWatch())
        f.sweep(0)
        val judged = f.judge.readinessAsked.size

        val restarted = f.serviceFor(f.properties)
        f.sweep(15, restarted)
        f.sweep(30, restarted)

        assertEquals(1, f.notifier.sent.size)
        assertEquals(judged, f.judge.readinessAsked.size)
        assertEquals(1, f.incidents.items.size)
    }

    @Test
    fun `a truncated page never marks an issue as gone, a complete read does`() {
        f.github.issues += f.github.issue(3)
        f.github.issues += f.github.issue(2)
        f.github.issues += f.github.issue(1)
        f.watches.save(f.issuesWatch())
        f.sweep(0)
        assertEquals(3, f.incidents.items.size)

        // Only the two newest are read (cap of 2): the third is simply not seen, not gone.
        val capped = f.serviceFor(DurableProperties(github = DurableProperties.Github(maxIssues = 2)))
        val truncated = f.sweep(15, capped)
        assertEquals(1, truncated.sweep.counts.truncatedSources)
        assertEquals(IncidentStatus.DETECTED, f.item(first).status)

        // Incomplete search results (a GitHub timeout) are partial too.
        f.github.incompleteResults = true
        f.github.issues.removeAt(2)
        f.sweep(30)
        assertEquals(IncidentStatus.DETECTED, f.item(first).status)

        // A complete read without the issue (closed, relabelled): it left the source.
        f.github.incompleteResults = false
        f.sweep(45)
        assertEquals(IncidentStatus.MUTED, f.item(first).status)
        assertEquals("left the source", f.item(first).history.last().note)
        assertEquals(IncidentStatus.DETECTED, f.item("github-issue:acme/app#2").status)
    }

    @Test
    fun `the pages are bounded by the cap and the issues over the detail quota wait for the next sweep`() {
        val roomy = GithubSweepFixture(DurableProperties(github = DurableProperties.Github(maxIssueDetails = 50)))
        (1..35).forEach { roomy.github.issues += roomy.github.issue(it) }
        roomy.watches.save(roomy.issuesWatch())

        val bounded = roomy.sweep(0)

        assertEquals(1, bounded.sweep.counts.truncatedSources)
        assertEquals(30, roomy.incidents.items.size, "at most max-issues (30) are read")
        assertEquals(1, roomy.github.called("searchIssues").size)

        val g = GithubSweepFixture(DurableProperties(github = DurableProperties.Github(maxIssueDetails = 1)))
        g.github.issues += g.github.issue(2)
        g.github.issues += g.github.issue(1)
        g.watches.save(g.issuesWatch())
        val over = g.sweep(0)
        assertEquals(1, g.incidents.items.size, "one detail read per sweep: the second issue waits")
        assertEquals(1, over.sweep.counts.truncatedSources)
        g.sweep(15)
        assertEquals(2, g.incidents.items.size)
        assertEquals(2, g.github.called("getIssue").size, "the first one is not read again")
    }

    @Test
    fun `an API error fails the sweep with what to do, nothing is told, nothing is advanced, the next sweep recovers`() {
        f.github.issues += f.github.issue(1)
        f.watches.save(f.issuesWatch())
        f.github.failEvery = AppToolResult(false, "", errorType = "AUTHORIZATION_REQUIRED", errorMessage = "No usable credential")

        val failed = f.sweep(0)

        assertEquals(SweepStatus.FAILED, failed.sweep.status)
        assertTrue("GITHUB_TOKEN" in failed.sweep.error!!, failed.sweep.error)
        assertTrue(f.incidents.items.isEmpty())
        assertTrue(f.notifier.sent.isEmpty())
        assertNull(f.watches.findById("w1")!!.lastSweepAt)

        f.github.failEvery = null
        val recovered = f.sweep(15)
        assertEquals(SweepStatus.COMPLETED, recovered.sweep.status)
        assertEquals(1, f.told("complète"))

        // An error while reading the body fails the sweep too (the alert is not silently dropped).
        f.github.issues.add(0, f.github.issue(2))
        f.github.failOperation["getIssue"] = AppToolResult(false, "HTTP 502", errorType = "HTTP_SERVER_ERROR", errorMessage = "HTTP 502")
        assertEquals(SweepStatus.FAILED, f.sweep(30).sweep.status)
        assertEquals(1, f.incidents.items.size)
    }

    @Test
    fun `an answer cut by AgentOS, or stripped of its identity by keepPaths, fails the sweep loudly`() {
        f.github.issues += f.github.issue(1)
        f.watches.save(f.issuesWatch())

        f.github.truncated += "searchIssues"
        val cut = f.sweep(0)
        assertEquals(SweepStatus.FAILED, cut.sweep.status)
        assertTrue("maxResponseChars" in cut.sweep.error!!, cut.sweep.error)
        f.github.truncated.clear()

        f.github.issues[0].remove("repository_url")
        f.github.issues[0].remove("html_url")
        val stripped = f.sweep(15)
        assertEquals(SweepStatus.FAILED, stripped.sweep.status)
        assertTrue("keepPaths" in stripped.sweep.error!!, stripped.sweep.error)
        assertTrue(f.incidents.items.isEmpty())
    }

    @Test
    fun `in mode FIX a ready unassigned issue starts one Factory run with a GH ticket key, once, and nothing is written to Jira or GitHub`() {
        f.github.issues += f.github.issue(2)
        f.github.issues += f.github.issue(1)
        f.watches.save(f.issuesWatch(mode = WatchMode.FIX))

        val run = f.sweep(0)

        assertEquals(SweepStatus.COMPLETED, run.sweep.status)
        // Factory accepts `GH-1` as a ticket (and derives factory/GH-1 from it); the full reference stays in the run title.
        assertEquals(setOf("GH-1", "GH-2"), f.factory.starts.map { it.second }.toSet())
        assertTrue(f.factory.starts.all { it.first == "bug-fix" })
        assertTrue("durable-github-issue:acme@app:1-0" in f.factory.starts.map { it.third }, f.factory.starts.toString())
        assertTrue(f.factory.starts.all { Regex("^[A-Za-z0-9][A-Za-z0-9._:@-]{0,127}\$").matches(it.third) })
        val one = f.item(first)
        assertEquals(IncidentStatus.FIXING, one.status)
        assertTrue(one.workflowId != null)
        assertNull(one.jiraKey)
        assertEquals("[acme/app#1] Export fails 1", io.whozoss.durable.pipeline.EvidenceBrief.title(one))
        assertEquals(2, f.told("Workflow Factory"))
        // No ticket is ever created, moved or commented in Jira, and GitHub is only read.
        assertTrue(f.tickets.created.isEmpty() && f.tickets.transitions.isEmpty() && f.tickets.comments.isEmpty())
        assertTrue(f.jira.calls.isEmpty())
        assertTrue(f.github.calls.all { it.second in setOf("searchIssues", "getIssue", "listIssueComments") })

        // The next sweeps start nothing again.
        f.sweep(15)
        f.sweep(30)
        assertEquals(2, f.factory.starts.size)
        // One message per issue plus the summary of the first sweep; the next sweeps say nothing.
        assertEquals(3, f.notifier.sent.size)
    }

    @Test
    fun `a Factory run is never started for an issue that is not ready, nor over the caps of the watch`() {
        f.github.issues += f.github.issue(3)
        f.github.issues += f.github.issue(2)
        f.github.issues += f.github.issue(1)
        f.watches.save(f.issuesWatch(mode = WatchMode.FIX).let { it.copy(actions = it.actions.copy(maxWorkflowsPerSweep = 1)) })
        f.judge.readinessAnswer = { if (it.externalKey == "acme/app#3") incomplete else ready }

        f.sweep(0)

        assertEquals(IncidentStatus.NEEDS_INFO, f.item("github-issue:acme/app#3").status)
        assertEquals(1, f.factory.starts.size, "one run per sweep")
        f.sweep(15)
        assertEquals(2, f.factory.starts.size)
        assertTrue(f.factory.starts.none { it.second == "GH-3" })
    }

    @Test
    fun `an issue somebody is assigned to is never judged, read, told or started, and is followed again once unassigned`() {
        f.github.issues += f.github.issue(2)
        f.github.issues += f.github.issue(1)
        (f.github.issues[0].get("assignees") as com.fasterxml.jackson.databind.node.ArrayNode).addObject().put("login", "bob")
        f.watches.save(f.issuesWatch(mode = WatchMode.FIX))

        f.sweep(0)

        assertEquals(setOf(first), f.incidents.items.values.map { it.fingerprint }.toSet(), "the assigned issue is not even tracked")
        assertEquals(listOf("acme/app#1"), f.judge.readinessAsked.map { it.externalKey })
        assertEquals(1, f.github.called("getIssue").size)
        assertEquals(listOf("GH-1"), f.factory.starts.map { it.second })
    }

    @Test
    fun `an issue taken by somebody after it was judged never gets its run, and gets it once it is free again`() {
        f.github.issues += f.github.issue(1)
        f.watches.save(f.issuesWatch(mode = WatchMode.FIX))
        f.factory.startError = "Factory down"
        f.sweep(0)
        assertEquals(IncidentStatus.DETECTED, f.item(first).status)
        assertTrue(f.factory.starts.isEmpty())

        f.factory.startError = null
        val assignees = f.github.issues[0].get("assignees") as com.fasterxml.jackson.databind.node.ArrayNode
        assignees.addObject().put("login", "bob")
        f.sweep(15)
        assertTrue(f.factory.starts.isEmpty(), "bob is on it: no run")
        assertEquals("bob", f.item(first).attributes["assignee"])

        assignees.removeAll()
        f.sweep(30)
        assertEquals(listOf("GH-1"), f.factory.starts.map { it.second })
        assertEquals(IncidentStatus.FIXING, f.item(first).status)
        assertNull(f.item(first).attributes["assignee"])
    }

    @Test
    fun `the Factory ticket key of an issue is GH and its number, whatever the repository`() {
        val key = io.whozoss.durable.pipeline.EvidenceBrief::factoryTicketKey
        assertEquals("GH-1654", key("whoz-oss/coday#1654"))
        assertEquals("GH-7", key("acme/app#7"))
        // What Factory accepts as a ticket, and what it derives a branch from.
        assertTrue(Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}\$").matches(key("whoz-oss/coday#1654")))
        assertTrue(Regex("^[A-Z][A-Z0-9]{1,15}-[0-9]{1,12}\$").matches(key("whoz-oss/coday#1654")))
        // Never an invalid ticket, even for an unexpected key.
        assertTrue(Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}\$").matches(key("weird/key")))
    }

    @Test
    fun `GitHub issues never plan a Jira write, whatever a stored watch says`() {
        f.github.issues += f.github.issue(1)
        // A watch stored with a Jira project: still no ticket, no transition, no comment.
        f.watches.save(
            f.issuesWatch(mode = WatchMode.FIX).let {
                it.copy(actions = it.actions.copy(jiraProjectKey = "BUG", ticketTransitions = io.whozoss.durable.domain.TicketTransitions(onStart = "In Progress")))
            },
        )

        val run = f.sweep(0)

        assertEquals(SweepStatus.COMPLETED, run.sweep.status)
        assertTrue(run.sweep.actions.all { it.kind == ActionKind.NOTIFY || it.kind == ActionKind.START_WORKFLOW }, run.sweep.actions.toString())
        assertTrue(f.tickets.created.isEmpty() && f.tickets.transitions.isEmpty() && f.tickets.comments.isEmpty() && f.jira.calls.isEmpty())
    }

    @Test
    fun `all the comments are read page by page, a new comment changes the text and the hash, an unchanged issue is not read again`() {
        f.github.issues += f.github.issue(1, commentCount = 40, body = "Export fails, HTTP 500 on tenant acme")
        f.github.comments[1] = (1..40).map { "user$it" to "comment number $it" }
        f.watches.save(f.issuesWatch())

        f.sweep(0)

        assertEquals(2, f.github.called("listIssueComments").size, "40 comments = a page of 30 and a page of 10")
        val evidence = f.item(first).samples.single().message
        assertTrue("comment number 1" in evidence && "comment number 40" in evidence, "the first AND the last comment are in the text")
        assertEquals(false, f.item(first).attributes[Readiness.DETAIL_PARTIAL])
        val hash = f.item(first).attributes[Readiness.CONTENT_HASH]

        // Same updated_at, same number of comments: nothing is read again.
        f.sweep(15)
        assertEquals(2, f.github.called("listIssueComments").size)
        assertEquals(1, f.github.called("getIssue").size)

        // A comment was added: GitHub moved updated_at and the count, the text (so the hash) changed, the issue is read again.
        f.github.comments[1] = f.github.comments.getValue(1) + ("bob" to "here are the steps to reproduce")
        f.github.issues[0].put("comments", 41).put("updated_at", "2026-01-02T08:00:00Z")
        f.sweep(30)
        assertNotEquals(hash, f.item(first).attributes[Readiness.CONTENT_HASH])
        assertTrue("steps to reproduce" in f.item(first).samples.first().message)
    }

    @Test
    fun `a text read only in part concludes no readiness, says so, and is concluded once it can be read whole`() {
        f.github.issues += f.github.issue(1, commentCount = 130)
        f.github.comments[1] = (1..130).map { "user$it" to "comment $it" }
        f.watches.save(f.issuesWatch())

        val partial = f.sweep(0)

        // 4 pages of 30 are read, 130 comments exist: no verdict, no judge call, no announcement, and the sweep says why.
        assertEquals(SweepStatus.COMPLETED, partial.sweep.status)
        assertEquals(4, f.github.called("listIssueComments").size)
        assertTrue(f.judge.readinessAsked.isEmpty())
        assertTrue(f.notifier.sent.isEmpty())
        val waiting = f.item(first)
        assertFalse(waiting.critical)
        assertEquals(true, waiting.attributes[Readiness.DETAIL_PARTIAL])
        val note = partial.sweep.phase(io.whozoss.durable.domain.SweepPhase.GATHER).note!!
        assertTrue("warning" in note && "only the first 120 of 130 comments" in note && "readiness not concluded" in note, note)

        // It stays partial while it cannot be read whole: still nothing concluded.
        f.sweep(15)
        assertTrue(f.judge.readinessAsked.isEmpty())
        assertTrue(f.notifier.sent.isEmpty())

        // Now it fits: read whole, judged, announced once.
        f.github.comments[1] = (1..60).map { "user$it" to "comment $it" }
        f.github.issues[0].put("comments", 60)
        f.sweep(30)
        assertEquals(1, f.judge.readinessAsked.size)
        assertEquals(false, f.item(first).attributes[Readiness.DETAIL_PARTIAL])
        assertTrue(f.item(first).critical)
        assertEquals(1, f.told("complète"))
        f.sweep(45)
        assertEquals(1, f.notifier.sent.size)
        f.assertOnlyReadsAndSlack()
    }

    @Test
    fun `a body or a comments page cut by AgentOS is a partial read, never a verdict on what was seen`() {
        f.github.issues += f.github.issue(1, commentCount = 1)
        f.github.comments[1] = listOf("bob" to "hello")
        f.watches.save(f.issuesWatch())
        f.github.failOperation["getIssue"] = AppToolResult(
            true, "{\"body\":\"xxxx... [truncated: showing 60000 of 90000 chars; narrow with keepPaths or paginate]",
        )

        f.sweep(0)

        assertTrue(f.judge.readinessAsked.isEmpty())
        assertEquals(true, f.item(first).attributes[Readiness.DETAIL_PARTIAL])
        assertFalse(f.item(first).critical)
        assertTrue(f.notifier.sent.isEmpty())
    }

    @Test
    fun `a READY issue is announced even though nothing is started, and a message Slack refuses is sent again, once it went never twice`() {
        f.github.issues += f.github.issue(1)
        f.watches.save(f.issuesWatch())
        f.notifier.accept = false

        val refused = f.sweep(0)
        assertEquals(SweepStatus.STALLED, refused.sweep.status)
        assertNull(f.item(first).attributes[Readiness.NOTIFIED_HASH])
        assertTrue(f.notifier.sent.isEmpty())

        f.notifier.accept = true
        f.sweep(15)
        f.sweep(30)
        assertEquals(1, f.told("complète"))
        assertEquals(f.item(first).attributes[Readiness.READINESS_HASH], f.item(first).attributes[Readiness.NOTIFIED_HASH])
        // No Factory run, no Jira ticket, whatever READY meant for a Jira ticket.
        f.assertOnlyReadsAndSlack()
    }

    @Test
    fun `without a judge a new issue is announced as new, once, and nothing is claimed about its readiness`() {
        val noJudge = GithubSweepFixture().also { it.judge.readinessAnswer = { error("the judge must not be asked") } }
        noJudge.github.issues += noJudge.github.issue(1)
        // Readiness off on the watch: the same path as a service without a judge (rules only).
        noJudge.watches.save(noJudge.issuesWatch().let { it.copy(rules = it.rules.copy(readiness = io.whozoss.durable.domain.ReadinessRules(enabled = false))) })

        noJudge.sweep(0)
        noJudge.sweep(15)

        assertEquals(1, noJudge.notifier.sent.size)
        val text = noJudge.notifier.sent.single().second
        assertTrue("nouvelle issue" in text && "complète" !in text, text)
        noJudge.assertOnlyReadsAndSlack()
    }
}
