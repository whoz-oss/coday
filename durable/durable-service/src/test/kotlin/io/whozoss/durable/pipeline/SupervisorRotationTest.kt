package io.whozoss.durable.pipeline

import io.whozoss.durable.agentos.AgentOsCases
import io.whozoss.durable.agentos.CaseEventView
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SupervisorCaseState
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.support.FakeAgentOsCases
import io.whozoss.durable.support.InMemoryIncidentRepository
import io.whozoss.durable.support.InMemorySupervisorCaseRepository
import io.whozoss.durable.support.InMemorySweepRepository
import io.whozoss.durable.support.InMemoryWatchRepository
import io.whozoss.durable.support.MutableClock
import io.whozoss.durable.support.PostMode
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The renewal of the supervisor case: when, how, and what never happens (a duplicate post, a rotation over a human, a lost request). */
class SupervisorRotationTest {
    private val now = Instant.parse("2026-01-01T10:00:00Z")
    private val clock = MutableClock(now)
    private val watches = InMemoryWatchRepository()
    private val incidents = InMemoryIncidentRepository()
    private val sweeps = InMemorySweepRepository()
    private val agentOs = FakeAgentOsCases()
    private val store = InMemorySupervisorCaseRepository()
    private val watch = Watch(
        id = "w1", name = "Bugs", namespaceId = "ns", owner = "alice", createdAt = now, updatedAt = now,
        actions = WatchActions(mode = WatchMode.FIX),
    ).also { watches.save(it) }
    private val base = UUID.nameUUIDFromBytes("durable-supervisor|w1".toByteArray()).toString()
    private fun generation(n: Int) = SupervisorHandoff.generationCaseId(base, n)

    private fun service(
        ratio: Double = 0.6,
        fallback: Int = 1000,
        itemsChars: Int = 2500,
        humanChars: Int = 2500,
        repo: InMemorySupervisorCaseRepository? = store,
    ): RunSequencingService {
        val properties = DurableProperties(
            supervisor = DurableProperties.Supervisor(
                agent = "Supervisor",
                rotation = DurableProperties.Rotation(ratio, fallback, itemsChars, humanChars),
            ),
        )
        return RunSequencingService(properties, watches, incidents, sweeps, agentOs, clock, settings = DurableSettingsService(properties), caseStates = repo)
    }

    private fun item(key: String, title: String = "Export fails") = incidents.save(
        WorkItem(
            id = "id-$key", watchId = "w1", fingerprint = "jira:$key", sourceKind = SourceKind.JIRA, title = "[$key] $title",
            externalKey = key, jiraKey = key, category = IncidentCategory.CODE, critical = true, status = IncidentStatus.TICKETED,
            firstSeen = now, lastSeen = now, createdAt = now, updatedAt = now,
        ),
    )

    private fun events(caseId: String) = agentOs.cases.getValue(caseId).events

    /** The agent of [caseId] finished a turn that used [used] of a 1000 token window: the case is idle and sized. */
    private fun finishTurn(caseId: String, used: Long) {
        agentOs.respond(caseId, "Understood.")
        events(caseId) += CaseEventView(id = "af-${events(caseId).size}", type = "AgentFinishedEvent", contextTokens = used, contextWindow = 1000)
    }

    private fun firstTurn(supervisor: RunSequencingService, used: Long = 700, text: String = "hello supervisor") {
        assertTrue(supervisor.message("w1", text, "follow-up").posted)
        finishTurn(base, used)
    }

    // ---------------------------------------------------------------------------------------------
    // When it renews
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `above the ratio the next message opens generation 1 with a handoff, the old case stays intact and is not killed`() {
        item("A-1")
        val supervisor = service()
        firstTurn(supervisor)

        val sent = supervisor.message("w1", "what about A-1?", "follow-up")

        assertTrue(sent.posted)
        val state = store.find(base)!!
        assertEquals(1, state.generation)
        assertEquals(generation(1), state.caseId)
        assertEquals(listOf(base), state.previousCaseIds)
        assertNull(state.pending)
        // The handoff and the message are ONE post in the new case; the old case got nothing more and was not killed.
        val posted = agentOs.landed(generation(1)).single()
        assertTrue(posted.startsWith("@Supervisor ${SupervisorHandoff.marker(base, 1)}"), posted)
        assertContains(posted, "A-1 TICKETED")
        assertContains(posted, "hello supervisor")
        assertContains(posted, "what about A-1?")
        assertContains(posted, base)
        assertContains(posted, "ReadCase")
        assertEquals(1, agentOs.landed(base).size)
        assertTrue(agentOs.kills.isEmpty())
        // Same parent and owner as the old case.
        assertEquals(agentOs.cases.getValue(base).parentCaseId, agentOs.cases.getValue(generation(1)).parentCaseId)
        assertEquals("alice", agentOs.cases.getValue(generation(1)).owner)
        // The feed only reads: it points at the new case, nothing was written by it.
        val version = store.find(base)!!.version
        assertEquals(generation(1), supervisor.feed("w1").caseId)
        assertEquals(version, store.find(base)!!.version)
    }

    @Test
    fun `below the ratio, with the renewal disabled, or without a store, the case is the legacy one`() {
        firstTurn(service(), used = 300)
        service().message("w1", "again", "follow-up")
        assertNull(store.find(base))
        assertEquals(2, agentOs.landed(base).size)

        finishTurn(base, 900)
        service(ratio = 0.0).message("w1", "disabled", "follow-up")
        service(repo = null).message("w1", "no store", "follow-up")
        assertNull(store.find(base))
        assertEquals(4, agentOs.landed(base).size)
        assertFalse(agentOs.cases.containsKey(generation(1)))
    }

    @Test
    fun `the event count is only a fallback when the case has no context metrics`() {
        val supervisor = service(fallback = 6)
        supervisor.message("w1", "one", "follow-up")
        agentOs.respond(base, "ok")
        agentOs.respond(base, "ok again")
        // 7 events, no metrics: renewed.
        supervisor.message("w1", "two", "follow-up")
        assertEquals(generation(1), store.find(base)!!.caseId)
    }

    @Test
    fun `a low metric wins over a large event count`() {
        val supervisor = service(fallback = 6)
        supervisor.message("w1", "one", "follow-up")
        finishTurn(base, 100)
        repeat(5) { agentOs.respond(base, "more") }
        supervisor.message("w1", "two", "follow-up")
        assertNull(store.find(base))
        assertEquals(2, agentOs.landed(base).size)
    }

    // ---------------------------------------------------------------------------------------------
    // When it never renews
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a running or pending turn, an open question, an open confirmation or unreadable events never renew`() {
        val supervisor = service()
        firstTurn(supervisor)

        // RUNNING (a turn is in progress)
        events(base) += CaseEventView(id = "st-r", type = "CaseStatusEvent", status = "RUNNING")
        supervisor.message("w1", "while running", "follow-up")
        assertNull(store.find(base))
        // PENDING
        finishTurn(base, 700)
        events(base) += CaseEventView(id = "st-p", type = "CaseStatusEvent", status = "PENDING")
        supervisor.message("w1", "while pending", "follow-up")
        assertNull(store.find(base))
        // Open question
        finishTurn(base, 700)
        agentOs.ask(base, "Which one?")
        supervisor.message("w1", "with a question", "follow-up")
        assertNull(store.find(base))
        // Open confirmation
        events(base) += CaseEventView(id = "q-x", type = "AnswerEvent", questionId = events(base).first { it.type == "QuestionEvent" }.id, text = "A")
        events(base) += CaseEventView(id = "pc-1", type = "PendingConfirmationEvent", toolName = "X__stop_watch")
        events(base) += CaseEventView(id = "st-i", type = "CaseStatusEvent", status = "IDLE")
        supervisor.message("w1", "with a confirmation", "follow-up")
        assertNull(store.find(base))
        // Everything is resolved, but the events cannot be read
        events(base) += CaseEventView(id = "cr", type = "ConfirmationResolvedEvent", pendingEventId = "pc-1", confirmed = true)
        events(base) += CaseEventView(id = "st-j", type = "CaseStatusEvent", status = "IDLE")
        agentOs.eventsFail = true
        supervisor.message("w1", "cannot read", "follow-up")
        assertNull(store.find(base))
        agentOs.eventsFail = false
        // Nothing blocks any more (the last turn is over): now it renews.
        events(base) += CaseEventView(id = "st-k", type = "CaseStatusEvent", status = "IDLE")
        supervisor.message("w1", "now", "follow-up")
        assertEquals(generation(1), store.find(base)!!.caseId)
    }

    @Test
    fun `a human answer stays in the case where the question lives, even above the ratio`() {
        val supervisor = service()
        firstTurn(supervisor)
        agentOs.ask(base, "Which workflow?")
        val questionId = events(base).first { it.type == "QuestionEvent" }.id!!

        val answered = supervisor.message("w1", "bug-fix", "follow-up", answerToEventId = questionId)

        assertTrue(answered.posted)
        assertNull(store.find(base))
        assertEquals(base, agentOs.cases.entries.single { e -> e.value.events.any { it.type == "AnswerEvent" } }.key)
    }

    @Test
    fun `a human answer is not redirected when the events cannot be read, nor while a renewal is pending`() {
        val supervisor = service()
        firstTurn(supervisor)
        agentOs.ask(base, "Which workflow?")
        val questionId = events(base).first { it.type == "QuestionEvent" }.id!!
        agentOs.eventsFail = true

        val answered = supervisor.message("w1", "bug-fix", "follow-up", answerToEventId = questionId)

        assertTrue(answered.posted)
        assertNull(store.find(base))
        assertTrue(events(base).any { it.type == "AnswerEvent" && it.questionId == questionId })
        assertFalse(agentOs.cases.containsKey(generation(1)))

        // Same with a renewal pending: the answer goes to the case of its question, the pointer and the pending state are untouched.
        agentOs.eventsFail = false
        store.save(SupervisorCaseState(baseCaseId = base, caseId = base, pending = io.whozoss.durable.domain.PendingRotation(1, generation(1), "m", "c", null, now)))
        supervisor.message("w1", "bug-fix again", "follow-up", answerToEventId = questionId)
        assertEquals(base, store.find(base)!!.caseId)
        assertNotNull(store.find(base)!!.pending)
        assertEquals(2, events(base).count { it.type == "AnswerEvent" })
    }

    @Test
    fun `a sweep wakeup is skipped while the case is busy and does not renew, then renews when idle`() {
        val sweep = io.whozoss.durable.domain.Sweep(
            id = "sw-1", watchId = "w1", slot = "s", trigger = io.whozoss.durable.domain.SweepTrigger.AGENT,
            status = io.whozoss.durable.domain.SweepStatus.COMPLETED, createdAt = now, updatedAt = now, endedAt = now,
        )
        val every = watch.copy(actions = watch.actions.copy(supervisorWakeup = io.whozoss.durable.domain.SupervisorWakeup.EVERY_SWEEP))
        val supervisor = service()
        supervisor.message("w1", "hello", "follow-up") // RUNNING
        assertFalse(supervisor.onSweepCompleted(every, sweep, emptyList()))
        assertNull(store.find(base))

        finishTurn(base, 800)
        assertTrue(supervisor.onSweepCompleted(every, sweep, emptyList()))
        assertEquals(generation(1), store.find(base)!!.caseId)
        assertContains(agentOs.landed(generation(1)).single(), "[durable-sweep:sw-1]")
    }

    // ---------------------------------------------------------------------------------------------
    // Failures: a post is never repeated when its outcome is unknown
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a handoff AgentOS refused before storing it is retried and renews at the next message`() {
        val supervisor = service()
        firstTurn(supervisor)
        agentOs.postMode = PostMode.REFUSED

        val refused = supervisor.message("w1", "first try", "follow-up")

        assertFalse(refused.posted)
        val state = store.find(base)!!
        assertNull(state.pending)
        assertEquals(base, state.caseId)
        agentOs.postMode = PostMode.OK
        assertTrue(supervisor.message("w1", "second try", "follow-up").posted)
        assertEquals(generation(1), store.find(base)!!.caseId)
        assertEquals(1, agentOs.landed(generation(1)).size)
    }

    @Test
    fun `a new case that cannot be opened leaves the old case in use`() {
        val supervisor = service()
        firstTurn(supervisor)
        agentOs.openRefused += generation(1)

        val sent = supervisor.message("w1", "next", "follow-up")

        // The renewal is skipped, nothing is pending, and the message goes to the case that works.
        assertTrue(sent.posted)
        assertNull(store.find(base))
        assertEquals(2, agentOs.landed(base).size)
        assertFalse(agentOs.cases.containsKey(generation(1)))
    }

    @Test
    fun `an ambiguous post that landed moves the pointer without posting again`() {
        val supervisor = service()
        firstTurn(supervisor)
        agentOs.postMode = PostMode.LANDS_THEN_TIMEOUT

        val sent = supervisor.message("w1", "landed", "follow-up")

        assertTrue(sent.posted)
        assertEquals(generation(1), store.find(base)!!.caseId)
        assertNull(store.find(base)!!.pending)
        assertEquals(1, agentOs.landed(generation(1)).size)
        assertEquals(1, agentOs.postAttempts.count { it.first == generation(1) })
    }

    @Test
    fun `an ambiguous post that is not found stays pending, is never posted again even after a restart, and is settled once its marker shows`() {
        val supervisor = service()
        firstTurn(supervisor)
        agentOs.postMode = PostMode.LOST_TIMEOUT

        val lost = supervisor.message("w1", "must not be lost", "follow-up")

        assertFalse(lost.posted)
        val pending = store.find(base)!!.pending!!
        assertEquals(generation(1), pending.newCaseId)
        assertContains(pending.content, "must not be lost")
        assertEquals(base, store.find(base)!!.caseId)
        assertEquals(1, agentOs.postAttempts.count { it.first == generation(1) })

        // Later messages (the same service, then a restarted one) refuse explicitly and post nothing, to either case.
        agentOs.postMode = PostMode.OK
        val attempts = agentOs.postAttempts.size
        val again = supervisor.message("w1", "next one", "follow-up")
        assertFalse(again.posted)
        assertContains(again.reply, "not confirmed")
        val restarted = service()
        assertFalse(restarted.message("w1", "after restart", "follow-up").posted)
        assertEquals(attempts, agentOs.postAttempts.size)
        assertNotNull(store.find(base)!!.pending)

        // The post did land after all: its marker shows in the new case. The pointer moves and the new message goes to the new case.
        events(generation(1)) += CaseEventView(id = "late", type = "MessageEvent", role = "USER", text = pending.content)
        events(generation(1)) += CaseEventView(id = "late-idle", type = "CaseStatusEvent", status = "IDLE")
        // The human retries the SAME request: it is already inside the handoff, so it is not posted a second time.
        assertTrue(restarted.message("w1", "must not be lost", "follow-up").posted)
        assertEquals(generation(1), store.find(base)!!.caseId)
        assertEquals(1, agentOs.postAttempts.count { it.first == generation(1) })
        assertEquals(1, agentOs.landed(generation(1)).size)
        // A different message goes to the new case.
        assertTrue(restarted.message("w1", "after the marker", "follow-up").posted)
        val settled = store.find(base)!!
        assertNull(settled.pending)
        assertEquals(generation(1), settled.caseId)
        assertTrue(agentOs.landed(generation(1)).any { "after the marker" in it })
    }

    @Test
    fun `a restarted service reads the stored pointer`() {
        val supervisor = service()
        firstTurn(supervisor)
        supervisor.message("w1", "renew", "follow-up")

        val restarted = service()

        assertEquals(generation(1), restarted.feed("w1").caseId)
    }

    @Test
    fun `two writers at once renew once`() {
        val supervisor = service()
        firstTurn(supervisor)
        val threads = listOf("left", "right").map { text -> Thread { supervisor.message("w1", text, "follow-up") } }

        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertEquals(1, store.find(base)!!.generation)
        assertEquals(1, agentOs.landed(base).size)
        assertEquals(2, agentOs.landed(generation(1)).size)
        assertEquals(1, agentOs.landed(generation(1)).count { SupervisorHandoff.PREFIX in it })
    }

    // ---------------------------------------------------------------------------------------------
    // The handoff
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a second renewal chains the cases and does not copy the previous handoff as a user message`() {
        val supervisor = service()
        firstTurn(supervisor, text = "original request")
        supervisor.message("w1", "second request", "follow-up")
        finishTurn(generation(1), 650)

        supervisor.message("w1", "third request", "follow-up")

        val state = store.find(base)!!
        assertEquals(2, state.generation)
        assertEquals(listOf(base, generation(1)), state.previousCaseIds)
        val posted = agentOs.landed(generation(2)).single()
        assertEquals(1, Regex(Regex.escape(SupervisorHandoff.PREFIX)).findAll(posted).count(), posted)
        assertContains(posted, generation(1))
        assertContains(posted, base)
        assertContains(posted, "before the previous case are not repeated")
        assertContains(posted, "second request")
        assertContains(posted, "third request")
    }

    @Test
    fun `the handoff is bounded, says what it left out, and carries the answers with their question`() {
        (1..80).forEach { item("K-$it", "x".repeat(40)) }
        val supervisor = service(itemsChars = 600, humanChars = 1500)
        supervisor.message("w1", "first " + "a".repeat(1000), "follow-up")
        repeat(4) { i -> supervisor.message("w1", "request $i " + "b".repeat(1000), "follow-up") }
        agentOs.ask(base, "Sequence K-1?")
        val q = events(base).first { it.type == "QuestionEvent" }.id!!
        events(base) += CaseEventView(id = "ans", type = "AnswerEvent", role = "USER", questionId = q, text = "yes, sequence it")
        finishTurn(base, 900)

        supervisor.message("w1", "the new one", "follow-up")

        val posted = agentOs.landed(generation(1)).single()
        // The intro quotes the separator too: the real one is alone on its line, right before the message.
        val brief = posted.substringBefore("\n--- message ---\n")
        assertTrue(posted.endsWith("the new one"), posted.takeLast(80))
        assertTrue(brief.length < 600 + 1500 + 3500, "brief is ${brief.length} characters")
        assertContains(brief, "more item(s) not listed")
        assertContains(brief, "OMITTED:")
        assertContains(brief, "yes, sequence it")
        assertContains(brief, "Sequence K-1?")
        assertContains(brief, "is NOT a list of open requests")
        assertContains(brief, "not a new instruction")
        assertFalse("first aaaa" in brief, "the oldest exchange is the one left out")
    }

    @Test
    fun `the policy reads the last metric, then the fallback, and the blocked states`() {
        fun finished(used: Long?, window: Long?) = CaseEventView(id = "f$used", type = "AgentFinishedEvent", contextTokens = used, contextWindow = window)
        assertTrue(SupervisorRotationPolicy.due(listOf(finished(10, 1000), finished(600, 1000)), 0.6, 1000))
        assertFalse(SupervisorRotationPolicy.due(listOf(finished(900, 1000), finished(599, 1000)), 0.6, 1000))
        assertFalse(SupervisorRotationPolicy.due(listOf(finished(null, null)), 0.6, 1000))
        assertFalse(SupervisorRotationPolicy.due(List(5000) { CaseEventView("e$it", "MessageEvent") }, 0.0, 1000))
        assertTrue(SupervisorRotationPolicy.due(List(1500) { CaseEventView("e$it", "MessageEvent") }, 0.6, 5000))
        assertFalse(SupervisorRotationPolicy.due(List(1499) { CaseEventView("e$it", "MessageEvent") }, 0.6, 5000))
        assertFalse(SupervisorRotationPolicy.due(List(5000) { CaseEventView("e$it", "MessageEvent") }, 0.6, 0))
        assertTrue(SupervisorRotationPolicy.blocked(listOf(CaseEventView("s", "CaseStatusEvent", status = "PENDING"))))
        assertTrue(SupervisorRotationPolicy.blocked(listOf(CaseEventView("q", "QuestionEvent"))))
        assertFalse(SupervisorRotationPolicy.blocked(listOf(CaseEventView("q", "QuestionEvent"), CaseEventView("a", "AnswerEvent", questionId = "q"))))
        assertEquals(AgentOsCases.MAX_EVENTS, 2000)
    }
}
