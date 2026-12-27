package io.whozoss.factory.adapter.agentos

import com.fasterxml.jackson.databind.ObjectMapper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Integration tests of [AgentOsSseClient] against an in-process AgentOS SSE
 * double ([FakeAgentOsSseServer], JDK `HttpServer`). The double's stream is
 * live-only like the real one: durable history reaches the client through the
 * `reconcile` callback (the REST catch-up), live events through the stream.
 * Timings are shrunk (millisecond backoffs and stall windows) so the scenarios
 * run fast.
 */
class AgentOsSseClientTest {

    private lateinit var server: FakeAgentOsSseServer

    @BeforeEach
    fun startServer() {
        server = FakeAgentOsSseServer()
    }

    @AfterEach
    fun stopServer() {
        server.close()
    }

    private fun client(
        maxReconnects: Int = 3,
        stallTimeoutMs: Long = 150,
        humanWaitTimeoutMs: Long = 5_000,
    ) = AgentOsSseClient(
        baseUrl = server.baseUrl,
        backoffBaseMs = 5,
        backoffMaxMs = 20,
        maxReconnects = maxReconnects,
        stallTimeoutMs = stallTimeoutMs,
        humanWaitTimeoutMs = humanWaitTimeoutMs,
    )

    private fun processedIdsCounter(): Pair<(CaseEventView) -> Unit, ConcurrentHashMap<String, AtomicInteger>> {
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val onEvent: (CaseEventView) -> Unit = { event ->
            counts.computeIfAbsent(event.eventId) { AtomicInteger(0) }.incrementAndGet()
        }
        return onEvent to counts
    }

    @Test
    fun `initial connection before execution never concludes and times out as Indeterminate`() {
        // live-only stream: heartbeats but no durable event, connection held open
        server.enqueue(
            FakeAgentOsSseServer.Script(
                frames = (1..60).map { FakeAgentOsSseServer.heartbeat(delayAfterMs = 25) },
            ),
        )

        val verdict = client(stallTimeoutMs = 1_000).observe(caseId = "case-1", timeoutMs = 300)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).reason)
            .isEqualTo(VerdictDeriver.OBSERVATION_TIMEOUT)
    }

    @Test
    fun `connection after start derives a non-authoritative Indeterminate from RUNNING then IDLE with an agent message`() {
        val (onEvent, counts) = processedIdsCounter()
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "all good"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(caseId = "case-1", timeoutMs = 5_000, onEvent = onEvent)

        // The free-text message is observation evidence only — never an
        // authoritative success (that requires a structured capability submission).
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
        assertThat(verdict.evidence["summary"]).isEqualTo("all good")
        assertThat(counts.keys).containsExactlyInAnyOrder("e1", "m1", "e2")
    }

    @Test
    fun `first connection takes the durable history from the REST catch-up only and derives the verdict from it`() {
        val (onEvent, counts) = processedIdsCounter()
        val reconcileCalls = AtomicInteger(0)
        // live-only stream: nothing in it, connection held open
        server.enqueue(FakeAgentOsSseServer.Script(holdAfterMs = 2_000))

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            onEvent = onEvent,
            reconcile = {
                reconcileCalls.incrementAndGet()
                history(
                    FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
                    FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "finished work"),
                    FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
                )
            },
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
        assertThat(verdict.evidence["summary"]).isEqualTo("finished work")
        assertThat(reconcileCalls.get()).isEqualTo(1)
        assertThat(server.connectionCount.get()).isEqualTo(1)
        assertThat(counts.keys).containsExactlyInAnyOrder("e1", "m1", "e2")
    }

    @Test
    fun `the stream is requested without replay`() {
        server.enqueue(FakeAgentOsSseServer.Script(holdAfterMs = 500))

        client().observe(caseId = "case-1", timeoutMs = 200)

        assertThat(server.requestedUris).isNotEmpty()
        assertThat(server.requestedUris.all { it.contains("includePreviousEvents=false") }).isTrue()
        assertThat(server.requestedUris.none { it.contains("includePreviousEvents=true") }).isTrue()
    }

    @Test
    fun `an event present in both the catch-up and the stream is processed once`() {
        val (onEvent, counts) = processedIdsCounter()
        server.enqueueEvents(
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "done"), // already in the catch-up
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            onEvent = onEvent,
            reconcile = {
                history(
                    FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
                    FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "done"),
                )
            },
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat(counts.entries.associate { it.key to it.value.get() })
            .containsExactlyInAnyOrderEntriesOf(mapOf("e1" to 1, "m1" to 1, "e2" to 1))
    }

    @Test
    fun `an event emitted on the stream while the catch-up is running is not lost`() {
        val (onEvent, counts) = processedIdsCounter()
        // the server emits m1 and e2 right after accepting the stream, while the catch-up is still slow
        server.enqueueEvents(
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "emitted during the catch-up"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            onEvent = onEvent,
            reconcile = {
                Thread.sleep(300)
                // the snapshot predates m1 and e2
                history(FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"))
            },
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.evidence["summary"]).isEqualTo("emitted during the catch-up")
        assertThat(counts.entries.associate { it.key to it.value.get() })
            .containsExactlyInAnyOrderEntriesOf(mapOf("e1" to 1, "m1" to 1, "e2" to 1))
    }

    @Test
    fun `a reconnection runs the catch-up again after the new stream opened and adds only the missing events`() {
        val (onEvent, counts) = processedIdsCounter()
        val connectionsAtCatchUp = java.util.concurrent.CopyOnWriteArrayList<Int>()
        // first stream: accepted, then closed without anything
        server.enqueue(FakeAgentOsSseServer.Script())
        server.enqueue(FakeAgentOsSseServer.Script(holdAfterMs = 1_000))

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            onEvent = onEvent,
            reconcile = {
                connectionsAtCatchUp.add(server.connectionCount.get())
                when (connectionsAtCatchUp.size) {
                    1 -> history(FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"))
                    else -> history(
                        FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
                        FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "landed while disconnected"),
                        FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
                    )
                }
            },
        )

        // each catch-up ran once its own stream was open: connection 1 then connection 2
        assertThat(connectionsAtCatchUp).containsExactly(1, 2)
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).evidence["summary"])
            .isEqualTo("landed while disconnected")
        assertThat(counts.entries.associate { it.key to it.value.get() })
            .containsExactlyInAnyOrderEntriesOf(mapOf("e1" to 1, "m1" to 1, "e2" to 1))
    }

    @Test
    fun `a failing catch-up does not end the observation, the stream goes on`() {
        val reconcileCalls = AtomicInteger(0)
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "from the stream"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            reconcile = {
                reconcileCalls.incrementAndGet()
                error("AgentOS REST unavailable")
            },
        )

        assertThat(reconcileCalls.get()).isEqualTo(1)
        assertThat(server.connectionCount.get()).isEqualTo(1)
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).evidence["summary"]).isEqualTo("from the stream")
    }

    @Test
    fun `connection after completion derives the final verdict from the catch-up`() {
        // post-termination connection: the stream has nothing live, the history is in the REST catch-up
        server.enqueue(FakeAgentOsSseServer.Script())

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            reconcile = {
                history(
                    FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
                    FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "finished work"),
                    FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
                )
            },
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
        assertThat(verdict.evidence["summary"]).isEqualTo("finished work")
    }

    @Test
    fun `connection after completion with a terminal ERROR in the catch-up is Failed - never Succeeded`() {
        server.enqueue(FakeAgentOsSseServer.Script())

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            reconcile = {
                history(
                    FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
                    FakeAgentOsSseServer.statusEvent("e2", "case-1", "ERROR", "2026-01-01T00:00:01Z"),
                )
            },
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Failed::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Failed).code).isEqualTo("AGENT_CASE_ERROR")
    }

    @Test
    fun `a dropped connection reconnects, reconciles over REST and never double-processes an event`() {
        val (onEvent, counts) = processedIdsCounter()
        val reconcileCalls = AtomicInteger(0)
        val running = CaseEventView.fromJson(
            mapOf(
                "id" to "e1",
                "type" to "CaseStatusEvent",
                "status" to "RUNNING",
                "caseId" to "case-1",
                "timestamp" to "2026-01-01T00:00:00Z",
            ),
        )!!
        // first connection: only RUNNING live, then the stream drops mid-turn
        server.enqueueEvents(FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"))
        // second connection: the live events that follow (the stream carries no history)
        server.enqueueEvents(
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "recovered"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            onEvent = onEvent,
            reconcile = {
                reconcileCalls.incrementAndGet()
                // REST catch-up sees the same durable RUNNING event — already known
                AgentOsSseClient.ReconcileResult(events = listOf(running), verdict = null)
            },
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat(reconcileCalls.get()).isGreaterThanOrEqualTo(1)
        // every event processed exactly once across live + reconnect + REST catch-up
        assertThat(counts.entries.associate { it.key to it.value.get() })
            .containsExactlyInAnyOrderEntriesOf(mapOf("e1" to 1, "m1" to 1, "e2" to 1))
    }

    @Test
    fun `a duplicate event in the stream is processed exactly once`() {
        val (onEvent, counts) = processedIdsCounter()
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"), // double delivery
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "done"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(caseId = "case-1", timeoutMs = 5_000, onEvent = onEvent)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat(counts["e1"]!!.get()).isEqualTo(1)
    }

    @Test
    fun `WAITING_HUMAN is intermediate and observation continues to the end of the turn`() {
        val intermediate = mutableListOf<AgentOsExecutionVerdict.WaitingHuman>()
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
            FakeAgentOsSseServer.questionEvent("q1", "case-1", "Which branch?"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            FakeAgentOsSseServer.answerEvent("a1", "case-1", "q1", "2026-01-01T00:00:03Z"),
            FakeAgentOsSseServer.statusEvent("e3", "case-1", "RUNNING", "2026-01-01T00:00:04Z"),
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "final result", "2026-01-01T00:00:05Z"),
            FakeAgentOsSseServer.statusEvent("e4", "case-1", "IDLE", "2026-01-01T00:00:06Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            onIntermediateVerdict = intermediate::add,
        )

        assertThat(intermediate).hasSize(1)
        assertThat(intermediate.single().questionRef).isEqualTo("q1")
        // the final free-text message is not an authoritative success
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).evidence["summary"]).isEqualTo("final result")
    }

    @Test
    fun `IDLE with an unanswered question exits when the human wait budget expires`() {
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
            FakeAgentOsSseServer.questionEvent("q1", "case-1", "Which branch?"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client(humanWaitTimeoutMs = 100).observe(caseId = "case-1", timeoutMs = 5_000)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.HUMAN_WAIT_TIMEOUT)
        assertThat(verdict.evidence["questionRef"]).isEqualTo("q1")
    }

    @Test
    fun `active timeout remains paused while waiting for a human answer`() {
        server.enqueue(
            FakeAgentOsSseServer.Script(
                frames = FakeAgentOsSseServer.sseEvent(FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING")) +
                    FakeAgentOsSseServer.sseEvent(FakeAgentOsSseServer.questionEvent("q1", "case-1", "Which branch?")) +
                    FakeAgentOsSseServer.sseEvent(FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z")) +
                    listOf(FakeAgentOsSseServer.heartbeat(delayAfterMs = 150)) +
                    FakeAgentOsSseServer.sseEvent(
                        FakeAgentOsSseServer.answerEvent("a1", "case-1", "q1", "2026-01-01T00:00:03Z"),
                        delayAfterMs = 150,
                    ) +
                    FakeAgentOsSseServer.sseEvent(FakeAgentOsSseServer.statusEvent("e3", "case-1", "RUNNING", "2026-01-01T00:00:04Z")) +
                    FakeAgentOsSseServer.sseEvent(FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "final result", "2026-01-01T00:00:05Z")) +
                    FakeAgentOsSseServer.sseEvent(FakeAgentOsSseServer.statusEvent("e4", "case-1", "IDLE", "2026-01-01T00:00:06Z")),
                holdAfterMs = 1_000,
            ),
        )

        val verdict = client(stallTimeoutMs = 500, humanWaitTimeoutMs = 1_000)
            .observe(caseId = "case-1", timeoutMs = 200)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
    }

    @Test
    fun `IDLE with an answered question and an agent message is not WaitingHuman`() {
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
            FakeAgentOsSseServer.questionEvent("q1", "case-1", "Which branch?"),
            FakeAgentOsSseServer.answerEvent("a1", "case-1", "q1"),
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "proceeded on main", "2026-01-01T00:00:03Z"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:04Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(caseId = "case-1", timeoutMs = 5_000)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat(verdict).isNotInstanceOf(AgentOsExecutionVerdict.WaitingHuman::class.java)
    }

    @Test
    fun `IDLE without question and without structured output is Indeterminate - never Succeeded`() {
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:01Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(caseId = "case-1", timeoutMs = 5_000)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).reason)
            .isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
    }

    @Test
    fun `KILLED is Failed and never Succeeded`() {
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "KILLED", "2026-01-01T00:00:01Z"),
        )

        val verdict = client().observe(caseId = "case-1", timeoutMs = 5_000)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Failed::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Failed).code).isEqualTo("AGENT_CASE_KILLED")
    }

    @Test
    fun `observation interruption exits instead of waiting for shutdown`() {
        server.enqueue(
            FakeAgentOsSseServer.Script(
                frames = (1..100).map { FakeAgentOsSseServer.heartbeat(delayAfterMs = 25) },
            ),
        )
        val result = arrayOfNulls<AgentOsExecutionVerdict>(1)
        val observer = Thread {
            result[0] = client(stallTimeoutMs = 1_000).observe(caseId = "case-1", timeoutMs = 5_000)
        }
        observer.start()
        Thread.sleep(75)

        observer.interrupt()
        observer.join(1_000)

        assertThat(observer.isAlive).isFalse()
        assertThat(result[0]).isInstanceOf(AgentOsExecutionVerdict.Interrupted::class.java)
    }

    @Test
    fun `an abandoned observation returns an interrupted user-cancelled verdict within a second while the stream is idle`() {
        server.enqueue(
            FakeAgentOsSseServer.Script(
                frames = (1..200).map { FakeAgentOsSseServer.heartbeat(delayAfterMs = 25) },
            ),
        )
        val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
        val result = arrayOfNulls<AgentOsExecutionVerdict>(1)
        val observer = Thread {
            result[0] = client(stallTimeoutMs = 60_000).observe(
                caseId = "case-1",
                timeoutMs = 60_000,
                abandoned = { abandoned.get() },
            )
        }
        observer.start()
        Thread.sleep(100)

        val abandonedAt = System.nanoTime()
        abandoned.set(true)
        observer.join(5_000)

        assertThat(observer.isAlive).isFalse()
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - abandonedAt)).isLessThan(java.time.Duration.ofMillis(1_500))
        assertThat(result[0]).isInstanceOf(AgentOsExecutionVerdict.Interrupted::class.java)
        assertThat((result[0] as AgentOsExecutionVerdict.Interrupted).reason).isEqualTo(AgentOsSseClient.OBSERVATION_ABANDONED)
    }

    @Test
    fun `an observation abandoned from the start never opens the stream`() {
        val verdict = client().observe(caseId = "case-1", timeoutMs = 5_000, abandoned = { true })

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Interrupted::class.java)
        assertThat(server.connectionCount.get()).isZero()
    }

    @Test
    fun `an exhausted reconnection budget is Indeterminate - never a verdict by silence`() {
        // no script enqueued: every connection closes immediately without data
        val verdict = client(maxReconnects = 2).observe(caseId = "case-1", timeoutMs = 5_000)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).reason)
            .isEqualTo(VerdictDeriver.RECONNECT_BUDGET_EXHAUSTED)
        // initial connection + 2 reconnects
        assertThat(server.connectionCount.get()).isEqualTo(3)
    }

    @Test
    fun `a stalled stream without heartbeat is treated as dropped and reconciled`() {
        val reconcileCalls = AtomicInteger(0)
        // connection delivers RUNNING then goes silent (no frame, no :keep-alive)
        server.enqueue(
            FakeAgentOsSseServer.Script(
                frames = FakeAgentOsSseServer.sseEvent(FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING")),
                holdAfterMs = 5_000,
            ),
        )
        // the reconnection catch-up returns the completed history
        val verdict = client(stallTimeoutMs = 100).observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            reconcile = {
                if (reconcileCalls.incrementAndGet() == 1) {
                    history()
                } else {
                    history(
                        FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
                        FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "recovered after stall"),
                        FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
                    )
                }
            },
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).evidence["summary"])
            .isEqualTo("recovered after stall")
    }

    @Test
    fun `frames of a foreign case are strictly ignored`() {
        val (onEvent, counts) = processedIdsCounter()
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("x1", "other-case", "IDLE"),
            FakeAgentOsSseServer.agentMessageEvent("x2", "other-case", "foreign output"),
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "mine"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            holdAfterMs = 1_000,
        )

        val checkpoint = EventCheckpoint()
        val verdict = client().observe(caseId = "case-1", timeoutMs = 5_000, checkpoint = checkpoint, onEvent = onEvent)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).evidence["summary"]).isEqualTo("mine")
        // the foreign frames never reached processing nor the checkpoint
        assertThat(counts.keys).doesNotContain("x1", "x2")
        assertThat(checkpoint.mark.lastEventId).isEqualTo("e2")
    }

    @Test
    fun `transient events are display-only - no verdict, no checkpoint advance`() {
        val (onEvent, counts) = processedIdsCounter()
        server.enqueueEvents(
            FakeAgentOsSseServer.transientEvent("t1", "case-1", "ThinkingEvent"),
            FakeAgentOsSseServer.transientEvent("t2", "case-1", "TextChunkEvent"),
            FakeAgentOsSseServer.transientEvent("t3", "case-1", "CaseUpdatedEvent"),
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING", "2026-01-01T00:00:01Z"),
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "done", "2026-01-01T00:00:02Z"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:03Z"),
            holdAfterMs = 1_000,
        )

        val checkpoint = EventCheckpoint()
        val verdict = client().observe(caseId = "case-1", timeoutMs = 5_000, checkpoint = checkpoint, onEvent = onEvent)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat(counts.keys).doesNotContain("t1", "t2", "t3")
        assertThat(checkpoint.mark.lastEventId).isEqualTo("e2")
    }

    @Test
    fun `active events slide the observation deadline and reset the reconnect counter`() {
        val fakeClock = java.util.concurrent.atomic.AtomicLong(1_000L)
        // First connection: emits RUNNING + transient events that each advance the clock by 200ms
        // (total 600ms > 500ms initial timeout, but each step is <= 200ms < 500ms sliding window),
        // then drops.
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
            FakeAgentOsSseServer.transientEvent("t1", "case-1", "ThinkingEvent"),
            FakeAgentOsSseServer.transientEvent("t2", "case-1", "TextChunkEvent"),
        )
        // Second connection: live m1 + e2 (e1 is known from the first connection; the stream carries no history).
        server.enqueueEvents(
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "completed after active work", "2026-01-01T00:00:05Z"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:06Z"),
            holdAfterMs = 1_000,
        )

        val deterministicClient = AgentOsSseClient(
            baseUrl = server.baseUrl,
            backoffBaseMs = 5,
            backoffMaxMs = 20,
            maxReconnects = 1,
            stallTimeoutMs = 500,
            now = { fakeClock.get() },
            sleep = { delay -> fakeClock.addAndGet(delay) },
        )

        val verdict = deterministicClient.observe(
            caseId = "case-1",
            timeoutMs = 500,
            onEvent = { fakeClock.addAndGet(300L) },
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
        assertThat(verdict.evidence["summary"]).isEqualTo("completed after active work")
    }

    @Test
    fun `a warm high-water mark dedups the already known prefix of the catch-up without reprocessing`() {
        val (onEvent, counts) = processedIdsCounter()
        val checkpoint = EventCheckpoint()
        // a previous observation already recorded the RUNNING event
        checkpoint.record(
            CaseEventView.fromJson(
                mapOf(
                    "id" to "e1",
                    "type" to "CaseStatusEvent",
                    "status" to "RUNNING",
                    "caseId" to "case-1",
                    "timestamp" to "2026-01-01T00:00:00Z",
                ),
            )!!,
        )
        // the catch-up returns the full durable history, including the known prefix
        server.enqueue(FakeAgentOsSseServer.Script(holdAfterMs = 1_000))

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            checkpoint = checkpoint,
            onEvent = onEvent,
            reconcile = {
                history(
                    FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING"),
                    FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "late message"),
                    FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
                )
            },
        )

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        // the known prefix was not reprocessed…
        assertThat(counts).doesNotContainKey("e1")
        // …yet the warm history still fed the verdict derivation (message precedes IDLE)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).evidence["summary"]).isEqualTo("late message")
    }

    // ---- agent pauses (iteration limit / tool confirmation) ----

    /** Decode a scripted JSON event into the view a REST catch-up would return. */
    private fun view(json: String): CaseEventView {
        @Suppress("UNCHECKED_CAST")
        val map = ObjectMapper().readValue(json, Map::class.java) as Map<String, Any?>
        return CaseEventView.fromJson(map)!!
    }

    /** A REST catch-up answer made of the given scripted events. */
    private fun history(vararg json: String) =
        AgentOsSseClient.ReconcileResult(events = json.map(::view), verdict = null)

    @Test
    fun `an iteration limit resumed by a user message is one intermediate verdict, one resume and a final Indeterminate`() {
        val intermediate = mutableListOf<AgentOsExecutionVerdict.WaitingHuman>()
        val resumed = mutableListOf<String>()
        val answers = mutableListOf<String>()
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING", "2026-01-01T00:00:00Z"),
            FakeAgentOsSseServer.agentFinishedEvent("limit", "case-1", "Builder", 50, "2026-01-01T00:00:01Z"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            FakeAgentOsSseServer.userMessageEvent("u1", "case-1", "Continue", timestamp = "2026-01-01T00:00:03Z"),
            FakeAgentOsSseServer.statusEvent("e3", "case-1", "RUNNING", "2026-01-01T00:00:04Z"),
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "all done", "2026-01-01T00:00:05Z"),
            FakeAgentOsSseServer.statusEvent("e4", "case-1", "IDLE", "2026-01-01T00:00:06Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            onIntermediateVerdict = intermediate::add,
            onAnswerObserved = { answers.add(it.eventId) },
            onPauseResumed = { resumed.add(it.eventId) },
        )

        assertThat(intermediate).hasSize(1)
        val pause = intermediate.single()
        assertThat(pause.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        assertThat(pause.questionRef).isEqualTo("limit")
        assertThat(pause.evidence).containsEntry("agentName", "Builder")
        assertThat(pause.evidence).containsEntry("maxIterationsReached", 50)
        assertThat(resumed).containsExactly("u1")
        // the resume of a pause is never reported as the answer to a question
        assertThat(answers).isEmpty()
        // the agent then finished normally without a structured result: never a success
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
        assertThat(verdict.evidence["summary"]).isEqualTo("all done")
    }

    @Test
    fun `a pause that is never resumed times out with its wait kind in the evidence`() {
        val intermediate = mutableListOf<AgentOsExecutionVerdict.WaitingHuman>()
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING", "2026-01-01T00:00:00Z"),
            FakeAgentOsSseServer.agentFinishedEvent("limit", "case-1", "Builder", 50, "2026-01-01T00:00:01Z"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client(humanWaitTimeoutMs = 100)
            .observe(caseId = "case-1", timeoutMs = 5_000, onIntermediateVerdict = intermediate::add)

        assertThat(intermediate).hasSize(1)
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.HUMAN_WAIT_TIMEOUT)
        assertThat(verdict.evidence["questionRef"]).isEqualTo("limit")
        assertThat(verdict.evidence["waitKind"]).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
        // the caller can park it as a pause that is still waiting
        val parked = VerdictDeriver.parkedPause(verdict)
        assertThat(parked?.questionRef).isEqualTo("limit")
        assertThat(parked?.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
    }

    @Test
    fun `a pending tool confirmation times out with its wait kind in the evidence`() {
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING", "2026-01-01T00:00:00Z"),
            FakeAgentOsSseServer.agentRunningEvent("r1", "case-1", "Reviewer", "2026-01-01T00:00:01Z"),
            FakeAgentOsSseServer.pendingConfirmationEvent("p1", "case-1", "deploy", "2026-01-01T00:00:02Z"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:03Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client(humanWaitTimeoutMs = 100).observe(caseId = "case-1", timeoutMs = 5_000)

        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.HUMAN_WAIT_TIMEOUT)
        assertThat(verdict.evidence["questionRef"]).isEqualTo("p1")
        assertThat(verdict.evidence["waitKind"]).isEqualTo(VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
    }

    @Test
    fun `an AMBIGUOUS confirmation pauses again on the same ref and each round is resumed once`() {
        val intermediate = mutableListOf<AgentOsExecutionVerdict.WaitingHuman>()
        val resumed = mutableListOf<String>()
        val answers = mutableListOf<String>()
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING", "2026-01-01T00:00:00Z"),
            FakeAgentOsSseServer.agentRunningEvent("r1", "case-1", "Reviewer", "2026-01-01T00:00:01Z"),
            FakeAgentOsSseServer.pendingConfirmationEvent("p1", "case-1", "deploy", "2026-01-01T00:00:02Z"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:03Z"),
            // round 1: an ambiguous answer is a user message, the confirmation stays unresolved
            FakeAgentOsSseServer.userMessageEvent("u1", "case-1", "maybe", timestamp = "2026-01-01T00:00:04Z"),
            FakeAgentOsSseServer.statusEvent("e3", "case-1", "RUNNING", "2026-01-01T00:00:05Z"),
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "please answer yes or no", "2026-01-01T00:00:06Z"),
            FakeAgentOsSseServer.statusEvent("e4", "case-1", "IDLE", "2026-01-01T00:00:07Z"),
            // round 2: the confirmation is resolved
            FakeAgentOsSseServer.confirmationResolvedEvent("c1", "case-1", "p1", "2026-01-01T00:00:08Z"),
            FakeAgentOsSseServer.statusEvent("e5", "case-1", "RUNNING", "2026-01-01T00:00:09Z"),
            FakeAgentOsSseServer.agentMessageEvent("m2", "case-1", "deployed", "2026-01-01T00:00:10Z"),
            FakeAgentOsSseServer.statusEvent("e6", "case-1", "IDLE", "2026-01-01T00:00:11Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            onIntermediateVerdict = intermediate::add,
            onAnswerObserved = { answers.add(it.eventId) },
            onPauseResumed = { resumed.add(it.eventId) },
        )

        assertThat(intermediate).hasSize(2)
        assertThat(intermediate.map { it.questionRef }).containsExactly("p1", "p1")
        assertThat(intermediate.map { it.waitKind }.toSet()).containsExactly(VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION)
        assertThat(intermediate.map { it.evidence["agentName"] }.toSet()).containsExactly("Reviewer")
        // one resume per round, each with its own event id (the refresh generation of the round)
        assertThat(resumed).containsExactly("u1", "c1")
        assertThat(resumed.toSet()).hasSize(2)
        assertThat(answers).isEmpty()
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
        assertThat(verdict.evidence["summary"]).isEqualTo("deployed")
    }

    @Test
    fun `a stream drop between the user message and RUNNING derives no verdict and the observation continues`() {
        val intermediate = mutableListOf<AgentOsExecutionVerdict.WaitingHuman>()
        val resumed = mutableListOf<String>()
        val reconcileCalls = AtomicInteger(0)
        val running = FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING", "2026-01-01T00:00:00Z")
        val limit = FakeAgentOsSseServer.agentFinishedEvent("limit", "case-1", "Builder", 50, "2026-01-01T00:00:01Z")
        val idle = FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z")
        val userMessage = FakeAgentOsSseServer.userMessageEvent("u1", "case-1", "Continue", timestamp = "2026-01-01T00:00:03Z")
        // first connection: nothing live, the stream drops before the message and RUNNING arrive
        server.enqueue(FakeAgentOsSseServer.Script())
        // second connection: the live end of the resumed turn (the history comes from the catch-up)
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e3", "case-1", "RUNNING", "2026-01-01T00:00:04Z"),
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "final result", "2026-01-01T00:00:05Z"),
            FakeAgentOsSseServer.statusEvent("e4", "case-1", "IDLE", "2026-01-01T00:00:06Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            onIntermediateVerdict = intermediate::add,
            onPauseResumed = { resumed.add(it.eventId) },
            reconcile = {
                if (reconcileCalls.incrementAndGet() == 1) {
                    // the first catch-up ends on the pause: nothing concludes, the observation goes on
                    AgentOsSseClient.ReconcileResult(
                        events = listOf(view(running), view(limit), view(idle)),
                        verdict = null,
                    )
                } else {
                    // the second one ends on the user message: the old IDLE is stale, the case runs again
                    AgentOsSseClient.ReconcileResult(
                        events = listOf(view(running), view(limit), view(idle), view(userMessage)),
                        verdict = null,
                    )
                }
            },
        )

        assertThat(reconcileCalls.get()).isEqualTo(2)
        // the catch-up did not conclude: the observation went on to the second stream and its real end
        assertThat(server.connectionCount.get()).isEqualTo(2)
        assertThat(intermediate).hasSize(1)
        assertThat(resumed).containsExactly("u1")
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
        assertThat(verdict.evidence["summary"]).isEqualTo("final result")
    }

    @Test
    fun `a question reports each answer once and never a pause resume`() {
        val intermediate = mutableListOf<AgentOsExecutionVerdict.WaitingHuman>()
        val answers = mutableListOf<String>()
        val resumed = mutableListOf<String>()
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING", "2026-01-01T00:00:00Z"),
            FakeAgentOsSseServer.questionEvent("q1", "case-1", "Which branch?", "2026-01-01T00:00:01Z"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            // a user message while the question is open must not read as a resume of a pause
            FakeAgentOsSseServer.userMessageEvent("u1", "case-1", "main", timestamp = "2026-01-01T00:00:03Z"),
            FakeAgentOsSseServer.answerEvent("a1", "case-1", "q1", "2026-01-01T00:00:04Z"),
            FakeAgentOsSseServer.statusEvent("e3", "case-1", "RUNNING", "2026-01-01T00:00:05Z"),
            FakeAgentOsSseServer.questionEvent("q2", "case-1", "Which tag?", "2026-01-01T00:00:06Z"),
            FakeAgentOsSseServer.statusEvent("e4", "case-1", "IDLE", "2026-01-01T00:00:07Z"),
            FakeAgentOsSseServer.answerEvent("a2", "case-1", "q2", "2026-01-01T00:00:08Z"),
            FakeAgentOsSseServer.statusEvent("e5", "case-1", "RUNNING", "2026-01-01T00:00:09Z"),
            FakeAgentOsSseServer.agentMessageEvent("m1", "case-1", "final result", "2026-01-01T00:00:10Z"),
            FakeAgentOsSseServer.statusEvent("e6", "case-1", "IDLE", "2026-01-01T00:00:11Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client().observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            onIntermediateVerdict = intermediate::add,
            onAnswerObserved = { answers.add(it.eventId) },
            onPauseResumed = { resumed.add(it.eventId) },
        )

        assertThat(answers).containsExactly("a1", "a2")
        assertThat(resumed).isEmpty()
        assertThat(intermediate.map { it.questionRef }).containsExactly("q1", "q2")
        assertThat(intermediate.map { it.waitKind }.toSet()).containsExactly(VerdictDeriver.WAIT_KIND_QUESTION)
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((verdict as AgentOsExecutionVerdict.Indeterminate).evidence["summary"]).isEqualTo("final result")
    }

    @Test
    fun `an unanswered question never reports a pause resume`() {
        val resumed = mutableListOf<String>()
        server.enqueueEvents(
            FakeAgentOsSseServer.statusEvent("e1", "case-1", "RUNNING", "2026-01-01T00:00:00Z"),
            FakeAgentOsSseServer.questionEvent("q1", "case-1", "Which branch?", "2026-01-01T00:00:01Z"),
            FakeAgentOsSseServer.statusEvent("e2", "case-1", "IDLE", "2026-01-01T00:00:02Z"),
            FakeAgentOsSseServer.userMessageEvent("u1", "case-1", "hello", timestamp = "2026-01-01T00:00:03Z"),
            FakeAgentOsSseServer.statusEvent("e3", "case-1", "RUNNING", "2026-01-01T00:00:04Z"),
            holdAfterMs = 1_000,
        )

        val verdict = client(humanWaitTimeoutMs = 100).observe(
            caseId = "case-1",
            timeoutMs = 5_000,
            onPauseResumed = { resumed.add(it.eventId) },
        )

        assertThat(resumed).isEmpty()
        assertThat(verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        verdict as AgentOsExecutionVerdict.Indeterminate
        assertThat(verdict.reason).isEqualTo(VerdictDeriver.HUMAN_WAIT_TIMEOUT)
        assertThat(verdict.evidence["waitKind"]).isEqualTo(VerdictDeriver.WAIT_KIND_QUESTION)
        // a question timeout is never parked as a pause
        assertThat(VerdictDeriver.parkedPause(verdict)).isNull()
    }
}
