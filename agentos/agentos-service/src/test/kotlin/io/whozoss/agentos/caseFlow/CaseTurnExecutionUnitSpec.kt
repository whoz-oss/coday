package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class CaseTurnExecutionUnitSpec :
    StringSpec({
        timeout = 5_000

        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val user = Actor(id = "user", displayName = "User", role = ActorRole.USER)
        val maxSelections = CaseTurnExecution.MAX_SAME_AGENT_SELECTIONS_PER_TURN

        /** Explicit, strictly increasing timestamps for the history prepared by a test: the log is sorted by timestamp. */
        fun at(seconds: Long): Instant = Instant.EPOCH.plusSeconds(seconds)

        fun agentId(name: String): UUID = UUID.nameUUIDFromBytes(name.toByteArray())

        fun userMessage(
            timestamp: Instant = Instant.now(),
            actor: Actor = user,
            content: List<MessageContent> = listOf(MessageContent.Text("hello")),
        ) = MessageEvent(namespaceId = namespaceId, caseId = caseId, timestamp = timestamp, actor = actor, content = content)

        fun selected(
            agent: String,
            timestamp: Instant = Instant.now(),
            questionId: UUID? = null,
        ) = AgentSelectedEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            timestamp = timestamp,
            agentId = agentId(agent),
            agentName = agent,
            questionId = questionId,
        )

        fun running(agent: String) =
            AgentRunningEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId(agent), agentName = agent)

        fun finished(
            agent: String,
            timestamp: Instant = Instant.now(),
        ) = AgentFinishedEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            timestamp = timestamp,
            agentId = agentId(agent),
            agentName = agent,
        )

        fun question(
            agent: String,
            timestamp: Instant,
            userId: UUID? = null,
            type: QuestionType = QuestionType.FREE_TEXT,
        ) = QuestionEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            timestamp = timestamp,
            agentId = agentId(agent),
            agentName = agent,
            question = "Which one?",
            questionType = type,
            userId = userId,
        )

        fun answer(
            question: QuestionEvent,
            respondentId: String,
            timestamp: Instant,
        ) = question
            .createAnswer(
                Actor(id = respondentId, displayName = "Respondent", role = ActorRole.USER),
                "yes",
            ).copy(timestamp = timestamp)

        fun command(text: String = "queued") = PendingCommand(listOf(MessageContent.Text(text)))

        /**
         * A [CaseTurnExecution] on a real [CaseEventLog] with recording lambdas. The agent is simulated by [agentBody],
         * which finishes the agent by default. The stop state is driven by [keepGoing] and [cancelled], the two
         * lambdas the runtime gives to `execute`.
         */
        class Harness(
            inputEvents: List<CaseEvent> = emptyList(),
            maxIterations: Int = 100,
            authorized: (String, UUID?) -> Boolean = { _, _ -> true },
        ) {
            val eventLog =
                CaseEventLog(
                    id = caseId,
                    namespaceId = namespaceId,
                    caseCreatedAt = Instant.EPOCH,
                    storeEvent = { it },
                    inputEvents = inputEvents,
                )
            val queue = ConcurrentLinkedQueue<PendingCommand>()
            val statuses = CopyOnWriteArrayList<CaseStatus>()
            val ended = CopyOnWriteArrayList<CaseStatus>()
            val runs = CopyOnWriteArrayList<String>()
            val submitted = CopyOnWriteArrayList<Pair<Actor, List<MessageContent>>>()
            val keepGoing = AtomicBoolean(true)
            val cancelled = AtomicReference(CaseStatus.IDLE)
            val shouldContinue: () -> Boolean = { keepGoing.get() }
            val cancelledStatus: () -> CaseStatus = { cancelled.get() }

            var agentBody: suspend (agentName: String, shouldContinue: () -> Boolean) -> Unit = { name, _ -> finish(name) }

            val execution =
                CaseTurnExecution(
                    eventLog = eventLog,
                    commandQueue = queue,
                    isAgentAuthorized = authorized,
                    runAgent = { name, _, _, _, stillGoing ->
                        runs += name
                        agentBody(name, stillGoing)
                    },
                    updateStatus = { statuses += it },
                    // What CaseRuntime.addUserMessage does for a drained command: the message, then the agent selection.
                    submitQueuedCommand = { actor, content ->
                        submitted += actor to content
                        eventLog.storeAndEmit(userMessage(actor = actor, content = content))
                        eventLog.storeAndEmit(selected("A"))
                    },
                    onTurnEnded = { ended += it },
                    maxIterations = maxIterations,
                )

            fun finish(agent: String) {
                eventLog.storeAndEmit(finished(agent))
            }

            suspend fun execute() = execution.execute(shouldContinue, cancelledStatus)

            fun hasQuestionsToResume(): Boolean = execution.hasQuestionToResume()

            fun events(): List<CaseEvent> = eventLog.effectiveConversation()

            fun resumedQuestionIds(): List<UUID> = events().filterIsInstance<AgentSelectedEvent>().mapNotNull { it.questionId }
        }

        // -------------------------------------------------------------------------
        // Orchestration
        // -------------------------------------------------------------------------

        "a normal turn runs the selected agent once and ends IDLE" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))))

            h.execute()

            h.runs shouldContainExactly listOf("A")
            h.statuses shouldContainExactly listOf(CaseStatus.RUNNING, CaseStatus.IDLE)
            h.ended shouldContainExactly listOf(CaseStatus.IDLE)
        }

        "a redirect runs the target agent after the first one" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))))
            h.agentBody = { name, _ ->
                when (name) {
                    "A" -> h.eventLog.storeAndEmit(selected("B"))
                    else -> h.finish(name)
                }
            }

            h.execute()

            h.runs shouldContainExactly listOf("A", "B")
            h.statuses.last() shouldBe CaseStatus.IDLE
        }

        "a redirect to an agent the user cannot access is blocked with a warning and stops the turn" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))), authorized = { name, _ -> name != "B" })
            h.agentBody = { _, _ -> h.eventLog.storeAndEmit(selected("B")) }
            h.queue.add(command())

            h.execute()

            h.runs shouldContainExactly listOf("A")
            h.events().filterIsInstance<WarnEvent>().map { it.message } shouldContainExactly
                listOf("Agent 'B' is not accessible to the current user")
            h.statuses shouldContainExactly listOf(CaseStatus.RUNNING, CaseStatus.KILLED)
            h.queue.isEmpty() shouldBe true
        }

        "the anti-loop guard closes the turn without authorizing nor running the agent" {
            val selections = (1..maxSelections).map { selected("A", at(1L + it)) }
            var authorizationCalls = 0
            val h =
                Harness(
                    listOf(userMessage(at(1))) + selections,
                    authorized = { _, _ ->
                        authorizationCalls++
                        true
                    },
                )

            h.execute()

            h.runs.shouldBeEmpty()
            authorizationCalls shouldBe 0
            h.events().filterIsInstance<WarnEvent>().map { it.message } shouldContainExactly
                listOf("Agent A could not complete the task, try rephrasing, precising or addressing another agent.")
            h.events().filterIsInstance<AgentFinishedEvent>().map { it.agentName } shouldContainExactly listOf("A")
            h.statuses.last() shouldBe CaseStatus.IDLE
        }

        "the anti-loop guard lets the agent run one selection below the threshold" {
            val selections = (1 until maxSelections).map { selected("A", at(1L + it)) }
            val h = Harness(listOf(userMessage(at(1))) + selections)

            h.execute()

            h.runs shouldContainExactly listOf("A")
            h.events().filterIsInstance<WarnEvent>().shouldBeEmpty()
        }

        "the selections of the previous turn do not count for the anti-loop guard" {
            val previousTurn = (1..maxSelections).map { selected("A", at(it.toLong())) }
            val h =
                Harness(
                    previousTurn + listOf(userMessage(at(maxSelections + 1L)), selected("A", at(maxSelections + 2L))),
                )

            h.execute()

            h.runs shouldContainExactly listOf("A")
            h.events().filterIsInstance<WarnEvent>().shouldBeEmpty()
        }

        "a history with no agent selection after the last user message ends IDLE without running anything" {
            val h = Harness(listOf(userMessage(at(1))))

            h.execute()

            h.runs.shouldBeEmpty()
            h.statuses shouldContainExactly listOf(CaseStatus.RUNNING, CaseStatus.IDLE)
        }

        // -------------------------------------------------------------------------
        // Answered questions
        // -------------------------------------------------------------------------

        "several answered questions are resumed in history order, one agent turn at a time" {
            val first = question("first-agent", at(1))
            val second = question("second-agent", at(2))
            val respondent = UUID.randomUUID().toString()
            // The answers come in reverse order: the history order of the questions decides.
            val h = Harness(listOf(first, second, answer(second, respondent, at(3)), answer(first, respondent, at(4))))
            val selectionsSeenByRun = mutableListOf<List<UUID>>()
            h.agentBody = { name, _ ->
                selectionsSeenByRun += h.resumedQuestionIds()
                h.finish(name)
            }

            h.hasQuestionsToResume() shouldBe true
            h.execute()

            h.runs shouldContainExactly listOf("first-agent", "second-agent")
            // The second selection is stored only once the first resumed run is over.
            selectionsSeenByRun shouldContainExactly listOf(listOf(first.id), listOf(first.id, second.id))
            h.resumedQuestionIds() shouldContainExactly listOf(first.id, second.id)
            h.statuses.last() shouldBe CaseStatus.IDLE
        }

        "an answered OAuth question is never resumed" {
            val oauth = question("oauth-agent", at(1), type = QuestionType.OAUTH_AUTHORIZE)
            val h = Harness(listOf(oauth, answer(oauth, UUID.randomUUID().toString(), at(2))))

            h.hasQuestionsToResume() shouldBe false
            h.execute()

            h.runs.shouldBeEmpty()
            h.resumedQuestionIds().shouldBeEmpty()
        }

        "an answer from someone else than the addressee does not resume the question, the addressee's does" {
            val alice = UUID.randomUUID()
            val bob = UUID.randomUUID()
            val directed = question("qa-agent", at(1), userId = alice)
            val h = Harness(listOf(directed, answer(directed, bob.toString(), at(2))))

            h.hasQuestionsToResume() shouldBe false

            // Bob's answer stays first in the log: it must not hide Alice's later one.
            h.eventLog.storeAndEmit(answer(directed, alice.toString(), at(3)))
            h.hasQuestionsToResume() shouldBe true

            h.execute()

            h.runs shouldContainExactly listOf("qa-agent")
            h.resumedQuestionIds() shouldContainExactly listOf(directed.id)
        }

        "an answer whose actor id is not a UUID does not resume a question addressed to a user" {
            val directed = question("qa-agent", at(1), userId = UUID.randomUUID())
            val h = Harness(listOf(directed, answer(directed, "system", at(2))))

            h.hasQuestionsToResume() shouldBe false
        }

        "a question already claimed by an agent selection is not resumed again" {
            val asked = question("qa-agent", at(1))
            val h =
                Harness(
                    listOf(asked, answer(asked, UUID.randomUUID().toString(), at(2)), selected("qa-agent", at(3), questionId = asked.id)),
                )

            h.hasQuestionsToResume() shouldBe false
        }

        // -------------------------------------------------------------------------
        // Command queue
        // -------------------------------------------------------------------------

        "the queued commands are drained in order, each as a message of the last user" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))))
            h.queue.add(command("one"))
            h.queue.add(command("two"))

            h.execute()

            h.submitted.map { (actor, content) -> actor to (content.single() as MessageContent.Text).content } shouldContainExactly
                listOf(user to "one", user to "two")
            h.runs shouldContainExactly listOf("A", "A", "A")
            h.queue.isEmpty() shouldBe true
            h.statuses.last() shouldBe CaseStatus.IDLE
        }

        "a queued command with no user to submit it as ends in ERROR and clears the queue" {
            val h = Harness(listOf(selected("A", at(1))))
            h.queue.add(command("one"))
            h.queue.add(command("two"))

            h.execute()

            h.submitted.shouldBeEmpty()
            h.statuses.last() shouldBe CaseStatus.ERROR
            h.queue.isEmpty() shouldBe true
        }

        // -------------------------------------------------------------------------
        // Stop, kill, errors
        // -------------------------------------------------------------------------

        "a stop requested during the agent run ends the turn with the cancelled status and drains nothing" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))))
            h.agentBody = { name, _ ->
                h.finish(name)
                h.keepGoing.set(false)
            }
            h.queue.add(command())

            h.execute()

            h.runs shouldContainExactly listOf("A")
            h.submitted.shouldBeEmpty()
            h.statuses shouldContainExactly listOf(CaseStatus.RUNNING, CaseStatus.IDLE)
        }

        "a stop requested once the agent has finished is seen before the next command is drained" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2)), finished("A", at(3))))
            h.queue.add(command())
            val checks = AtomicInteger(0)

            // True for the check of the loop, false for the check after the agent finished.
            h.execution.execute({ checks.incrementAndGet() == 1 }, { CaseStatus.KILLED })

            h.runs.shouldBeEmpty()
            h.submitted.shouldBeEmpty()
            h.statuses shouldContainExactly listOf(CaseStatus.RUNNING, CaseStatus.KILLED)
        }

        "a kill seen after the agent run ends the turn KILLED without another step" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))))
            h.agentBody = { name, _ ->
                h.finish(name)
                h.cancelled.set(CaseStatus.KILLED)
            }

            h.execute()

            h.runs shouldContainExactly listOf("A")
            h.statuses shouldContainExactly listOf(CaseStatus.RUNNING, CaseStatus.KILLED)
            h.ended shouldContainExactly listOf(CaseStatus.KILLED)
        }

        "a cancelled turn closes the open agent once, publishes the final status, clears the queue and rethrows" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))))
            val started = CompletableDeferred<Unit>()
            h.agentBody = { name, _ ->
                h.eventLog.storeAndEmit(running(name))
                started.complete(Unit)
                awaitCancellation()
            }
            h.queue.add(command())
            var thrown: Throwable? = null

            coroutineScope {
                val job =
                    launch {
                        try {
                            h.execute()
                        } catch (e: CancellationException) {
                            thrown = e
                            throw e
                        }
                    }
                started.await()
                h.cancelled.set(CaseStatus.KILLED)
                job.cancel()
                job.join()
            }

            thrown.shouldNotBeNull()
            h.events().filterIsInstance<AgentFinishedEvent>().map { it.agentName } shouldContainExactly listOf("A")
            h.statuses shouldContainExactly listOf(CaseStatus.RUNNING, CaseStatus.KILLED)
            h.queue.isEmpty() shouldBe true
            h.ended shouldContainExactly listOf(CaseStatus.KILLED)
        }

        "a cancelled turn whose agent already finished does not emit a second AgentFinishedEvent" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))))
            val started = CompletableDeferred<Unit>()
            h.agentBody = { name, _ ->
                h.finish(name)
                started.complete(Unit)
                awaitCancellation()
            }

            coroutineScope {
                val job = launch { h.execute() }
                started.await()
                job.cancel()
                job.join()
            }

            h.events().filterIsInstance<AgentFinishedEvent>().map { it.agentName } shouldContainExactly listOf("A")
            h.statuses shouldContainExactly listOf(CaseStatus.RUNNING, CaseStatus.IDLE)
        }

        "reaching the maximum number of iterations ends in ERROR and clears the queue" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))), maxIterations = 2)
            // The agent never finishes: every step runs it again.
            h.agentBody = { _, _ -> }
            h.queue.add(command())

            h.execute()

            h.runs shouldContainExactly listOf("A", "A")
            h.statuses shouldContainExactly listOf(CaseStatus.RUNNING, CaseStatus.ERROR)
            h.queue.isEmpty() shouldBe true
        }

        "an unexpected exception from the agent ends in ERROR, clears the queue and is not thrown" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))))
            h.agentBody = { _, _ -> throw IllegalStateException("boom") }
            h.queue.add(command())

            h.execute()

            h.statuses shouldContainExactly listOf(CaseStatus.RUNNING, CaseStatus.ERROR)
            h.ended shouldContainExactly listOf(CaseStatus.ERROR)
            h.queue.isEmpty() shouldBe true
        }

        // -------------------------------------------------------------------------
        // Bridge to the agents
        // -------------------------------------------------------------------------

        "the agent receives the very lambda given to execute and reads its current value from a blocking bridge" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))))
            var received: (() -> Boolean)? = null
            var before: Boolean? = null
            var after: Boolean? = null
            h.agentBody = { name, stillGoing ->
                received = stillGoing
                // As the Spring AI tool callbacks do: from another thread, inside runBlocking.
                before = withContext(Dispatchers.IO) { runBlocking { stillGoing() } }
                h.keepGoing.set(false)
                after = withContext(Dispatchers.IO) { runBlocking { stillGoing() } }
                h.finish(name)
            }

            h.execute()

            received.shouldNotBeNull() shouldBeSameInstanceAs h.shouldContinue
            before shouldBe true
            after shouldBe false
        }

        "the tools left in flight by an agent run are cleared once the run returns" {
            val h = Harness(listOf(userMessage(at(1)), selected("A", at(2))))
            var runningDuringRun = false
            h.agentBody = { name, _ ->
                h.eventLog.storeAndEmit(
                    ToolRequestEvent(namespaceId = namespaceId, caseId = caseId, toolRequestId = "t1", toolName = "tool", args = null),
                )
                runningDuringRun = h.eventLog.isToolRunning
                h.finish(name)
            }

            h.execute()

            runningDuringRun shouldBe true
            h.eventLog.isToolRunning shouldBe false
        }
    })
