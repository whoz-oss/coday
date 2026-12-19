package io.whozoss.durable.slack

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.FeedbackAnswer
import io.whozoss.durable.domain.FeedbackClass
import io.whozoss.durable.domain.FeedbackConfidence
import io.whozoss.durable.domain.FeedbackDecision
import io.whozoss.durable.domain.FeedbackState
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchSchedule
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.pipeline.FeedbackTriagePolicy
import io.whozoss.durable.pipeline.SourceAdapters
import io.whozoss.durable.pipeline.SweepService
import io.whozoss.durable.pipeline.TriagePolicies
import io.whozoss.durable.pipeline.WatchService
import io.whozoss.durable.support.FakeAppTools
import io.whozoss.durable.support.FakeFactory
import io.whozoss.durable.support.FakeJudge
import io.whozoss.durable.support.FakeTickets
import io.whozoss.durable.support.FlakyNotifier
import io.whozoss.durable.support.InMemoryCheckpointRepository
import io.whozoss.durable.support.InMemoryIncidentRepository
import io.whozoss.durable.support.InMemoryJudgeLedger
import io.whozoss.durable.support.InMemorySweepRepository
import io.whozoss.durable.support.InMemoryWatchRepository
import io.whozoss.durable.support.MutableClock
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The feedback channel, lot 1: read only, every root message of a person is an item, nothing is written anywhere, the judge is never called. */
class SlackChannelTest {
    private val start: Instant = Instant.parse("2026-12-01T10:00:00Z")
    private val clock = MutableClock(start)
    private val properties = DurableProperties()
    private val tool = "${properties.slack.integration}__${SlackReader.HISTORY_TOOL}"
    private val json: ObjectMapper = ObjectMapper()

    /** The channel: messages as Slack stores them; the fake answers `conversations.history` like Slack (newest first, `oldest` and `latest` excluded, pages). */
    private val messages = mutableListOf<Map<String, Any?>>()
    private var slackError: String? = null
    private val tools = FakeAppTools { name, payload ->
        check(name == tool) { "unexpected tool $name" }
        slackError?.let { return@FakeAppTools AppToolResult(true, json.writeValueAsString(mapOf("ok" to false, "error" to it))) }
        val oldest = (payload["oldest"] as String?)?.let { BigDecimal(it) }
        val latest = (payload["latest"] as String?)?.let { BigDecimal(it) }
        val limit = payload["limit"] as Int
        val offset = (payload["cursor"] as String?)?.removePrefix("p")?.toInt() ?: 0
        val all = messages.filter { m -> BigDecimal(m["ts"] as String).let { (oldest == null || it > oldest) && (latest == null || it < latest) } }.sortedByDescending { BigDecimal(it["ts"] as String) }
        val page = all.drop(offset).take(limit)
        val more = offset + limit < all.size
        AppToolResult(
            true,
            json.writeValueAsString(
                mapOf("ok" to true, "messages" to page, "has_more" to more, "response_metadata" to mapOf("next_cursor" to if (more) "p${offset + limit}" else "")),
            ),
        )
    }

    private fun ts(minutes: Long, micros: Long = 0) = SlackChannelAdapter.tsOf(start.plus(Duration.ofMinutes(minutes)).plusNanos(micros * 1000))

    private fun post(minutes: Long, text: String, user: String? = "U111", extra: Map<String, Any?> = emptyMap(), micros: Long = 0): String {
        val ts = ts(minutes, micros)
        messages += mapOf("type" to "message", "ts" to ts, "text" to text) + (user?.let { mapOf("user" to it) } ?: emptyMap()) + extra
        return ts
    }

    private val watches = InMemoryWatchRepository()
    private val incidents = InMemoryIncidentRepository()
    private val judge = FakeJudge()
    private val notifier = FlakyNotifier()
    private val factory = FakeFactory()
    private val tickets = FakeTickets()
    private val adapter = SlackChannelAdapter(SlackReader(properties, tools))
    private val service = SweepService(
        watches, InMemorySweepRepository(), incidents, InMemoryCheckpointRepository(), InMemoryJudgeLedger(), SourceAdapters(listOf(adapter)),
        TriagePolicies(listOf(FeedbackTriagePolicy(incidents, judge))), notifier, factory, tickets,
        jacksonObjectMapper().registerModule(JavaTimeModule()), clock, properties,
    )

    private fun watch() = Watch(
        id = "w1", name = "Feedback", namespaceId = "ns", owner = "alice@example.com",
        origin = WatchOrigin(SourceKind.SLACK_CHANNEL, "https://acme.slack.com/archives/C0FEEDBACK", "Slack channel"),
        sources = listOf(
            io.whozoss.durable.domain.WatchSource(
                id = "slack-c0feedback", kind = SourceKind.SLACK_CHANNEL, title = "Slack channel C0FEEDBACK", query = "C0FEEDBACK",
                config = mapOf(SlackChannelAdapter.WORKSPACE to "acme.slack.com"),
            ),
        ),
        schedule = WatchSchedule(everyMinutes = 15),
        actions = WatchActions(mode = WatchMode.ALERT, slackChannel = "#durable-internal"),
        status = WatchStatus.ACTIVE, createdAt = start, updatedAt = start,
    ).also { watches.save(it) }

    private fun cursor() = watches.findById("w1")!!.sources.single().cursor

    private fun sweep(minutes: Long) = run { clock.now = start.plus(Duration.ofMinutes(minutes)); service.run("w1", SweepTrigger.AGENT) }

    @Test
    fun `links and references are parsed without any read, anything else is not a Slack channel`() {
        assertEquals(SlackChannelAdapter.ChannelRef("C0123ABCD", "acme.slack.com"), SlackChannelAdapter.parse("https://acme.slack.com/archives/C0123ABCD"))
        assertEquals("C0123ABCD", SlackChannelAdapter.parse("https://acme.slack.com/archives/C0123ABCD/p1700000000000200")?.id)
        assertEquals(SlackChannelAdapter.ChannelRef("C0123ABCD", null), SlackChannelAdapter.parse("https://app.slack.com/client/T0AAA/C0123ABCD"))
        assertEquals("C0123ABCD", SlackChannelAdapter.parse("slack:#c0123abcd")?.id)
        listOf("#feedback", "C0123ABCD", "http://acme.slack.com/archives/C0123ABCD", "https://evil.com/archives/C0123ABCD", "https://acme.slack.com/team/U1")
            .forEach { assertNull(SlackChannelAdapter.parse(it), it) }
        assertEquals(start, SlackChannelAdapter.instantOf(SlackChannelAdapter.tsOf(start)))
        assertTrue(tools.calls.isEmpty())
    }

    @Test
    fun `each root message of a person is an item, scrubbed, and nothing is written anywhere`() {
        watch()
        post(-60, "Old message, before the watch: history, never treated")
        val bug = post(5, "Export fails for client@acme.com\nsteps: open the report, click export", extra = mapOf("reply_count" to 2, "latest_reply" to ts(7)))
        post(6, "a reply in the thread", extra = mapOf("thread_ts" to bug))
        post(7, "durable says hello", user = null, extra = mapOf("bot_id" to "B1"))
        post(8, "<@U222> has joined the channel", user = "U222", extra = mapOf("subtype" to "channel_join"))
        post(9, "Could we filter by date?", user = "U333", extra = mapOf("subtype" to "file_share", "files" to listOf(mapOf("id" to "F1"))))
        clock.now = start.plus(Duration.ofMinutes(15))

        sweep(30)

        val items = incidents.items.values.sortedBy { it.firstSeen }
        assertEquals(listOf("Export fails for <email>", "Could we filter by date?"), items.map { it.title }, "${items.map { it.title }}")
        val first = items.first()
        assertEquals("slack:C0FEEDBACK:$bug", first.fingerprint)
        assertEquals(IncidentStatus.DETECTED, first.status)
        assertTrue(first.samples.single().message.contains("steps: open the report"))
        assertTrue("client@acme.com" !in first.samples.single().message)
        assertEquals("U111", first.attributes["author"])
        assertEquals(2, first.attributes["replyCount"])
        assertEquals("https://acme.slack.com/archives/C0FEEDBACK/p${bug.replace(".", "")}", first.attributes["url"])
        assertTrue(items.none { it.critical })
        assertEquals(items.map { it.fingerprint }.toSet(), judge.feedbackAsked.map { it.fingerprint }.toSet(), "each message asked to the judge")
        assertTrue(items.all { FeedbackState.of(it.attributes) == null }, "the judge could not answer: no triage")
        assertTrue(notifier.sent.isEmpty(), "nothing told, the feedback channel included: ${notifier.sent}")
        assertTrue(tickets.created.isEmpty() && factory.starts.isEmpty())
        assertTrue(tools.calls.all { it.second == tool }, "only the read operation")
        assertEquals(SlackChannelAdapter.tsOf(start), tools.calls.first().third["oldest"], "the first sweep starts at the creation of the watch")
    }

    @Test
    fun `the cursor follows the newest message read, never skips any, and a message read again is the same item`() {
        watch()
        post(5, "first")
        sweep(30)
        val newest = ts(5)
        post(20, "second")
        sweep(45)
        assertEquals(newest, tools.calls.last().third["oldest"], "read from the newest message seen")
        assertEquals(2, incidents.items.size)

        // A burst larger than one sweep: the newest 200 are read, the 30 older ones by the next sweep, read backwards.
        val burst = SlackChannelAdapter.MAX_MESSAGES + 30L
        (1..burst).forEach { post(50, "burst $it", user = "U$it", micros = it) }
        assertNotNull(sweep(60))
        assertEquals(2 + SlackChannelAdapter.MAX_MESSAGES, incidents.items.size)
        assertEquals("B:${ts(20)}:${ts(50, 31)}:${ts(50, burst)}", cursor(), "backfill: the window still unread, and the newest seen")
        post(65, "meanwhile")
        val reads = tools.calls.size
        sweep(75)
        assertEquals(ts(50, 31), tools.calls[reads].third["latest"], "the backfill reads below what was read")
        assertEquals((2 + burst).toInt(), incidents.items.size, "nothing lost")
        assertEquals(ts(50, burst), cursor(), "backfill done: back to the newest seen")
        sweep(90)
        assertEquals((3 + burst).toInt(), incidents.items.size, "what was posted during the backfill comes next")
        assertEquals(ts(65), cursor())
        assertEquals(incidents.items.size, incidents.items.values.map { it.fingerprint }.distinct().size, "no item twice")
    }

    @Test
    fun `the judge classifies, the rules decide, and nothing is written, only sure noise is muted, in durable`() {
        watch()
        val said = mapOf(
            "Export fails with a 500" to FeedbackAnswer(FeedbackClass.BUG, FeedbackConfidence.HIGH, 0.93),
            "Could we filter by date?" to FeedbackAnswer(FeedbackClass.EVOLUTION, FeedbackConfidence.LOW, 0.45),
            "How do I share a report?" to FeedbackAnswer(FeedbackClass.QUESTION, FeedbackConfidence.MEDIUM, 0.6),
            "thanks team!" to FeedbackAnswer(FeedbackClass.NOISE, FeedbackConfidence.HIGH, 0.95),
            "hmm" to FeedbackAnswer(FeedbackClass.NOISE, FeedbackConfidence.LOW, 0.4),
        )
        judge.feedbackAnswer = { said[it.title] }
        said.keys.forEachIndexed { i, text -> post(i + 1L, text, user = "U$i") }

        sweep(30)

        val byTitle = incidents.items.values.associateBy { it.title }
        fun state(title: String) = FeedbackState.of(byTitle.getValue(title).attributes)!!
        assertEquals(FeedbackDecision.TICKET, state("Export fails with a 500").decision)
        assertEquals(FeedbackDecision.TICKET_DOUBTFUL, state("Could we filter by date?").decision)
        assertEquals(FeedbackDecision.ANSWER, state("How do I share a report?").decision)
        assertEquals(FeedbackDecision.MUTE, state("thanks team!").decision)
        assertEquals(FeedbackDecision.ANSWER, state("hmm").decision, "unsure noise is answered, not muted")
        assertEquals(IncidentStatus.MUTED, byTitle.getValue("thanks team!").status)
        assertEquals(said.keys - "thanks team!", byTitle.values.filter { it.status == IncidentStatus.DETECTED }.map { it.title }.toSet())
        assertEquals(FeedbackClass.BUG, state("Export fails with a 500").classification)
        assertEquals(0.93, state("Export fails with a 500").probability)
        assertTrue(byTitle.values.all { it.verdicts.single().command == "feedback" })
        assertTrue(byTitle.values.none { it.critical })
        assertTrue(notifier.sent.isEmpty() && tickets.created.isEmpty() && factory.starts.isEmpty())
        assertTrue(tools.calls.all { it.second == tool }, "only the read operation")

        // Read again or not, a triaged message is never asked about again.
        val asked = judge.feedbackAsked.size
        sweep(45)
        assertEquals(asked, judge.feedbackAsked.size)
    }

    @Test
    fun `a message the judge could not triage is asked about again at the next sweeps, though the channel is not read again`() {
        watch()
        post(5, "Export fails")
        sweep(30)
        val item = incidents.items.values.single()
        assertNull(FeedbackState.of(item.attributes))
        assertEquals(IncidentStatus.DETECTED, item.status)

        judge.feedbackAnswer = { FeedbackAnswer(FeedbackClass.BUG, FeedbackConfidence.MEDIUM, 0.7) }
        sweep(45)
        assertEquals(ts(5), tools.calls.last().third["oldest"], "the channel is read from its cursor: the message is not in it")
        val triaged = incidents.items.getValue(item.id)
        assertEquals(FeedbackDecision.TICKET, FeedbackState.of(triaged.attributes)!!.decision)
        assertEquals(1, incidents.items.size)
        assertEquals(2, judge.feedbackAsked.size)
        assertEquals(item.samples, triaged.samples, "the message is the same")
    }

    @Test
    fun `while the judge is off nothing is asked again, and an item stays untriaged`() {
        val off = FakeJudge(enabled = false)
        val policy = FeedbackTriagePolicy(incidents, off)
        watch()
        post(5, "Export fails")
        sweep(30)
        val known = policy.dedupe(emptyList(), watches.findById("w1")!!, io.whozoss.durable.judge.JudgeScope("s"))
        assertTrue(known.candidates.isEmpty())
        val retried = FeedbackTriagePolicy(incidents, judge).dedupe(emptyList(), watches.findById("w1")!!, io.whozoss.durable.judge.JudgeScope("s"))
        assertEquals(listOf(incidents.items.values.single().id), retried.candidates.map { it.incidentId })
    }

    @Test
    fun `the rules of the design note, whatever the judge says`() {
        val expected = mapOf(
            (FeedbackClass.NOISE to FeedbackConfidence.HIGH) to FeedbackDecision.MUTE,
            (FeedbackClass.NOISE to FeedbackConfidence.MEDIUM) to FeedbackDecision.ANSWER,
            (FeedbackClass.NOISE to FeedbackConfidence.LOW) to FeedbackDecision.ANSWER,
            (FeedbackClass.QUESTION to FeedbackConfidence.HIGH) to FeedbackDecision.ANSWER,
            (FeedbackClass.QUESTION to FeedbackConfidence.LOW) to FeedbackDecision.ANSWER,
            (FeedbackClass.BUG to FeedbackConfidence.HIGH) to FeedbackDecision.TICKET,
            (FeedbackClass.BUG to FeedbackConfidence.MEDIUM) to FeedbackDecision.TICKET,
            (FeedbackClass.BUG to FeedbackConfidence.LOW) to FeedbackDecision.TICKET_DOUBTFUL,
            (FeedbackClass.EVOLUTION to FeedbackConfidence.MEDIUM) to FeedbackDecision.TICKET,
            (FeedbackClass.EVOLUTION to FeedbackConfidence.LOW) to FeedbackDecision.TICKET_DOUBTFUL,
        )
        expected.forEach { (input, decision) -> assertEquals(decision, FeedbackDecision.of(input.first, input.second), "$input") }
    }

    @Test
    fun `a channel the bot cannot read fails with what to do, and is refused at inspect`() {
        slackError = "not_in_channel"
        val error = assertFailsWith<SlackReadException> { adapter.inspect("ns", "alice@example.com", "https://acme.slack.com/archives/C0FEEDBACK") }
        assertContains(error.message!!, "invite the bot in the channel")
        slackError = null
        val found = adapter.inspect("ns", "alice@example.com", "https://acme.slack.com/archives/C0FEEDBACK")
        assertEquals("C0FEEDBACK", found.sources.single().query)
        assertEquals(mapOf(SlackChannelAdapter.WORKSPACE to "acme.slack.com"), found.sources.single().config)
        assertEquals(
            "Mode FIX is not supported",
            WatchService.unsupportedActionReason(SourceKind.SLACK_CHANNEL, WatchMode.FIX)?.take(25),
            "lot 1 is alert-only: no ticket, no run",
        )
    }
}
