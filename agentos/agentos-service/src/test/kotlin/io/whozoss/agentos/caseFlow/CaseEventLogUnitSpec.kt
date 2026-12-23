package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.whozoss.agentos.caseEvent.InMemoryCaseEventList
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class CaseEventLogUnitSpec :
    StringSpec({
        timeout = 5_000

        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val user = Actor(id = "user", displayName = "User", role = ActorRole.USER)
        val agent = Actor(id = "agent", displayName = "Agent", role = ActorRole.AGENT)

        fun message(
            actor: Actor,
            text: String,
            timestamp: Instant,
            rerunOf: UUID? = null,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            timestamp = timestamp,
            actor = actor,
            content = listOf(MessageContent.Text(text)),
            rerunOf = rerunOf,
        )

        fun toolRequest(toolRequestId: String) =
            ToolRequestEvent(namespaceId = namespaceId, caseId = caseId, toolRequestId = toolRequestId, toolName = "tool", args = null)

        fun toolResponse(toolRequestId: String) =
            ToolResponseEvent(
                namespaceId = namespaceId,
                caseId = caseId,
                toolRequestId = toolRequestId,
                toolName = "tool",
                output = MessageContent.Text("done"),
            )

        fun finished() = AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "agent")

        /** The persistence callback: records what it is given and returns it unchanged. */
        class RecordingStore {
            val stored = mutableListOf<CaseEvent>()
            val callback: (CaseEvent) -> CaseEvent = { event ->
                stored += event
                event
            }
        }

        fun log(
            store: RecordingStore = RecordingStore(),
            inputEvents: List<CaseEvent> = emptyList(),
            initialStatus: CaseStatus = CaseStatus.CREATED,
            runningProbe: () -> Boolean = { false },
        ) = CaseEventLog(
            id = caseId,
            namespaceId = namespaceId,
            caseCreatedAt = Instant.now(),
            storeEvent = store.callback,
            inputEvents = inputEvents,
            initialStatus = initialStatus,
            runningProbe = runningProbe,
        )

        /** Collects the next [count] events emitted by [eventLog] while [action] runs. */
        suspend fun collectWhile(
            eventLog: CaseEventLog,
            count: Int,
            action: () -> Unit,
        ): List<CaseEvent> =
            coroutineScope {
                val collected = mutableListOf<CaseEvent>()
                val job = launch(start = CoroutineStart.UNDISPATCHED) { eventLog.events.take(count).toList(collected) }
                action()
                job.join()
                collected
            }

        "the status starts at the initial status, not at CREATED" {
            val eventLog = log(initialStatus = CaseStatus.IDLE)

            eventLog.status.value shouldBe CaseStatus.IDLE

            eventLog.setStatus(CaseStatus.RUNNING)
            eventLog.status.value shouldBe CaseStatus.RUNNING
        }

        "the status defaults to CREATED when no initial status is given" {
            log().status.value shouldBe CaseStatus.CREATED
        }

        "effectiveConversation drops what a re-run cut off and keeps the re-run" {
            val t0 = Instant.parse("2026-01-01T10:00:00Z")
            val a = message(user, "A", t0)
            val answer = message(agent, "answer", t0.plusSeconds(1))
            val b = message(user, "B", t0.plusSeconds(2), rerunOf = a.id)
            val eventLog = log(inputEvents = listOf(a, answer, b))

            val conversation = eventLog.effectiveConversation()

            conversation shouldContainExactly listOf(b)
            conversation shouldNotContain a
            conversation shouldNotContain answer
        }

        "effectiveConversation returns the input order when nothing is re-run" {
            val t0 = Instant.parse("2026-01-01T10:00:00Z")
            val first = message(user, "first", t0)
            val second = message(agent, "second", t0.plusSeconds(1))

            log(inputEvents = listOf(first, second)).effectiveConversation() shouldContainExactly listOf(first, second)
        }

        "publishPersisted adds the event once, emits it every time and never persists it" {
            val store = RecordingStore()
            val eventLog = log(store)
            val event = finished()

            val emitted =
                collectWhile(eventLog, 2) {
                    eventLog.publishPersisted(event)
                    eventLog.publishPersisted(event)
                }

            emitted shouldContainExactly listOf(event, event)
            eventLog.effectiveConversation() shouldContainExactly listOf(event)
            store.stored shouldBe emptyList()
        }

        "storeAndEmit persists the event, logs the saved copy, emits it and counts one activity" {
            val stored = mutableListOf<CaseEvent>()
            val saved = finished()
            val eventLog =
                CaseEventLog(
                    id = caseId,
                    namespaceId = namespaceId,
                    caseCreatedAt = Instant.now(),
                    storeEvent = { event ->
                        stored += event
                        saved
                    },
                )
            val toStore = finished()

            var returned: CaseEvent? = null
            val emitted = collectWhile(eventLog, 1) { returned = eventLog.storeAndEmit(toStore) }

            stored shouldContainExactly listOf(toStore)
            returned shouldBe saved
            eventLog.findById(saved.id) shouldBe saved
            eventLog.findById(toStore.id) shouldBe null
            emitted shouldContainExactly listOf(saved)
            eventLog.activityCount shouldBe 1L
        }

        "a tool request is in flight until its response, and clearToolsInFlight forgets the unanswered ones" {
            val eventLog = log()
            eventLog.isToolRunning shouldBe false

            eventLog.emit(toolRequest("t1"))
            eventLog.isToolRunning shouldBe true

            eventLog.emit(toolResponse("t1"))
            eventLog.isToolRunning shouldBe false

            eventLog.emit(toolRequest("t2"))
            eventLog.isToolRunning shouldBe true
            eventLog.clearToolsInFlight()
            eventLog.isToolRunning shouldBe false
        }

        "activityCount counts every emission and recordActivity, but not appendInMemory" {
            val eventLog = log()
            eventLog.activityCount shouldBe 0L

            eventLog.emit(finished())
            eventLog.emitTransient(finished())
            eventLog.storeAndEmit(finished())
            eventLog.publishPersisted(finished())
            eventLog.activityCount shouldBe 4L

            eventLog.recordActivity()
            eventLog.activityCount shouldBe 5L

            eventLog.appendInMemory(listOf(finished(), finished()))
            eventLog.activityCount shouldBe 5L
        }

        "publishHumanMessage stores a message that does not start an agent turn, logs it and emits it" {
            val store = RecordingStore()
            val eventLog = log(store)
            val content = listOf<MessageContent>(MessageContent.Text("hello team"))
            val sessionContext = mapOf<String, Any?>("page" to "case")

            var returned: CaseEvent? = null
            val emitted = collectWhile(eventLog, 1) { returned = eventLog.publishHumanMessage(user, content, sessionContext) }

            val stored = store.stored.single().shouldBeInstanceOf<MessageEvent>()
            stored.startsAgentTurn shouldBe false
            stored.actor shouldBe user
            stored.content shouldBe content
            stored.sessionContext shouldBe sessionContext
            stored.caseId shouldBe caseId
            stored.namespaceId shouldBe namespaceId
            returned shouldBe stored
            emitted shouldContainExactly listOf<CaseEvent>(stored)
            eventLog.findById(stored.id) shouldBe stored
        }

        "truncateFrom and removeEvents report what they dropped, and emitTransient never logs" {
            val t0 = Instant.parse("2026-01-01T10:00:00Z")
            val first = message(user, "first", t0)
            val second = message(agent, "second", t0.plusSeconds(1))
            val third = message(user, "third", t0.plusSeconds(2))
            val eventLog = log(inputEvents = listOf(first, second, third))

            eventLog.removeEvents(listOf(first.id)) shouldBe 1
            eventLog.findById(first.id) shouldBe null

            eventLog.truncateFrom(second.id) shouldBe 2
            eventLog.findById(second.id) shouldBe null
            eventLog.findById(third.id) shouldBe null
            eventLog.truncateFrom(UUID.randomUUID()) shouldBe 0

            val transient = finished()
            eventLog.emitTransient(transient)
            eventLog.findById(transient.id) shouldBe null
            eventLog.effectiveConversation() shouldBe emptyList()
        }

        "isRunning reflects the probe of the runtime" {
            val running = AtomicBoolean(false)
            val eventLog = log(runningProbe = { running.get() })

            eventLog.isRunning shouldBe false
            running.set(true)
            eventLog.isRunning shouldBe true
        }

        "addIfAbsent adds an event once" {
            val list = InMemoryCaseEventList()
            val event = finished()

            list.addIfAbsent(event) shouldBe true
            list.addIfAbsent(event) shouldBe false
            list.getAll() shouldContainExactly listOf(event)
        }
    })
