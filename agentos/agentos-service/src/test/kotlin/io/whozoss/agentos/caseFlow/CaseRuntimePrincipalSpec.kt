package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.run.RunOrigin
import io.whozoss.agentos.sdk.run.RunPrincipal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The principal of a run: who it acts for is fixed when its turn starts, and nothing posted afterwards changes it.
 *
 * The runs below record the [RunPrincipal] the runtime hands to `runAgent`, which is what the service turns into the
 * tool context, the credential lookups, the usage records and the log context of the run.
 */
class CaseRuntimePrincipalSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val alice = Actor(UUID.randomUUID().toString(), "Alice", ActorRole.USER)
        val bob = Actor(UUID.randomUUID().toString(), "Bob", ActorRole.USER)
        val aliceId = UUID.fromString(alice.id)
        val bobId = UUID.fromString(bob.id)

        fun text(value: String) = listOf(MessageContent.Text(value))

        fun finished(
            caseId: UUID,
            name: String,
        ) = AgentFinishedEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            agentId = UUID.nameUUIDFromBytes(name.toByteArray()),
            agentName = name,
        )

        fun selected(
            caseId: UUID,
            name: String,
        ) = AgentSelectedEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            agentId = UUID.nameUUIDFromBytes(name.toByteArray()),
            agentName = name,
        )

        /** A runtime whose agent records the principal it ran for, and lets a test act while a run is in progress. */
        class Fixture(
            inputEvents: List<CaseEvent> = emptyList(),
            val onRun: suspend (RunPrincipal, CaseRuntime) -> Unit = { _, _ -> },
        ) {
            val caseId: UUID = UUID.randomUUID()
            val principals = CopyOnWriteArrayList<RunPrincipal>()
            val stored = CopyOnWriteArrayList<CaseEvent>()
            lateinit var runtime: CaseRuntime

            init {
                runtime =
                    CaseRuntime(
                        id = caseId,
                        namespaceId = namespaceId,
                        caseCreatedAt = Instant.EPOCH,
                        updateStatusCallback = { _, _ -> },
                        storeEvent = { event -> event.also { stored += it } },
                        selectAgent = { _, _ -> listOf(selected(caseId, "helper")) },
                        isAgentAuthorized = { _, _ -> true },
                        runAgent = { name, _, _, principal, _ ->
                            principals += principal
                            onRun(principal, runtime)
                            runtime.pushEvents(listOf(finished(caseId, name)))
                        },
                        inputEvents = inputEvents,
                    )
            }
        }

        "a message another member posts during a run does not change who that run acts for" {
            runTest {
                val insideRun = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val fixture =
                    Fixture(onRun = { _, _ ->
                        insideRun.complete(Unit)
                        release.await()
                    })
                fixture.runtime.addUserMessage(alice, text("from alice"))
                val run = launch { fixture.runtime.run() }
                insideRun.await()

                // Bob posts a turn-starting message while Alice's run is in progress.
                fixture.runtime.addUserMessage(bob, text("from bob"))
                release.complete(Unit)
                run.join()

                fixture.principals.first().userId shouldBe aliceId
            }
        }

        "a queued command runs as its own author, not as whoever posted last" {
            runTest {
                val fixture = Fixture()
                fixture.runtime.addUserMessage(alice, text("first"))
                fixture.runtime.enqueueCommand(text("queued by alice"), alice)
                // Bob posts after the command was queued, before it is drained.
                fixture.runtime.enqueueCommand(text("queued by bob"), bob)
                fixture.runtime.run()

                fixture.principals.map { it.userId } shouldContainExactly listOf(aliceId, aliceId, bobId)
            }
        }

        "two members: A's run keeps A while B's queued turn runs as B" {
            runTest {
                val insideRun = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val fixture =
                    Fixture(onRun = { principal, _ ->
                        if (principal.userId == aliceId) {
                            insideRun.complete(Unit)
                            release.await()
                        }
                    })
                fixture.runtime.addUserMessage(alice, text("from alice"))
                val run = launch { fixture.runtime.run() }
                insideRun.await()
                // B's turn-starting message arrives as a queued command while A's tool is blocked.
                fixture.runtime.enqueueCommand(text("from bob"), bob)
                release.complete(Unit)
                run.join()

                fixture.principals.map { it.userId } shouldContainExactly listOf(aliceId, bobId)
            }
        }

        "the principal names the event that started the turn" {
            runTest {
                val fixture = Fixture()
                fixture.runtime.addUserMessage(alice, text("hello"))
                fixture.runtime.run()

                val message = fixture.stored.filterIsInstance<MessageEvent>().single()
                fixture.principals.single().triggeredByEventId shouldBe message.id
            }
        }

        "a redirect inside a turn keeps the principal of that turn" {
            runTest {
                val caseId = UUID.randomUUID()
                val principals = CopyOnWriteArrayList<RunPrincipal>()
                lateinit var runtime: CaseRuntime
                var calls = 0
                runtime =
                    CaseRuntime(
                        id = caseId,
                        namespaceId = namespaceId,
                        caseCreatedAt = Instant.EPOCH,
                        updateStatusCallback = { _, _ -> },
                        storeEvent = { it },
                        selectAgent = { _, _ -> listOf(selected(caseId, "first")) },
                        isAgentAuthorized = { _, _ -> true },
                        runAgent = { name, _, _, principal, _ ->
                            principals += principal
                            calls++
                            when (calls) {
                                // The first agent redirects to another one, and Bob posts in the meantime.
                                1 -> {
                                    runtime.addHumanMessage(bob, text("chatter"))
                                    runtime.pushEvents(listOf(selected(caseId, "second")))
                                }
                                else -> runtime.pushEvents(listOf(finished(caseId, name)))
                            }
                        },
                    )
                runtime.addUserMessage(alice, text("go"))
                runtime.run()

                principals.map { it.userId } shouldContainExactly listOf(aliceId, aliceId)
            }
        }

        "restart replay restores the principal from the running event" {
            runTest {
                val caseId = UUID.randomUUID()
                val trigger =
                    MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = alice, content = text("hello"))
                val running =
                    AgentRunningEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        agentId = UUID.nameUUIDFromBytes("helper".toByteArray()),
                        agentName = "helper",
                        actingUserId = aliceId,
                        triggeredByEventId = trigger.id,
                        runOrigin = RunOrigin.SCHEDULED,
                    )
                // Bob spoke after the run started, before the restart: he must not inherit Alice's run.
                val laterBob =
                    MessageEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        actor = bob,
                        content = text("late"),
                        startsAgentTurn = false,
                    )
                val principals = CopyOnWriteArrayList<RunPrincipal>()
                lateinit var runtime: CaseRuntime
                runtime =
                    CaseRuntime(
                        id = caseId,
                        namespaceId = namespaceId,
                        caseCreatedAt = Instant.EPOCH,
                        updateStatusCallback = { _, _ -> },
                        storeEvent = { it },
                        selectAgent = { _, _ -> emptyList() },
                        isAgentAuthorized = { _, _ -> true },
                        runAgent = { name, _, _, principal, _ ->
                            principals += principal
                            runtime.pushEvents(listOf(finished(caseId, name)))
                        },
                        inputEvents = listOf(trigger, selected(caseId, "helper"), running, laterBob),
                    )
                runtime.run()

                principals.single().userId shouldBe aliceId
                principals.single().triggeredByEventId shouldBe trigger.id
                principals.single().origin shouldBe RunOrigin.SCHEDULED
            }
        }

        "a run found open without a persisted identity falls back to the message that started its turn" {
            runTest {
                val caseId = UUID.randomUUID()
                val trigger =
                    MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = alice, content = text("hello"))
                // An AgentRunningEvent recorded before principals existed: no actingUserId, no triggeredByEventId.
                val legacyRunning =
                    AgentRunningEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        agentId = UUID.nameUUIDFromBytes("helper".toByteArray()),
                        agentName = "helper",
                    )
                val principals = CopyOnWriteArrayList<RunPrincipal>()
                lateinit var runtime: CaseRuntime
                runtime =
                    CaseRuntime(
                        id = caseId,
                        namespaceId = namespaceId,
                        caseCreatedAt = Instant.EPOCH,
                        updateStatusCallback = { _, _ -> },
                        storeEvent = { it },
                        selectAgent = { _, _ -> emptyList() },
                        isAgentAuthorized = { _, _ -> true },
                        runAgent = { name, _, _, principal, _ ->
                            principals += principal
                            runtime.pushEvents(listOf(finished(caseId, name)))
                        },
                        inputEvents = listOf(trigger, selected(caseId, "helper"), legacyRunning),
                    )
                runtime.run()

                principals.single().userId shouldBe aliceId
                principals.single().origin shouldBe RunOrigin.INTERACTIVE
            }
        }

        "a scheduled turn carries its origin, an interactive one does not" {
            runTest {
                val fixture = Fixture()
                fixture.runtime.addUserMessage(alice, text("scheduled"), origin = RunOrigin.SCHEDULED)
                fixture.runtime.run()
                val interactive = Fixture()
                interactive.runtime.addUserMessage(alice, text("typed"))
                interactive.runtime.run()

                fixture.principals.single().origin shouldBe RunOrigin.SCHEDULED
                interactive.principals.single().origin shouldBe RunOrigin.INTERACTIVE
            }
        }

        "an answer given on behalf of the principal keeps the run acting for the principal" {
            runTest {
                val fixture = Fixture()
                // Bob (a case admin) answers a confirmation of Alice's run: the resumed turn is still Alice's.
                fixture.runtime.addUserMessage(bob, text("yes"), actingAs = aliceId)
                fixture.runtime.run()

                fixture.principals.single().userId shouldBe aliceId
            }
        }
    })
