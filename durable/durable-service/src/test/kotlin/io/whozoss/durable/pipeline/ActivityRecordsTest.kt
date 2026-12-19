package io.whozoss.durable.pipeline

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.RunOrigin
import io.whozoss.durable.domain.RunOutcome
import io.whozoss.durable.domain.RunRecord
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.StatusChange
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.factory.FactoryAttempt
import io.whozoss.durable.factory.FactoryFragment
import io.whozoss.durable.factory.FactoryRun
import io.whozoss.durable.factory.FactoryRunCost
import io.whozoss.durable.support.FakeFactorySupervision
import io.whozoss.durable.support.InMemoryCheckpointRepository
import io.whozoss.durable.support.InMemoryIncidentRepository
import io.whozoss.durable.support.InMemoryRunRecordRepository
import io.whozoss.durable.support.InMemoryWatchRepository
import io.whozoss.durable.support.MutableClock
import io.whozoss.durable.support.RecordingNotifier
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The activity records (one frozen record per finished Factory execution) and the figures, CSV and digest computed from them. */
class ActivityRecordsTest {
    private val now = Instant.parse("2026-12-16T12:00:00Z") // a Wednesday
    private val clock = MutableClock(now)
    private val factory = FakeFactorySupervision()
    private val records = InMemoryRunRecordRepository()
    private val watches = InMemoryWatchRepository()
    private val incidents = InMemoryIncidentRepository()
    private val notifier = RecordingNotifier()
    private val checkpoints = InMemoryCheckpointRepository()
    private val judgeLedger = io.whozoss.durable.support.InMemoryJudgeLedger()
    private val watch = Watch(
        id = "w1", name = "Bugs", namespaceId = "ns", owner = "alice", createdAt = now, updatedAt = now,
        actions = WatchActions(mode = WatchMode.FIX),
    ).also { watches.save(it) }

    private fun recorder(max: Int = 10, enabled: Boolean = true) =
        RunRecorder(DurableProperties(activity = DurableProperties.Activity(enabled = enabled, maxRecordsPerSweep = max)), records, factory, clock)

    private fun activity(channel: String = "") =
        ActivityService(DurableProperties(activity = DurableProperties.Activity(digestChannel = channel)), records, watches, incidents, notifier, clock, checkpoints, judgeLedger)

    private fun attempt(id: String, number: Int = 1, active: Long? = 600_000, waiting: Long? = 0, failure: String? = null) = FactoryAttempt(
        attemptId = id, stepId = "fix", attemptNumber = number, status = if (failure == null) "succeeded" else "failed", failureCode = failure,
        waitingSince = null, agentName = "BugFixer", startedAt = now.minus(Duration.ofHours(2)), completedAt = now.minus(Duration.ofHours(1)),
        activeDurationMs = active, waitingDurationMs = waiting,
    )

    private fun cost(usd: Double?) = FactoryRunCost(usd, 0, 1000, 200, 300)

    private fun launched(key: String, status: IncidentStatus, workflowId: String, pr: String? = null, reason: String? = null) = incidents.save(
        WorkItem(
            id = "id-$key", watchId = "w1", fingerprint = "jira:$key", sourceKind = SourceKind.DATADOG_LOGS, title = "[$key] Export fails",
            jiraKey = key, category = IncidentCategory.CODE, critical = true, status = status, workflowId = workflowId, pullRequestUrl = pr,
            firstSeen = now, lastSeen = now, createdAt = now.minus(Duration.ofHours(5)), updatedAt = now,
            history = listOf(
                StatusChange(IncidentStatus.DETECTED, now.minus(Duration.ofHours(5))),
                StatusChange(IncidentStatus.TICKETED, now.minus(Duration.ofHours(4))),
                StatusChange(IncidentStatus.FIXING, now.minus(Duration.ofHours(2))),
            ) + listOfNotNull(StatusChange(IncidentStatus.IN_REVIEW, now.minus(Duration.ofMinutes(50))).takeIf { pr != null }),
            attributes = reason?.let { mapOf("workflowFailureReason" to it) } ?: emptyMap(),
        ),
    )

    private fun seen(id: String, state: RunState.Kind, kind: String = "workflow", failure: String? = null) = incidents.save(
        WorkItem(
            id = "f-$id", watchId = "w1", fingerprint = "factory-$kind:ns:$id", sourceKind = SourceKind.FACTORY_RUNS, title = id,
            firstSeen = now, lastSeen = now, createdAt = now, updatedAt = now,
            attributes = mapOf(
                RunState.STATE to state.name, FactoryRunState.FACTORY_ID to id, FactoryRunState.KIND to kind, "namespace" to "ns",
                FactoryRunState.TYPE to "bug-fix", FactoryRunState.WORKSTREAM to "Payments",
            ) + (failure?.let { mapOf(FactoryRunState.FAILURE_NOTE to it) } ?: emptyMap()),
        ),
    )

    @Test
    fun `a run durable launched is recorded once it opened a PR, with its history, durations and cost`() {
        val item = launched("CS-1", IncidentStatus.IN_REVIEW, "wf-1", pr = "https://github.com/acme/app/pull/7")
        factory.attempts["wf-1"] = listOf(attempt("a1", active = 600_000, waiting = 120_000), attempt("a2", number = 2, active = 300_000, waiting = 0))
        factory.costs["wf-1"] = cost(1.25)

        assertEquals(1, recorder().recordFinished(watch, listOf(item)))

        val r = records.find("wf-1")!!
        assertEquals(RunOrigin.DURABLE, r.origin)
        assertEquals(RunOutcome.PULL_REQUEST, r.outcome)
        assertEquals(SourceKind.DATADOG_LOGS, r.source)
        assertEquals("CS-1", r.jiraKey)
        assertEquals(now.minus(Duration.ofHours(4)), r.ticketedAt)
        assertEquals(now.minus(Duration.ofMinutes(50)), r.prOpenedAt)
        assertEquals(900_000L, r.agentActiveMs)
        assertEquals(120_000L, r.humanWaitMs)
        assertEquals(2, r.agentAttempts)
        assertEquals(1, r.retries)
        assertEquals(1.25, r.costUsd)
        assertTrue(r.complete, r.missing.toString())

        // Written once: a second sweep reads nothing again.
        val calls = factory.calls.size
        assertEquals(0, recorder().recordFinished(watch, listOf(item)))
        assertEquals(calls, factory.calls.size)
    }

    @Test
    fun `a running item is not recorded, and what cannot be read is missing, never zero`() {
        val running = launched("CS-2", IncidentStatus.FIXING, "wf-2")
        assertEquals(0, recorder().recordFinished(watch, listOf(running)))

        val failed = launched("CS-3", IncidentStatus.FAILED, "wf-3", reason = "Gradle test failed at line 42, token=abcdef123456")
        factory.attempts["wf-3"] = listOf(attempt("a1", active = null, failure = "TEST_FAILED"))
        // no cost: Factory cannot price it
        recorder().recordFinished(watch, listOf(failed))

        val r = records.find("wf-3")!!
        assertEquals(RunOutcome.FAILED, r.outcome)
        assertNull(r.agentActiveMs, "an unknown duration is null, not 0")
        assertNull(r.costUsd)
        assertEquals("TEST_FAILED", r.failureCode)
        assertFalse("abcdef123456" in r.failureCause!!, "the cause is scrubbed")
        assertTrue("cost" in r.missing)
        assertFalse(r.complete)
    }

    @Test
    fun `a run only seen in Factory is recorded, a parent Run sums its fragments, and durable's own data is added later without reading Factory again`() {
        factory.runs += FactoryRun("run-9", "feature", "Big one", null, "completed", null, listOf(FactoryFragment("run-9__f1", "a", "completed"), FactoryFragment("run-9__f2", "b", "completed")))
        factory.attempts["run-9__f1"] = listOf(attempt("x1", active = 100_000))
        factory.attempts["run-9__f2"] = listOf(attempt("x2", active = 200_000))
        factory.costs["run-9__f1"] = cost(0.5)
        factory.costs["run-9__f2"] = cost(0.25)
        val parent = seen("run-9", RunState.Kind.SUCCESS, kind = "run")
        val stillRunning = seen("wf-8", RunState.Kind.RUNNING)

        recorder().recordFinished(watch, listOf(parent, stillRunning))
        val run = records.find("run-9")!!
        assertEquals(RunOrigin.FACTORY, run.origin)
        assertEquals("run", run.kind)
        assertEquals(300_000L, run.agentActiveMs)
        assertEquals(0.75, run.costUsd)
        assertEquals("Payments", run.workstream)
        assertNull(run.source, "nothing is known before a run launched elsewhere")
        assertNull(records.find("wf-8"))

        // The same workflow seen by a Factory executions watch first, then by the FIX watch that launched it.
        factory.attempts["wf-5"] = listOf(attempt("y1"))
        factory.costs["wf-5"] = cost(0.1)
        recorder().recordFinished(watch, listOf(seen("wf-5", RunState.Kind.SUCCESS)))
        val reads = factory.calls.size
        recorder().recordFinished(watch, listOf(launched("CS-5", IncidentStatus.IN_REVIEW, "wf-5", pr = "https://github.com/acme/app/pull/9")))
        assertEquals(reads, factory.calls.size, "adding the item's part reads nothing in Factory")
        val enriched = records.find("wf-5")!!
        assertEquals(RunOrigin.DURABLE, enriched.origin)
        assertEquals("CS-5", enriched.jiraKey)
        assertEquals(0.1, enriched.costUsd)
    }

    @Test
    fun `the budget bounds Factory reads per sweep, the rest is recorded by the next sweeps, and the switch turns it off`() {
        val items = (1..5).map { i ->
            factory.attempts["wf-$i"] = listOf(attempt("a$i"))
            factory.costs["wf-$i"] = cost(0.1)
            launched("CS-$i", IncidentStatus.FAILED, "wf-$i")
        }
        assertEquals(0, recorder(enabled = false).recordFinished(watch, items))
        assertEquals(2, recorder(max = 2).recordFinished(watch, items))
        assertEquals(2, recorder(max = 2).recordFinished(watch, items))
        assertEquals(1, recorder(max = 2).recordFinished(watch, items))
        assertEquals(5, records.items.size)
    }

    private fun record(key: String, outcome: RunOutcome, cost: Double?, cause: String? = null, ended: Instant = now, active: Long? = 600_000) = RunRecord(
        key = key, outcome = outcome, costUsd = cost, failureCause = cause, runEndedAt = ended, agentActiveMs = active, humanWaitMs = 60_000,
        recordedAt = ended, missing = if (cost == null) listOf("cost") else emptyList(),
    )

    @Test
    fun `the week's figures, the failure causes grouped, and the digest compared with the week before`() {
        records.insert(record("a", RunOutcome.PULL_REQUEST, 1.0))
        records.insert(record("b", RunOutcome.PULL_REQUEST, 2.0, active = 1_200_000))
        records.insert(record("c", RunOutcome.FAILED, 0.5, cause = "Gradle test failed at line 42"))
        records.insert(record("d", RunOutcome.FAILED, 0.5, cause = "Gradle test failed at line 57"))
        records.insert(record("e", RunOutcome.FAILED, null, cause = "Step timed out"))
        records.insert(record("old", RunOutcome.PULL_REQUEST, 1.0, ended = now.minus(Duration.ofDays(7))))
        launched("CS-1", IncidentStatus.IN_REVIEW, "wf-1", pr = "https://github.com/acme/app/pull/7") // ticketed this week

        val (from, to) = activity().weekOf(now)
        assertEquals(Instant.parse("2026-12-14T00:00:00Z"), from)
        val week = activity().period(from, to)
        assertEquals(5, week.runs)
        assertEquals(2, week.pullRequests)
        assertEquals(1, week.ticketsCreated)
        assertEquals(4.0, week.costUsd)
        assertEquals(4, week.costKnown)
        assertEquals(2.0, week.costPerPullRequest, "failed runs are part of the cost of a PR")
        assertEquals(600_000L, week.agentActiveMedianMs)
        assertEquals("Gradle test failed at line 42", week.topFailures.first().cause)
        assertEquals(2, week.topFailures.first().runs)
        assertEquals(1, week.incomplete)

        val digest = activity().digest(now)
        assertContains(digest, "week 51")
        assertContains(digest, "5 Factory runs (↑ 4)")
        assertContains(digest, "2 PRs opened (↑ 1)")
        assertContains(digest, "$2.00 per PR")
        assertContains(digest, "(known for 4 of 5)")
        assertContains(digest, "Top failure cause: \"Gradle test failed at line 42\" · 2 run(s)")
    }

    @Test
    fun `the digest is never sent without a channel, and is sent to the configured one`() {
        assertFailsWith<IllegalStateException> { activity().sendDigest(now) }
        assertTrue(notifier.messages.isEmpty())
        assertTrue(activity(channel = "#eng-metrics").sendDigest(now))
        assertEquals("#eng-metrics", notifier.messages.single().first)
    }

    @Test
    fun `the CSV quotes third-party text and neutralises spreadsheet formulas`() {
        records.insert(record("a", RunOutcome.FAILED, 0.5, cause = "=HYPERLINK(\"x\"), then \"quoted\""))
        val csv = activity().csv(now.minus(Duration.ofDays(1)), now.plus(Duration.ofDays(1)))
        val lines = csv.trim().lines()
        assertTrue(lines[0].startsWith("key,kind,"))
        assertContains(lines[1], "\"'=HYPERLINK(\"\"x\"\"), then \"\"quoted\"\"\"")
        assertNotNull(ActivityService.median(listOf(3, 1, 2)))
        assertEquals(2L, ActivityService.median(listOf(3, 1, 2)))
        assertEquals(2L, ActivityService.median(listOf(1, 2, 3, 2)))
    }

    // --- lot 2: the pull request of a recorded run, read in GitHub until it closes -----------------------------------------------

    private val github = io.whozoss.durable.support.FakeGithub()
    private val json = com.fasterxml.jackson.databind.ObjectMapper()

    private fun prReader() = io.whozoss.durable.github.GithubPullRequestReader(DurableProperties(), io.whozoss.durable.github.GithubClient(DurableProperties(), github))

    private fun prRecorder() = RunRecorder(DurableProperties(), records, factory, clock, prReader())

    private fun pull(number: Int, state: String, mergedAt: String? = null) {
        github.pulls[number] = json.createObjectNode().also { n ->
            n.put("number", number).put("state", state).put("merged", mergedAt != null).put("created_at", "2026-12-16T11:10:00Z")
            n.putObject("user").put("login", "factory-agent")
            if (mergedAt != null) n.put("merged_at", mergedAt)
            n.put("commits", 3).put("additions", 40).put("deletions", 5).put("changed_files", 2)
        }
        github.reviews[number] = listOf(
            review("alice", "CHANGES_REQUESTED", "2026-12-16T13:00:00Z"),
            review("alice", "APPROVED", "2026-12-16T15:00:00Z"),
            review("copilot[bot]", "COMMENTED", "2026-12-16T11:15:00Z"),
            review("factory-agent", "COMMENTED", "2026-12-16T11:20:00Z"),
        )
        github.commits[number] = listOf(commit("factory-agent"), commit("factory-agent"), commit("bob"))
    }

    private fun review(login: String, state: String, at: String) = json.createObjectNode().also { r ->
        r.putObject("user").put("login", login).put("type", if (login.endsWith("[bot]")) "Bot" else "User")
        r.put("state", state).put("submitted_at", at)
    }

    private fun commit(login: String) = json.createObjectNode().also { c -> c.putObject("author").put("login", login).put("type", "User") }

    @Test
    fun `the PR of a recorded run is followed until it is merged, people only, then frozen`() {
        val url = "https://github.com/acme/app/pull/7"
        val item = launched("CS-1", IncidentStatus.IN_REVIEW, "wf-1", pr = url)
        factory.attempts["wf-1"] = listOf(attempt("a1"))
        factory.costs["wf-1"] = cost(1.0)
        pull(7, "open")

        prRecorder().recordFinished(watch, listOf(item))
        val open = records.find("wf-1")!!
        assertNull(open.merged, "an open PR has no outcome yet")
        assertNull(open.prClosedAt)
        assertEquals(2, open.reviews, "the bot and the PR author are not reviewers")
        assertEquals(1, open.changesRequested)
        assertEquals(Instant.parse("2026-12-16T13:00:00Z"), open.firstReviewAt)
        assertEquals(1, open.humanCommits)

        // Read again only after the recheck delay.
        pull(7, "closed", mergedAt = "2026-12-16T16:00:00Z")
        prRecorder().recordFinished(watch, listOf(item))
        assertNull(records.find("wf-1")!!.merged)
        clock.now = now.plus(Duration.ofMinutes(61))
        prRecorder().recordFinished(watch, listOf(item))
        val merged = records.find("wf-1")!!
        assertEquals(true, merged.merged)
        assertEquals(Instant.parse("2026-12-16T16:00:00Z"), merged.prClosedAt)

        // Frozen: never read again.
        val reads = github.called("getPullRequest").size
        clock.now = now.plus(Duration.ofDays(2))
        prRecorder().recordFinished(watch, listOf(item))
        assertEquals(reads, github.called("getPullRequest").size)

        val week = activity().period(now.minus(Duration.ofDays(1)), now.plus(Duration.ofDays(1)))
        assertEquals(1, week.pullRequestsMerged)
        assertEquals(0, week.mergedWithoutHumanCommit, "bob touched it up")
        assertEquals(Duration.ofMinutes(290).toMillis(), week.prToMergeMedianMs) // 11:10 -> 16:00
        assertContains(activity().digest(now), "PRs: 1 merged, 0 closed without merge, 0 still open · 0 of 1 merged without a human commit")
    }

    @Test
    fun `a PR GitHub cannot read keeps what was known and says so, an unknown host is never fetched`() {
        val item = launched("CS-2", IncidentStatus.IN_REVIEW, "wf-2", pr = "https://github.com/acme/app/pull/404")
        factory.attempts["wf-2"] = listOf(attempt("a1"))
        factory.costs["wf-2"] = cost(1.0)
        prRecorder().recordFinished(watch, listOf(item)) // GitHub answers 404
        assertTrue("pullRequest" in records.find("wf-2")!!.missing)

        val elsewhere = launched("CS-3", IncidentStatus.IN_REVIEW, "wf-3", pr = "https://evil.example.com/acme/app/pull/1")
        factory.attempts["wf-3"] = listOf(attempt("a1"))
        factory.costs["wf-3"] = cost(1.0)
        val calls = github.calls.size
        prRecorder().recordFinished(watch, listOf(elsewhere))
        assertEquals(calls, github.calls.size)
        assertTrue(records.find("wf-3")!!.missing.any { it.startsWith("pullRequest") })
        assertEquals(Triple("acme", "app", 7), io.whozoss.durable.github.GithubPullRequestReader.parse("https://GitHub.com/acme/app/pull/7/files", setOf("github.com")))
    }

    @Test
    fun `stages give a median and a 90th percentile on the runs where both ends are known, and the weekly trend counts each week`() {
        val base = now.minus(Duration.ofHours(10))
        listOf(1L, 2L, 3L, 4L, 20L).forEachIndexed { i, hours ->
            records.insert(
                RunRecord(
                    key = "r$i", outcome = RunOutcome.PULL_REQUEST, detectedAt = base, ticketedAt = base.plus(Duration.ofHours(hours)),
                    runEndedAt = now, recordedAt = now, agentActiveMs = 60_000L * (i + 1), merged = i < 2,
                    prOpenedAt = base, prClosedAt = if (i < 2) base.plus(Duration.ofHours(5)) else null,
                ),
            )
        }
        records.insert(record("old", RunOutcome.FAILED, 1.0, ended = now.minus(Duration.ofDays(14))))
        val period = activity().period(now.minus(Duration.ofDays(1)), now.plus(Duration.ofDays(1)))
        val ticket = period.stages.single { it.stage == "detection-to-ticket" }
        assertEquals(5, ticket.count)
        assertEquals(Duration.ofHours(3).toMillis(), ticket.medianMs)
        assertEquals(Duration.ofHours(20).toMillis(), ticket.p90Ms, "the slow one shows in the 90th percentile")
        val endToEnd = period.stages.single { it.stage == "end-to-end" }
        assertEquals(2, endToEnd.count, "only the merged runs")
        assertEquals(0, period.stages.single { it.stage == "pr-to-first-review" }.count, "no review known: no figure, not zero")
        assertNull(period.stages.single { it.stage == "pr-to-first-review" }.medianMs)

        val weeks = activity().weekly(4)
        assertEquals(4, weeks.size)
        assertEquals(Instant.parse("2026-12-14T00:00:00Z"), weeks.last().from)
        assertEquals(5, weeks.last().runs)
        assertEquals(2, weeks.last().merged)
        assertEquals(1, weeks[1].failed)
        assertEquals(20L, ActivityService.percentile(listOf(1, 2, 3, 4, 20), 90))
        assertEquals(1L, ActivityService.percentile(listOf(1), 90))
    }

    private fun staged(key: String, ended: Instant, ticketToRunHours: Long, outcome: RunOutcome = RunOutcome.PULL_REQUEST, cost: Double? = 1.0, cause: String? = null) =
        RunRecord(
            key = key, outcome = outcome, ticketedAt = ended.minus(Duration.ofHours(ticketToRunHours + 1)), runStartedAt = ended.minus(Duration.ofHours(1)),
            runEndedAt = ended, agentActiveMs = 600_000, humanWaitMs = 60_000, costUsd = cost, failureCause = cause, recordedAt = ended,
        )

    @Test
    fun `the bottleneck view gives at most three findings by fixed rules, and says when a rule has too few runs`() {
        val empty = activity().bottlenecks(now)
        assertTrue(empty.findings.isEmpty())
        assertEquals(3, empty.notEnoughData.size, "nothing to say is said, never a made-up finding")

        (1..5).forEach { records.insert(staged("before-$it", now.minus(Duration.ofDays(40)), ticketToRunHours = 1)) }
        listOf(1L, 1L, 1L, 1L, 10L).forEachIndexed { i, h -> records.insert(staged("now-$i", now.minus(Duration.ofDays(3)), ticketToRunHours = h)) }
        records.insert(staged("f1", now.minus(Duration.ofDays(2)), 1, RunOutcome.FAILED, 3.0, "Gradle test failed at line 42"))
        records.insert(staged("f2", now.minus(Duration.ofDays(2)), 1, RunOutcome.FAILED, 3.0, "Gradle test failed at line 57"))
        records.insert(staged("f3", now.minus(Duration.ofDays(2)), 1, RunOutcome.FAILED, 9.0, "Step timed out"))

        val view = activity().bottlenecks(now)
        assertEquals(listOf("SLOWER_STAGE", "COSTLY_FAILURE", "HUMAN_WAIT"), view.findings.map { it.kind })
        val slower = view.findings[0]
        assertEquals("ticket-to-run", slower.stage)
        assertContains(slower.detail, "10 h 0 min over the last four weeks, 1 h 0 min the four weeks before")
        assertTrue("Gradle test failed at line 42" in view.findings[1].title, "recurring (2 runs) beats a single costlier failure")
        assertEquals("ticket-to-run", view.findings[2].stage)
        assertTrue(view.notEnoughData.isEmpty())
        assertEquals(view.findings.map { it.kind }, activity().bottlenecks(now).findings.map { it.kind }, "same records, same findings")

        assertContains(activity().digest(now.minus(Duration.ofDays(2))), "Bottleneck (4 weeks): Ticket → run started is getting slower")
    }

    @Test
    fun `work in progress is counted only where durable knows it`() {
        incidents.save(
            WorkItem(
                id = "waiting", watchId = "w1", fingerprint = "jira:CS-9", sourceKind = SourceKind.JIRA, title = "[CS-9] Waiting", jiraKey = "CS-9",
                status = IncidentStatus.TICKETED, firstSeen = now, lastSeen = now, createdAt = now, updatedAt = now,
            ),
        )
        records.insert(record("pr", RunOutcome.PULL_REQUEST, 1.0).copy(pullRequestUrl = "https://github.com/acme/app/pull/9", prOpenedAt = now))
        records.insert(
            record("reviewed", RunOutcome.PULL_REQUEST, 1.0)
                .copy(pullRequestUrl = "https://github.com/acme/app/pull/10", prOpenedAt = now, firstReviewAt = now),
        )
        val stages = activity().period(now.minus(Duration.ofDays(1)), now.plus(Duration.ofDays(1))).stages.associateBy { it.stage }
        assertEquals(1, stages.getValue("ticket-to-run").wip)
        assertEquals(1, stages.getValue("pr-to-first-review").wip)
        assertEquals(1, stages.getValue("review-to-merge").wip)
        assertNull(stages.getValue("run-human-wait").wip, "not counted: a missing figure, not zero")
    }

    @Test
    fun `the weekly send does nothing without a channel, then sends the last complete week once`() {
        val none = activity().sendWeeklyDigest()
        assertFalse(none.sent)
        assertFalse(none.alreadySent)
        assertEquals("2026-W50", none.week)
        assertTrue(notifier.messages.isEmpty())

        val first = activity(channel = "#eng-metrics").sendWeeklyDigest()
        assertTrue(first.sent)
        val again = activity(channel = "#eng-metrics").sendWeeklyDigest()
        assertFalse(again.sent)
        assertTrue(again.alreadySent)
        assertEquals(1, notifier.messages.size)
        assertContains(notifier.messages.single().second, "week 50")
    }

    private fun tracked(
        key: String,
        status: IncidentStatus,
        watchId: String = "w1",
        jira: Boolean = true,
        workflow: Boolean = false,
        pr: Boolean = false,
        kind: SourceKind = SourceKind.DATADOG_LOGS,
        reopened: Int = 0,
    ) = incidents.save(
        WorkItem(
            id = "id-$key", watchId = watchId, fingerprint = "fp:$key", sourceKind = kind, title = key, jiraKey = if (jira) key else null,
            status = status, workflowId = if (workflow) "wf-$key" else null, pullRequestUrl = if (pr) "https://github.com/acme/app/pull/1" else null,
            reopenCount = reopened, firstSeen = now, lastSeen = now, createdAt = now.minus(Duration.ofHours(1)), updatedAt = now,
            history = listOf(StatusChange(IncidentStatus.DETECTED, now.minus(Duration.ofHours(1)))) +
                listOfNotNull(StatusChange(IncidentStatus.FIXING, now).takeIf { workflow }),
        ),
    )

    @Test
    fun `the funnel follows the items detected in the period, says why each one stopped, and keeps those on their way apart`() {
        watches.save(watch.copy(id = "w2", name = "Alerts", actions = WatchActions(mode = WatchMode.ALERT)))
        tracked("N-1", IncidentStatus.NOT_CODE, jira = false)
        tracked("M-1", IncidentStatus.MUTED, jira = false)
        tracked("A-1", IncidentStatus.DETECTED, watchId = "w2", jira = false)
        tracked("T-1", IncidentStatus.TICKETED)
        tracked("I-1", IncidentStatus.NEEDS_INFO)
        tracked("F-1", IncidentStatus.FAILED, workflow = true)
        tracked("C-1", IncidentStatus.IN_REVIEW, workflow = true, pr = true)
        tracked("R-1", IncidentStatus.RESOLVED, workflow = true, pr = true, reopened = 1)
        tracked("X-1", IncidentStatus.FAILED, kind = SourceKind.FACTORY_RUNS)
        fun run(key: String, item: String, outcome: RunOutcome, attempt: Int, cost: Double, merged: Boolean? = null) = records.insert(
            RunRecord(
                key = key, origin = RunOrigin.DURABLE, itemId = "id-$item", outcome = outcome, attempt = attempt, costUsd = cost,
                merged = merged, runEndedAt = now, recordedAt = now,
            ),
        )
        run("r-f", "F-1", RunOutcome.FAILED, 1, 1.0)
        run("r-c", "C-1", RunOutcome.PULL_REQUEST, 1, 1.0, merged = false)
        run("r-r1", "R-1", RunOutcome.FAILED, 1, 2.0)
        run("r-r2", "R-1", RunOutcome.PULL_REQUEST, 2, 1.5, merged = true)
        repeat(2) {
            judgeLedger.record(
                io.whozoss.durable.domain.JudgeCall(
                    id = "j$it", sweepId = null, incidentFingerprint = null, command = "triage", version = "1", model = "m",
                    tokensIn = 10, tokensOut = 5, usd = 0.05, ok = true, answer = null, at = now.minus(Duration.ofMinutes(5)),
                ),
            )
        }

        val p = activity().period(now.minus(Duration.ofDays(1)), now.plus(Duration.ofSeconds(1)))
        val steps = p.funnel.associateBy { it.step }
        assertEquals(listOf(8, 6, 5, 3, 2, 1), p.funnel.map { it.count }, "the Factory executions item is not a delivery")
        assertEquals(listOf(FunnelLoss("Noise, infra or third party", 1), FunnelLoss("Muted", 1)), steps.getValue("kept").losses)
        assertEquals(listOf(FunnelLoss("Alert-only watch", 1)), steps.getValue("ticketed").losses)
        assertEquals(listOf(FunnelLoss("Ticket incomplete", 1)), steps.getValue("run").losses)
        assertEquals(1, steps.getValue("run").inProgress, "a ticket waiting for its run is not lost")
        assertEquals(listOf(FunnelLoss("Run failed", 1)), steps.getValue("pull-request").losses)
        assertEquals(listOf(FunnelLoss("PR closed without merge", 1)), steps.getValue("merged").losses)

        val q = assertNotNull(p.quality)
        assertEquals(3, q.itemsWithRuns)
        assertEquals(listOf(1, 1, 1), listOf(q.prFirstAttempt, q.prAfterRetry, q.failedOnly))
        assertEquals(1, q.reopened)

        val c = assertNotNull(p.costSplit)
        assertEquals(5.5, c.factoryRunsUsd)
        assertEquals(3.0, c.failedRunsUsd)
        assertEquals(2, c.judgeCalls)
        assertEquals(0.1, c.judgeUsd!!, 1e-9)
        assertNull(c.supervisorUsd, "not measured by durable: said, never zero")
        assertContains(activity().digest(now), "Funnel: 8 detected → 6 kept by triage → 5 ticket → 3 run started → 2 pull request → 1 merged")
    }
}
