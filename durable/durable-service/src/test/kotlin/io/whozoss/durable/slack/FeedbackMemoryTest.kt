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
import io.whozoss.durable.pipeline.FeedbackMemory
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

/** The triagers' corrections kept in coday-memory, and found again for the messages of the other watches of the namespace. */
class FeedbackMemoryTest {
    private val start: Instant = Instant.parse("2026-12-01T10:00:00Z")
    private val clock = MutableClock(start)
    private val properties = DurableProperties()
    private val json: ObjectMapper = ObjectMapper()
    private val history = "${properties.slack.integration}__${SlackReader.HISTORY_TOOL}"

    /** Channel id -> messages; ts -> reactions. */
    private val channels = mutableMapOf<String, MutableList<Map<String, Any?>>>()
    private val reactions = mutableMapOf<String, MutableMap<String, MutableList<String>>>()

    /** A coday-memory: name -> (description, content), active ones only. */
    private val memories = linkedMapOf<String, Pair<String, String>>()
    private var memoryDown = false
    private val memoryCalls = mutableListOf<String>()

    private val tools = FakeAppTools { name, payload ->
        if (name.startsWith("CODAY_MEMORY__")) return@FakeAppTools memory(name.substringAfter("__"), payload)
        if (name != history) return@FakeAppTools AppToolResult(true, json.writeValueAsString(mapOf("ok" to true)))
        val oldest = (payload["oldest"] as String?)?.let { BigDecimal(it) }
        val all = channels[payload["channel"]].orEmpty().filter { oldest == null || BigDecimal(it["ts"] as String) > oldest }
            .sortedByDescending { BigDecimal(it["ts"] as String) }
            .map { m ->
                val r = reactions[m["ts"]]?.map { (n, users) -> mapOf("name" to n, "users" to users, "count" to users.size) }
                if (r.isNullOrEmpty()) m else m + ("reactions" to r)
            }
        AppToolResult(true, json.writeValueAsString(mapOf("ok" to true, "messages" to all, "has_more" to false)))
    }

    @Suppress("UNCHECKED_CAST")
    private fun memory(op: String, payload: Map<String, Any?>): AppToolResult {
        memoryCalls += op
        if (memoryDown) return AppToolResult(false, "", errorType = "UNREACHABLE", errorMessage = "down")
        val body = payload["body"] as Map<String, Any?>?
        return when (op) {
            "memory_read" -> memories[payload["id"]]?.let { AppToolResult(true, json.writeValueAsString(mapOf("name" to payload["id"]))) }
                ?: AppToolResult(false, "", errorType = "HTTP_ERROR", errorMessage = "404")
            "memory_save" -> {
                assertEquals("PREFERENCE", body!!["type"]); assertEquals("ns", body["namespace"])
                memories[body["name"] as String] = body["description"] as String to body["content"] as String
                AppToolResult(true, json.writeValueAsString(mapOf("id" to "m1")))
            }
            "memory_update" -> {
                memories[payload["id"] as String] = body!!["description"] as String to body["content"] as String
                AppToolResult(true, json.writeValueAsString(mapOf("id" to "m2")))
            }
            "memory_invalidate" -> { memories.remove(payload["id"]); AppToolResult(true, "{}") }
            "memory_search" -> AppToolResult(
                true,
                json.writeValueAsString(
                    mapOf("results" to memories.map { (n, m) -> mapOf("name" to n, "description" to m.first, "excerpt" to m.second.take(300)) } +
                        mapOf("name" to "homelab-deploy", "description" to "how to deploy", "excerpt" to "ssh jarvis")),
                ),
            )
            else -> AppToolResult(false, "", errorType = "TOOL_NOT_AVAILABLE")
        }
    }

    private val watches = InMemoryWatchRepository()
    private val incidents = InMemoryIncidentRepository()
    private val judge = FakeJudge()
    private val notifier = FlakyNotifier()
    private val factory = FakeFactory()
    private val reader = SlackReader(properties, tools)
    private val memory = FeedbackMemory(tools)
    private val service = SweepService(
        watches, InMemorySweepRepository(), incidents, InMemoryCheckpointRepository(), InMemoryJudgeLedger(),
        SourceAdapters(listOf(SlackChannelAdapter(reader))),
        TriagePolicies(listOf(FeedbackTriagePolicy(incidents, judge, watches, memory))), notifier, factory, FakeTickets(),
        jacksonObjectMapper().registerModule(JavaTimeModule()), clock, properties,
        feedbackRouting = FeedbackRoutingService(
            properties, FakeAgentOsCases(), SlackThreadReplies(properties, tools), factory, FakeFactorySupervision(), notifier, incidents, clock,
        ),
        feedbackReread = FeedbackRereadService(reader, incidents, notifier, clock, SlackThreadReplies(properties, tools), memory),
    )

    private fun watch(id: String, channel: String, memoryIntegration: String? = "CODAY_MEMORY") = Watch(
        id = id, name = "Feedback $id", namespaceId = "ns", owner = "alice@example.com",
        origin = WatchOrigin(SourceKind.SLACK_CHANNEL, "slack:$channel", "Slack channel"),
        sources = listOf(WatchSource(id = "slack-${channel.lowercase()}", kind = SourceKind.SLACK_CHANNEL, title = "Slack channel $channel", query = channel)),
        schedule = WatchSchedule(everyMinutes = 15),
        actions = WatchActions(
            mode = WatchMode.ALERT, slackChannel = "#durable-internal",
            feedbackRouting = FeedbackRouting(mode = FeedbackRoutingMode.OFF, triagers = listOf("UTRIAGE1"), memoryIntegration = memoryIntegration),
        ),
        status = WatchStatus.ACTIVE, createdAt = start, updatedAt = start,
    ).also { watches.save(it) }

    private fun post(channel: String, minutes: Long, text: String): String {
        val ts = SlackChannelAdapter.tsOf(start.plus(Duration.ofMinutes(minutes)))
        channels.getOrPut(channel) { mutableListOf() } += mapOf("type" to "message", "ts" to ts, "text" to text, "user" to "U111")
        return ts
    }

    private fun react(ts: String, name: String) {
        reactions.getOrPut(ts) { mutableMapOf() }.getOrPut(name) { mutableListOf() } += "UTRIAGE1"
    }

    private fun sweep(watchId: String, minutes: Long) = run { clock.now = start.plus(Duration.ofMinutes(minutes)); service.run(watchId, SweepTrigger.AGENT) }

    private val said = mutableMapOf<String, FeedbackAnswer>()

    init {
        judge.feedbackAnswer = { said[it.title] }
    }

    @Test
    fun `a correction becomes a memory, found again for a like message of another watch, and withdrawn when undone`() {
        watch("w1", "C0FEEDONE")
        watch("w2", "C0FEEDTWO")
        said["Export is slow"] = FeedbackAnswer(FeedbackClass.EVOLUTION, FeedbackConfidence.HIGH, 0.9)
        val ts = post("C0FEEDONE", 5, "Export is slow")
        sweep("w1", 15)
        react(ts, "bug")
        sweep("w1", 30)
        val (description, content) = memories.values.single()
        assertEquals("Slack feedback triage: \"Export is slow\" is BUG, not EVOLUTION", description)
        assertContains(content, "Message: Export is slow")
        assertContains(content, "Why: corrected by a triager (UTRIAGE1)")
        assertTrue(memories.keys.single().startsWith(FeedbackMemory.PREFIX))

        said["Import is slow"] = FeedbackAnswer(FeedbackClass.EVOLUTION, FeedbackConfidence.HIGH, 0.9)
        post("C0FEEDTWO", 35, "Import is slow")
        sweep("w2", 45)
        assertEquals(listOf(FeedbackPrecedent("Export is slow", FeedbackClass.BUG, FeedbackClass.EVOLUTION)), judge.feedbackPrecedents.last())

        reactions[ts]!!.clear()
        react(ts, "question")
        sweep("w1", 60)
        assertContains(memories.values.single().first, "is QUESTION, not EVOLUTION")
        assertEquals(1, memories.size, "updated, not a second memory")

        reactions[ts]!!.clear()
        react(ts, "bulb")
        sweep("w1", 75)
        assertTrue(memories.isEmpty(), "back to the judge's class: withdrawn")
    }

    @Test
    fun `no memory integration, no call, and with memory down the triage and the corrections go on`() {
        watch("w1", "C0FEEDONE", memoryIntegration = null)
        said["Export is slow"] = FeedbackAnswer(FeedbackClass.EVOLUTION, FeedbackConfidence.HIGH, 0.9)
        val ts = post("C0FEEDONE", 5, "Export is slow")
        sweep("w1", 15)
        react(ts, "bug")
        sweep("w1", 30)
        assertTrue(memoryCalls.isEmpty())

        watch("w2", "C0FEEDTWO")
        memoryDown = true
        said["Crash"] = FeedbackAnswer(FeedbackClass.BUG, FeedbackConfidence.HIGH, 0.9)
        val crash = post("C0FEEDTWO", 35, "Crash")
        sweep("w2", 45)
        react(crash, "x")
        sweep("w2", 60)
        assertEquals(FeedbackClass.NOISE, FeedbackState.of(incidents.items.values.single { it.title == "Crash" }.attributes)!!.classification)
        assertTrue(memoryCalls.isNotEmpty())
    }

    @Test
    fun `only the memories durable wrote are read back`() {
        assertEquals(null, FeedbackMemory.parse("homelab-deploy", "is BUG, not EVOLUTION", "Message: x"))
        assertEquals(null, FeedbackMemory.parse("feedback-triage-1", "edited by hand", "Message: x"))
        assertEquals(
            FeedbackPrecedent("Export is slow", FeedbackClass.BUG, FeedbackClass.EVOLUTION),
            FeedbackMemory.parse("feedback-triage-1", "Slack feedback triage: \"Export is slow\" is BUG, not EVOLUTION", "Message: Export is slow\nClass: BUG"),
        )
    }
}
