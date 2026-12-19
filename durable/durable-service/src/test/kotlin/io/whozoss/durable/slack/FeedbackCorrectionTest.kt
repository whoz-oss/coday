package io.whozoss.durable.slack

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.agentos.AgentOsAppTools
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.FeedbackAnswer
import io.whozoss.durable.domain.FeedbackClass
import io.whozoss.durable.domain.FeedbackConfidence
import io.whozoss.durable.domain.FeedbackState
import io.whozoss.durable.domain.FeedbackPrecedent
import io.whozoss.durable.domain.FeedbackRoutePhase
import io.whozoss.durable.domain.FeedbackRouting
import io.whozoss.durable.domain.FeedbackRoutingMode
import io.whozoss.durable.domain.FeedbackRoutingState
import io.whozoss.durable.domain.FeedbackTask
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchSchedule
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.pipeline.FeedbackAnswers
import io.whozoss.durable.pipeline.FeedbackRereadService
import io.whozoss.durable.pipeline.FeedbackRoutingService
import io.whozoss.durable.pipeline.FeedbackTriagePolicy
import io.whozoss.durable.pipeline.SourceAdapters
import io.whozoss.durable.pipeline.SweepService
import io.whozoss.durable.pipeline.TriagePolicies
import io.whozoss.durable.pipeline.WatchService
import io.whozoss.durable.support.FakeAgentOsCases
import io.whozoss.durable.support.FakeAppTools
import io.whozoss.durable.support.FakeFactory
import io.whozoss.durable.support.FakeFactorySupervision
import io.whozoss.durable.factory.FactoryAttempt
import io.whozoss.durable.factory.WorkflowState
import io.whozoss.durable.support.FakeJudge
import io.whozoss.durable.support.FakeTickets
import io.whozoss.durable.support.FlakyNotifier
import io.whozoss.durable.support.InMemoryCheckpointRepository
import io.whozoss.durable.support.InMemoryIncidentRepository
import io.whozoss.durable.support.InMemoryJudgeLedger
import io.whozoss.durable.support.InMemorySweepRepository
import io.whozoss.durable.support.InMemoryWatchRepository
import io.whozoss.durable.support.MutableClock
import io.whozoss.durable.support.PostMode
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The feedback channel, lot 4a: the triagers correct the triage with a reaction on the message, before or after the hand-over. */
class FeedbackCorrectionTest {
    private val start: Instant = Instant.parse("2026-12-01T10:00:00Z")
    private val clock = MutableClock(start)
    private val properties = DurableProperties()
    private val json: ObjectMapper = ObjectMapper()
    private val history = "${properties.slack.integration}__${SlackReader.HISTORY_TOOL}"

    /** The channel, newest first like Slack; reactions by ts. */
    private val messages = mutableListOf<Map<String, Any?>>()
    private val reactions = mutableMapOf<String, MutableMap<String, MutableList<String>>>()
    private var historyFails = false

    private val tools = FakeAppTools { name, payload ->
        if (name != history) return@FakeAppTools AppToolResult(true, json.writeValueAsString(mapOf("ok" to true, "ts" to "1764583200.009999")))
        if (historyFails) return@FakeAppTools AppToolResult(true, json.writeValueAsString(mapOf("ok" to false, "error" to "ratelimited")))
        val oldest = (payload["oldest"] as String?)?.let { BigDecimal(it) }
        val all = messages.filter { oldest == null || BigDecimal(it["ts"] as String) > oldest }
            .sortedByDescending { BigDecimal(it["ts"] as String) }
            .map { m ->
                val r = reactions[m["ts"]]?.map { (n, users) -> mapOf("name" to n, "users" to users, "count" to users.size) }
                if (r.isNullOrEmpty()) m else m + ("reactions" to r)
            }
        AppToolResult(true, json.writeValueAsString(mapOf("ok" to true, "messages" to all, "has_more" to false)))
    }

    private val watches = InMemoryWatchRepository()
    private val incidents = InMemoryIncidentRepository()
    private val judge = FakeJudge()
    private val notifier = FlakyNotifier()
    private val cases = FakeAgentOsCases()
    private val factory = FakeFactory()
    private val reader = SlackReader(properties, tools)
    private val routing = FeedbackRoutingService(
        properties, cases, SlackThreadReplies(properties, tools), factory, FakeFactorySupervision(), notifier, incidents, clock,
    )
    private val service = SweepService(
        watches, InMemorySweepRepository(), incidents, InMemoryCheckpointRepository(), InMemoryJudgeLedger(),
        SourceAdapters(listOf(SlackChannelAdapter(reader))),
        TriagePolicies(listOf(FeedbackTriagePolicy(incidents, judge))), notifier, factory, FakeTickets(),
        jacksonObjectMapper().registerModule(JavaTimeModule()), clock, properties,
        feedbackRouting = routing,
        feedbackReread = FeedbackRereadService(reader, incidents, notifier, clock, SlackThreadReplies(properties, tools)),
    )

    private fun watch(mode: FeedbackRoutingMode = FeedbackRoutingMode.ON, holdMinutes: Int = 30, triagers: List<String> = listOf("UTRIAGE1", "UTRIAGE2")) = Watch(
        id = "w1", name = "Feedback", namespaceId = "ns", owner = "alice@example.com",
        origin = WatchOrigin(SourceKind.SLACK_CHANNEL, "https://acme.slack.com/archives/C0FEEDBACK", "Slack channel"),
        sources = listOf(
            WatchSource(
                id = "slack-c0feedback", kind = SourceKind.SLACK_CHANNEL, title = "Slack channel C0FEEDBACK", query = "C0FEEDBACK",
                config = mapOf(SlackChannelAdapter.WORKSPACE to "acme.slack.com"),
            ),
        ),
        schedule = WatchSchedule(everyMinutes = 15),
        actions = WatchActions(
            mode = WatchMode.ALERT, slackChannel = "#durable-internal",
            feedbackRouting = FeedbackRouting(
                mode = mode, architectAgent = "Architect", jiraProjectKey = "PROD", triagers = triagers, holdMinutes = holdMinutes,
            ),
        ),
        status = WatchStatus.ACTIVE, createdAt = start, updatedAt = start,
    ).also { watches.save(it) }

    private fun post(minutes: Long, text: String, user: String = "U111"): String {
        val ts = SlackChannelAdapter.tsOf(start.plus(Duration.ofMinutes(minutes)))
        messages += mapOf("type" to "message", "ts" to ts, "text" to text, "user" to user)
        return ts
    }

    private fun react(ts: String, name: String, user: String) {
        reactions.getOrPut(ts) { mutableMapOf() }.getOrPut(name) { mutableListOf() } += user
    }

    private fun unreact(ts: String, name: String) {
        reactions[ts]?.remove(name)
    }

    private fun sweep(minutes: Long) = run { clock.now = start.plus(Duration.ofMinutes(minutes)); service.run("w1", SweepTrigger.AGENT) }

    private val said = mutableMapOf<String, FeedbackAnswer>()

    init {
        judge.feedbackAnswer = { said[it.title] }
    }

    private fun item(title: String): WorkItem = incidents.items.values.single { it.title == title }

    private fun triageOf(title: String): FeedbackState = FeedbackState.of(item(title).attributes)!!

    private fun routingOf(title: String): FeedbackRoutingState? = FeedbackRoutingState.of(item(title).attributes)

    private fun sure(cls: FeedbackClass) = FeedbackAnswer(cls, FeedbackConfidence.HIGH, 0.95)

    @Test
    fun `a message waits for the triagers, and a triager's correction decides who gets it`() {
        watch()
        said["Export slow"] = sure(FeedbackClass.BUG)
        val ts = post(5, "Export slow")

        sweep(15)
        assertEquals(FeedbackClass.BUG, triageOf("Export slow").classification)
        assertTrue(factory.starts.isEmpty(), "held for the triagers: nothing handed over yet")

        react(ts, "bulb", "UTRIAGE1")
        sweep(30)
        val st = triageOf("Export slow")
        assertEquals(FeedbackClass.EVOLUTION, st.classification)
        assertEquals(FeedbackState.HUMAN, st.classifiedBy)
        assertEquals(FeedbackClass.BUG, st.judgeClassification)
        assertEquals(FeedbackConfidence.HIGH, st.judgeConfidence)
        assertEquals("UTRIAGE1", st.correctedBy)
        assertFalse(st.correctedLate)
        assertTrue(st.corrected)
        // A correction ends the wait: the evolution goes to the architect at once, no Factory run.
        assertEquals(FeedbackTask.EVOLUTION, routingOf("Export slow")!!.task)
        assertEquals(1, cases.postAttempts.size)
        assertTrue(factory.starts.isEmpty())
        assertEquals(1, judge.feedbackAsked.size, "the judge never classifies it again")
        assertTrue(notifier.sent.none { ":pencil2:" in it.second })
    }

    @Test
    fun `without a correction the message is handed over once the wait is over`() {
        watch()
        said["Crash"] = sure(FeedbackClass.BUG)
        post(5, "Crash")
        sweep(15)
        sweep(30)
        assertTrue(factory.starts.isEmpty(), "35 minutes not passed yet at minute 30")
        sweep(45)
        assertEquals(1, factory.starts.size)
        assertEquals(FeedbackState.JUDGE, triageOf("Crash").classifiedBy)
    }

    @Test
    fun `x mutes, a non-triager or triagers who disagree change nothing, a muted message can be brought back`() {
        watch()
        said["Hello"] = sure(FeedbackClass.NOISE)
        said["Strange"] = sure(FeedbackClass.QUESTION)
        said["Broken"] = sure(FeedbackClass.BUG)
        val hello = post(5, "Hello")
        val strange = post(6, "Strange")
        val broken = post(7, "Broken")
        sweep(15)
        assertEquals(IncidentStatus.MUTED, item("Hello").status)

        react(hello, "bug", "UTRIAGE1")            // the judge muted it, a triager says bug: back to routing
        react(strange, "x", "U999")                // not a triager
        react(broken, "bug", "UTRIAGE1")
        react(broken, "bulb", "UTRIAGE2")          // two triagers disagree
        sweep(30)
        assertEquals(IncidentStatus.DETECTED, item("Hello").status)
        assertEquals(FeedbackClass.BUG, triageOf("Hello").classification)
        assertEquals(1, factory.starts.size, "the corrected message goes at once")
        assertEquals(FeedbackState.JUDGE, triageOf("Strange").classifiedBy)
        assertEquals(FeedbackState.JUDGE, triageOf("Broken").classifiedBy)

        react(strange, "x", "UTRIAGE2")
        sweep(45)
        assertEquals(IncidentStatus.MUTED, item("Strange").status)
        assertNull(routingOf("Strange"))
        assertTrue(cases.postAttempts.isEmpty(), "a muted question is never asked")
    }

    @Test
    fun `a correction after the hand-over undoes nothing, the team is told once`() {
        watch(holdMinutes = 0)
        said["Need CSV"] = sure(FeedbackClass.EVOLUTION)
        val ts = post(5, "Need CSV")
        sweep(15)
        assertEquals(1, cases.postAttempts.size)

        react(ts, "bug", "UTRIAGE2")
        sweep(30)
        val st = triageOf("Need CSV")
        assertEquals(FeedbackClass.BUG, st.classification)
        assertTrue(st.correctedLate)
        assertEquals(FeedbackTask.EVOLUTION, routingOf("Need CSV")!!.task, "the routing goes on")
        assertTrue(factory.starts.isEmpty())
        assertEquals(1, notifier.sent.count { ":pencil2:" in it.second && "a triager says BUG" in it.second })
        sweep(45)
        assertEquals(1, notifier.sent.count { ":pencil2:" in it.second })

        // A triager may change their mind again: the latest class wins.
        unreact(ts, "bug")
        react(ts, "bulb", "UTRIAGE2")
        sweep(60)
        assertEquals(FeedbackClass.EVOLUTION, triageOf("Need CSV").classification)
        assertFalse(triageOf("Need CSV").corrected, "back to what the judge said: a confirmation")
        assertEquals(1, notifier.sent.count { ":pencil2:" in it.second })
    }

    @Test
    fun `the corrections are given to the judge as precedents, and are read even when routing is off`() {
        watch(mode = FeedbackRoutingMode.OFF)
        said["Export slow"] = sure(FeedbackClass.EVOLUTION)
        val ts = post(5, "Export slow")
        sweep(15)
        react(ts, "bug", "UTRIAGE1")
        sweep(30)
        assertEquals(FeedbackClass.BUG, triageOf("Export slow").classification)

        said["Import slow"] = sure(FeedbackClass.EVOLUTION)
        post(35, "Import slow")
        sweep(45)
        assertEquals(listOf(FeedbackPrecedent("Export slow", FeedbackClass.BUG, FeedbackClass.EVOLUTION)), judge.feedbackPrecedents.last())
        assertTrue(judge.feedbackPrecedents.first().isEmpty())
        assertTrue(cases.postAttempts.isEmpty() && factory.starts.isEmpty())
    }

    @Test
    fun `a failed read corrects nothing and the sweep goes on`() {
        watch()
        said["Crash"] = sure(FeedbackClass.BUG)
        val ts = post(5, "Crash")
        sweep(15)
        react(ts, "x", "UTRIAGE1")
        historyFails = true
        val run = sweep(30)
        assertEquals(FeedbackState.JUDGE, triageOf("Crash").classifiedBy)
        assertNotNull(run)
    }

    @Test
    fun `triagers are Slack user ids, on a Slack watch only`() {
        val ok = FeedbackRouting(triagers = listOf("<@U0123ABCD>", "@w0456"))
        assertNull(WatchService.feedbackRoutingInvalid(SourceKind.SLACK_CHANNEL, ok))
        assertEquals("U0123ABCD", WatchService.slackUserId("<@U0123ABCD>"))
        assertContains(WatchService.feedbackRoutingInvalid(SourceKind.SLACK_CHANNEL, FeedbackRouting(triagers = listOf("Bob")))!!, "Slack user ids")
        assertContains(WatchService.feedbackRoutingInvalid(SourceKind.JIRA, FeedbackRouting(triagers = listOf("U0123ABCD")))!!, "only for")
        assertContains(WatchService.feedbackRoutingInvalid(SourceKind.SLACK_CHANNEL, FeedbackRouting(holdMinutes = 5000))!!, "holdMinutes")
    }
}
