package io.whozoss.agentos.caseFlow

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.AgentLoop
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agent.SteeringInbox
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventServiceImpl
import io.whozoss.agentos.caseEvent.InMemoryCaseEventRepository
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import org.springframework.security.access.AccessDeniedException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/** A message sent through [CaseSteeringController] to the run of a real [CaseServiceImpl]; the agent is scripted. */
class CaseServiceSteeringSpec :
    StringSpec({
        timeout = 20_000

        val namespaceId = UUID.randomUUID()
        val ann = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "ann", email = "ann@example.com", firstname = "Ann", lastname = "Lee")
        val bob = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "bob", email = "bob@example.com")

        /**
         * A case where [agent] runs for Ann until [end] tells how it ends; it reads the messages last, unless it is a loop.
         * Its first run hands off to [handOffTo] without reading them, when set; only "dev" may run.
         */
        class Fixture(
            agent: Agent,
        ) {
            val end = CompletableDeferred<Unit>()
            val contexts = CopyOnWriteArrayList<AgentExecutionContext>()
            val runs = CopyOnWriteArrayList<List<CaseEvent>>()
            val users = mockk<UserService> { every { findById(ann.id) } returns ann; every { findById(bob.id) } returns bob }
            var handOffTo: String? = null
            val caseEvents = CaseEventServiceImpl(InMemoryCaseEventRepository())

            init {
                every { agent.id } returns namespaceId
                every { agent.name } returns "dev"
                every { agent.llmProvider } returns "p"
                every { agent.llmModel } returns "m"
                every { agent.run(any(), any()) } answers {
                    val events = firstArg<List<CaseEvent>>()
                    runs += events
                    val handOff = handOffTo.takeIf { runs.size == 1 }
                    flow {
                        end.await()
                        if (agent !is AgentLoop && handOff == null) contexts.last().steeringInbox!!.take().forEach { emit(it) }
                        val caseId = events.first().caseId
                        emit(AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = namespaceId, agentName = "dev"))
                        handOff?.let { emit(AgentSelectedEvent(namespaceId = namespaceId, caseId = caseId, agentId = namespaceId, agentName = it)) }
                    }
                }
            }

            val service =
                CaseServiceImpl(
                    agentService =
                        mockk<AgentService> {
                            every { resolveAgentName(any(), any(), any()) } returns "dev"
                            coEvery { findAgentByName(any(), capture(contexts), any()) } returns agent
                        },
                    agentConfigService =
                        mockk<AgentConfigService> {
                            every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns emptyList()
                            every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), "dev") } returns
                                listOf(AgentConfig(namespaceId = namespaceId, name = "dev"))
                        },
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = InMemoryCaseRepository(),
                    caseEventService = caseEvents,
                    userService = users,
                    namespaceService =
                        mockk<NamespaceService> {
                            every { findById(namespaceId) } returns
                                Namespace(metadata = EntityMetadata(id = namespaceId), name = "test", defaultAgentName = "dev")
                            every { resolveRunCostThreshold(any()) } returns null
                        },
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = mockk(relaxed = true),
                    promptService = mockk(relaxed = true),
                    caseNamingService = mockk(relaxed = true),
                    usageRecordService = mockk(relaxed = true),
                    caseListUpdateBroadcaster = mockk(relaxed = true),
                    coroutineContext = Dispatchers.IO,
                )
            val controller = CaseSteeringController(service, users)
            val case = service.create(Case(namespaceId = namespaceId))

            fun send(
                text: String = "Also b",
                user: User = ann,
            ): UUID {
                every { users.getCurrentUser() } returns user
                return controller.sendSteeringMessage(case.id, SteeringMessageRequest(text)).id
            }

            fun say(
                text: String,
                rerunOf: UUID? = null,
            ) = service.addMessage(
                case.id,
                Actor(ann.id.toString(), "Ann Lee", ActorRole.USER),
                listOf(MessageContent.Text(text)),
                rerunOf = rerunOf,
            )

            suspend fun start() {
                say("Go")
                eventually(5.seconds) { runs.size shouldBe 1 }
            }

            suspend fun awaitIdle() = eventually(5.seconds) { service.findActiveRuntime(case.id)!!.run { statusFlow.value == CaseStatus.IDLE && !isRunning() } shouldBe true }
        }

        suspend fun test(
            agent: Agent = mockk<Agent>(),
            block: suspend Fixture.() -> Unit,
        ) = Fixture(agent).run { try { block() } finally { service.shutdown() } }

        "a running agent gets the messages of the user of its run, who can take them back until then" {
            test {
                shouldThrow<ConflictException> { send() }
                start()
                shouldThrow<AccessDeniedException> { send(user = bob) }
                listOf(" \n", "a".repeat(CaseSteeringController.MAX_CONTENT_LENGTH + 1)).forEach { shouldThrow<BadRequestException> { send(it) } }
                val taken = send()
                val takenBack = send()
                controller.takeBackSteeringMessage(case.id, takenBack)
                shouldThrow<ConflictException> { controller.takeBackSteeringMessage(case.id, takenBack) }

                val message = contexts.single().steeringInbox!!.take().single()

                message.id shouldBe taken
                message.content shouldBe listOf(MessageContent.Text("Also b"))
                message.actor shouldBe Actor(ann.id.toString(), "Ann Lee", ActorRole.USER)
                message.startsAgentTurn shouldBe false
                shouldThrow<ConflictException> { controller.takeBackSteeringMessage(case.id, taken) }
                repeat(SteeringInbox.MAX_WAITING) { send() }
                shouldThrow<ConflictException> { send() }
            }
        }

        mapOf<String, (Fixture) -> Unit>(
            "finishes" to { it.end.complete(Unit) },
            "fails" to { it.end.completeExceptionally(IllegalStateException("down")) },
            "is stopped" to { it.service.interruptCase(it.case.id) },
        ).forEach { (name, ending) ->
            "no message is accepted once the run $name, and none becomes a turn" {
                test {
                    start()
                    send()
                    ending(this)
                    awaitIdle()

                    shouldThrow<ConflictException> { send() }
                    contexts.single().steeringInbox!!.offer(mockk(relaxed = true)) shouldBe false
                    runs.size shouldBe 1
                }
            }
        }

        mapOf<String, (Fixture, UUID) -> Unit>(
            "run again" to { fixture, id -> fixture.say("Next", rerunOf = id) },
            "rewound to" to { fixture, id -> fixture.service.rewindCase(fixture.case.id, id).let { fixture.say("Next") } },
        ).forEach { (name, action) ->
            "a message that a run received can be $name: one new turn starts, from what stood before it" {
                test {
                    start()
                    val id = send()
                    end.complete(Unit)
                    awaitIdle()

                    action(this, id)
                    eventually(5.seconds) { runs.size shouldBe 2 }
                    awaitIdle()

                    runs.size shouldBe 2
                    runs[1].filterIsInstance<MessageEvent>().map { it.content.single() } shouldBe
                        listOf(MessageContent.Text("Go"), MessageContent.Text("Next"))
                }
            }
        }

        "a message sent to an agent loop is the next turn of the case, under its id and its sender, unless the loop is stopped" {
            test(mockk<AgentLoop>()) {
                start()
                val id = send()
                // Bob's message is stored, but starts no run while Ann's turn runs.
                service.addMessage(case.id, Actor(bob.id.toString(), "Bob", ActorRole.USER), listOf(MessageContent.Text("Hi")))
                end.complete(Unit)
                eventually(5.seconds) { runs.size shouldBe 2 }

                val message = runs[1].filterIsInstance<MessageEvent>().last()
                message.id shouldBe id
                message.startsAgentTurn shouldBe true
                message.actor.id shouldBe ann.id.toString()
                contexts[1].userId shouldBe ann.id
            }
            test(mockk<AgentLoop>()) {
                start()
                send()
                service.interruptCase(case.id)
                awaitIdle()
                runs.size shouldBe 1
            }
        }

        "a message waits through a hand-off for the next agent of the turn, a loop included, then becomes a turn" {
            test {
                handOffTo = "dev"
                start()
                val id = send()
                end.complete(Unit)
                eventually(5.seconds) { runs.size shouldBe 2 }
                awaitIdle()

                runs.size shouldBe 2
                contexts.map { it.steeringInbox }.distinct().size shouldBe 1
                caseEvents.findByParent(case.id).filterIsInstance<MessageEvent>().map { it.id }.filter { it == id }.size shouldBe 1
            }
            test(mockk<AgentLoop>()) {
                handOffTo = "dev"
                start()
                val id = send()
                end.complete(Unit)
                eventually(5.seconds) { runs.size shouldBe 3 }

                runs[2].filterIsInstance<MessageEvent>().last().id shouldBe id
            }
        }

        "a message waiting at a refused hand-off is dropped with the turn, not left unanswered in the log" {
            test {
                handOffTo = "nobody"
                start()
                val id = send()
                end.complete(Unit)
                eventually(5.seconds) { service.findById(case.id)!!.status shouldBe CaseStatus.KILLED }

                caseEvents.findByParent(case.id).none { it.id == id } shouldBe true
            }
        }

        "a stop drops the commands of its turn, even one queued after it" {
            test {
                start()
                service.findActiveRuntime(case.id)!!.run {
                    requestInterrupt()
                    enqueueCommand(listOf(MessageContent.Text("Stale")), Actor(ann.id.toString(), "Ann Lee", ActorRole.USER))
                }
                end.complete(Unit)
                awaitIdle()

                say("Next")
                eventually(5.seconds) { runs.size shouldBe 2 }
                awaitIdle()
                runs.size shouldBe 2
            }
        }
    })
