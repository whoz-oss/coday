package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.CaseEventServiceImpl
import io.whozoss.agentos.caseEvent.InMemoryCaseEventRepository
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.case.CaseMessageMode
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.usage.LlmUsage
import io.whozoss.agentos.usage.InMemoryUsageRecordRepository
import io.whozoss.agentos.usage.RunCostService
import io.whozoss.agentos.usage.UsageOutcome
import io.whozoss.agentos.usage.UsageRecordServiceImpl
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.springframework.security.access.AccessDeniedException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

class CaseServiceRerunSpec :
    StringSpec({
        timeout = 20_000

        fun List<CaseEvent>.texts(): List<String> =
            filterIsInstance<MessageEvent>().map { m -> m.content.filterIsInstance<MessageContent.Text>().joinToString { it.content } }

        "a re-run is persisted with rerunOf, the log keeps everything, the agent only sees the effective conversation" {
            val f = RerunFixture()
            try {
                f.send("one")
                f.send("two")
                val two = f.userMessages().last()

                f.send("two, edited", rerunOf = two.id)

                // The log is append-only: the replaced message and its answer are still there.
                val log = f.events.findByParent(f.caseId)
                log.filterIsInstance<MessageEvent>().filter { it.actor.role == ActorRole.USER }.map { it.rerunOf } shouldBe
                    listOf(null, null, two.id)
                log.texts() shouldBe listOf("one", "reply to one", "two", "reply to two", "two, edited", "reply to two, edited")

                // What the agent was handed for the re-run turn: no trace of the replaced message and of its answer.
                f.eventsSeenByRuns.last().texts() shouldBe listOf("one", "reply to one", "two, edited")
                f.service.getCaseRuntime(f.caseId).hasScheduledRestart() shouldBe false
                // Same for what its tools read through the provider of the case events.
                f.providerSnapshots.last().texts() shouldBe listOf("one", "reply to one", "two, edited")
            } finally {
                f.service.shutdown()
            }
        }

        "chained re-runs: the second one replaces the first" {
            val f = RerunFixture()
            try {
                f.send("one")
                f.send("two")
                val two = f.userMessages().last()
                f.send("two v2", rerunOf = two.id)
                val v2 = f.userMessages().last()

                f.send("two v3", rerunOf = v2.id)

                f.eventsSeenByRuns.last().texts() shouldBe listOf("one", "reply to one", "two v3")
            } finally {
                f.service.shutdown()
            }
        }

        "re-running the first message restarts the conversation from scratch" {
            val f = RerunFixture()
            try {
                f.send("one")
                f.send("two")

                f.send("one, edited", rerunOf = f.userMessages().first().id)

                f.eventsSeenByRuns.last().texts() shouldBe listOf("one, edited")
            } finally {
                f.service.shutdown()
            }
        }

        "the re-run is rehydrated the same way: a runtime rebuilt from the log sees the effective conversation" {
            val f = RerunFixture()
            try {
                f.send("one")
                f.send("two")
                f.send("two, edited", rerunOf = f.userMessages().last().id)

                f.service.getCaseRuntime(f.caseId).conversationSnapshot().texts() shouldBe
                    listOf("one", "reply to one", "two, edited", "reply to two, edited")
            } finally {
                f.service.shutdown()
            }
        }

        "the non-text parts of the replaced message are kept, only the text is replaced" {
            val f = RerunFixture()
            try {
                val audio = MessageContent.Audio(path = "voice-messages/v.webm", mimeType = "audio/webm", durationMs = 1000)
                f.send(listOf(audio, MessageContent.Text("transcript")))

                f.send("fixed transcript", rerunOf = f.userMessages().single().id)

                // addMessage stores the text first, then the non-text parts: the re-run follows the same rule.
                f.userMessages().last().content shouldContainExactly listOf(MessageContent.Text("fixed transcript"), audio)
            } finally {
                f.service.shutdown()
            }
        }

        "a re-run of a running case stops the run and restarts from the edited message" {
            runTest {
                val observer = mockk<CaseRoomObserverService>(relaxed = true)
                val usage = InMemoryUsageRecordRepository()
                val f = RerunFixture(StandardTestDispatcher(testScheduler), roomObserverService = observer, usage = usage)
                try {
                    f.service.setInvitedAgents(f.caseId, listOf(f.agentName))
                    f.sendWithoutWaiting("one")
                    testScheduler.runCurrent()
                    val one = f.userMessages().single()
                    f.hold()
                    f.sendWithoutWaiting("two")
                    testScheduler.runCurrent()
                    f.eventsSeenByRuns.size shouldBe 2

                    f.edit(one.id, "one, edited")
                    f.release()
                    testScheduler.runCurrent()

                    val log = f.events.findByParent(f.caseId)
                    val rerun = log.indexOfFirst { it is MessageEvent && it.rerunOf == one.id }
                    val two = log.indexOfFirst { it is MessageEvent && it.content == listOf(MessageContent.Text("two")) }
                    log.subList(two, rerun).filterIsInstance<AgentFinishedEvent>().size shouldBe 1
                    log.texts() shouldBe listOf("one", "reply to one", "two", "one, edited", "reply to one, edited")
                    f.eventsSeenByRuns.last().texts() shouldBe listOf("one, edited")
                    f.service.getById(f.caseId).status shouldBe CaseStatus.IDLE
                    verify(exactly = 2) { observer.onAgentTurnFinished(f.caseId, any()) }
                    verify { observer.cancel(f.caseId) }
                    usage.findAll().groupingBy { it.outcome }.eachCount() shouldBe
                        mapOf(UsageOutcome.COMPLETED to 2, UsageOutcome.INTERRUPTED to 1)
                } finally {
                    f.service.shutdown()
                }
            }
        }

        listOf("stop", "kill", "replace", "ordinary stop").forEach { action ->
            "$action while the interrupted turn is unwinding" {
                runTest {
                    val f = RerunFixture(StandardTestDispatcher(testScheduler))
                    try {
                        f.hold()
                        f.sendWithoutWaiting("one")
                        testScheduler.runCurrent()
                        val original = f.userMessages().single()
                        if (action != "ordinary stop") f.edit(original.id, "first edit")
                        when (action) {
                            "kill" -> f.service.killCase(f.caseId)
                            "replace" -> f.edit(original.id, "latest edit")
                            else -> {
                                f.service.interruptCase(f.caseId)
                                f.service.interruptCase(f.caseId)
                            }
                        }
                        f.release()
                        testScheduler.runCurrent()

                        val edits = f.userMessages().filter { it.rerunOf != null }
                        edits.texts() shouldBe if (action == "replace") listOf("latest edit") else emptyList()
                        f.eventsSeenByRuns.size shouldBe if (action == "replace") 2 else 1
                        f.service.getById(f.caseId).status shouldBe if (action == "kill") CaseStatus.KILLED else CaseStatus.IDLE
                        f.stopWarnings().size shouldBe if (action == "stop") 1 else 0
                    } finally {
                        f.service.shutdown()
                    }
                }
            }
        }

        "stopping a parent clears the child's armed request and warns on the child stream only" {
            runTest {
                val f = RerunFixture(StandardTestDispatcher(testScheduler))
                try {
                    f.hold()
                    val child = f.service.startSubCase(f.caseId, f.namespaceId, f.agentName, "task", f.userId)
                    testScheduler.runCurrent()
                    val original = f.userMessages(child.id).single()
                    val warning = async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5_000) { child.events.filterIsInstance<WarnEvent>().first() }
                    }
                    f.edit(original.id, "edited", child.id)
                    f.service.interruptCase(f.caseId)
                    f.release()
                    testScheduler.runCurrent()
                    f.userMessages(child.id).filter { it.rerunOf != null } shouldBe emptyList()
                    f.eventsSeenByRuns.size shouldBe 1
                    f.service.getById(child.id).status shouldBe CaseStatus.IDLE
                    warning.await() shouldBe f.stopWarnings(child.id).single()
                    f.stopWarnings() shouldBe emptyList()
                } finally {
                    f.service.shutdown()
                }
            }
        }

        "editing a parent preserves its restart and abandons a queued child restart" {
            runTest {
                val f = RerunFixture(StandardTestDispatcher(testScheduler))
                try {
                    val child = f.service.startSubCase(f.caseId, f.namespaceId, f.agentName, "task", f.userId)
                    testScheduler.runCurrent()
                    val childTarget = f.userMessages(child.id).single().id
                    f.hold()
                    f.sendWithoutWaiting("parent")
                    testScheduler.runCurrent()
                    val parentTarget = f.userMessages().single().id
                    f.service.resumeSubCase(child.id, f.caseId, f.agentName, "queued", f.userId, listOf(f.agentName))
                    f.edit(childTarget, "child edit", child.id)
                    f.edit(parentTarget, "parent edit")
                    f.release()
                    testScheduler.runCurrent()

                    f.eventsSeenByRuns.size shouldBe 3
                    f.eventsSeenByRuns.last().texts() shouldBe listOf("parent edit")
                    f.stopWarnings() shouldBe emptyList()
                    f.stopWarnings(child.id).size shouldBe 1
                    val afterEdit = f.events.findByParent(child.id).dropWhile { it !is MessageEvent || it.rerunOf == null }
                    afterEdit.filterIsInstance<AgentFinishedEvent>().size shouldBe 1
                    f.service.getById(child.id).status shouldBe CaseStatus.IDLE
                    f.service.getById(f.caseId).status shouldBe CaseStatus.IDLE
                } finally {
                    f.service.shutdown()
                }
            }
        }

        listOf("edit", "edit and stop", "edit and kill", "parent stop", "stop", "resume").forEach { action ->
            "$action of a queued plain sub-case turn" {
                runTest {
                    val f = RerunFixture(StandardTestDispatcher(testScheduler))
                    try {
                        val child = f.service.startSubCase(f.caseId, f.namespaceId, f.agentName, "task", f.userId)
                        testScheduler.runCurrent()
                        val original = f.userMessages(child.id).single()
                        f.service.resumeSubCase(child.id, f.caseId, f.agentName, "follow-up", f.userId, listOf(f.agentName))
                        child.statusFlow.value shouldBe CaseStatus.PENDING
                        child.isRunning() shouldBe false
                        if (action.startsWith("edit") || action == "parent stop") f.edit(original.id, "edited task", child.id)
                        when (action) {
                            "edit and stop", "stop" -> f.service.interruptCase(child.id)
                            "edit and kill" -> f.service.killCase(child.id)
                            "parent stop" -> f.service.interruptCase(f.caseId)
                        }
                        testScheduler.runCurrent()
                        val ran = action == "edit" || action == "resume"
                        f.eventsSeenByRuns.size shouldBe if (ran) 2 else 1
                        if (action == "edit") f.eventsSeenByRuns.last().texts() shouldBe listOf("edited task")
                        f.service.getById(child.id).status shouldBe if (action == "edit and kill") CaseStatus.KILLED else CaseStatus.IDLE
                        val warned = action == "edit and stop" || action == "parent stop"
                        f.stopWarnings(child.id).size shouldBe if (warned) 1 else 0
                        f.stopWarnings().size shouldBe 0
                        if (warned || action == "edit and kill") {
                            val log = f.events.findByParent(child.id)
                            val afterEdit = log.dropWhile { it !is MessageEvent || it.rerunOf == null }
                                .filterNot { it is CaseStatusEvent }
                            afterEdit.map { it::class } shouldBe listOfNotNull(
                                MessageEvent::class, AgentSelectedEvent::class, AgentFinishedEvent::class,
                                WarnEvent::class.takeIf { warned },
                            )
                            if (action == "edit and kill") f.service.reopenCase(child.id)
                            f.rehydrateAndRun(child.id)
                            f.eventsSeenByRuns.size shouldBe 1
                        }
                    } finally {
                        f.service.shutdown()
                    }
                }
            }
        }

        listOf("message", "selection", "kill").forEach { phase ->
            "cancellation while storing the re-run $phase" {
                runTest {
                    val entered = CountDownLatch(1)
                    val resumeWrite = CountDownLatch(1)
                    val blocking = AtomicBoolean(false)
                    val store = CaseEventServiceImpl(InMemoryCaseEventRepository())
                    val events = object : CaseEventService by store {
                        override fun create(entity: CaseEvent): CaseEvent {
                            val match = when (phase) {
                                "selection" -> entity is AgentSelectedEvent
                                else -> entity is MessageEvent && entity.rerunOf != null
                            }
                            if (match && blocking.compareAndSet(true, false)) {
                                entered.countDown()
                                check(resumeWrite.await(5, TimeUnit.SECONDS))
                            }
                            return store.create(entity)
                        }
                    }
                    val f = RerunFixture(StandardTestDispatcher(testScheduler), events = events)
                    try {
                        f.hold()
                        f.sendWithoutWaiting("one")
                        testScheduler.runCurrent()
                        val original = f.userMessages().single()
                        blocking.set(true)
                        f.edit(original.id, "edited")
                        val edit = async(Dispatchers.IO) { testScheduler.runCurrent() }
                        try {
                            entered.await(5, TimeUnit.SECONDS) shouldBe true
                            if (phase == "kill") f.service.killCase(f.caseId) else f.service.interruptCase(f.caseId)
                        } finally {
                            resumeWrite.countDown()
                        }
                        edit.await()
                        val log = events.findByParent(f.caseId).dropWhile { it !is MessageEvent || it.rerunOf == null }
                        log.filterIsInstance<MessageEvent>().single().rerunOf shouldBe original.id
                        log.filterIsInstance<AgentSelectedEvent>().size shouldBe if (phase == "selection") 1 else 0
                        log.filterIsInstance<AgentFinishedEvent>().size shouldBe if (phase == "selection") 1 else 0
                        f.eventsSeenByRuns.size shouldBe 1
                        f.service.getById(f.caseId).status shouldBe if (phase == "kill") CaseStatus.KILLED else CaseStatus.IDLE
                        if (phase != "kill") {
                            log.last() shouldBe f.stopWarnings().single()
                            f.rehydrateAndRun(f.caseId)
                            f.eventsSeenByRuns.size shouldBe 1
                            f.release()
                            f.sendWithoutWaiting("fresh turn")
                            testScheduler.runCurrent()
                            f.eventsSeenByRuns.size shouldBe 2
                        } else {
                            f.service.findActiveRuntime(f.caseId) shouldBe null
                            f.stopWarnings() shouldBe emptyList()
                        }
                    } finally {
                        resumeWrite.countDown()
                        f.release()
                        f.service.shutdown()
                    }
                }
            }
        }

        listOf(null, CaseMessageMode.AGENT).forEach { mode ->
            "closing the abandoned restart serializes its final event before a newer $mode turn" {
                runTest {
                    val closing = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val sending = CountDownLatch(1)
                    val blockClose = AtomicBoolean(false)
                    val store = CaseEventServiceImpl(InMemoryCaseEventRepository())
                    val events = object : CaseEventService by store {
                        override fun create(entity: CaseEvent): CaseEvent {
                            if (entity is AgentFinishedEvent && blockClose.compareAndSet(true, false)) {
                                closing.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                            }
                            return store.create(entity)
                        }
                    }
                    val f = RerunFixture(StandardTestDispatcher(testScheduler), events = events)
                    try {
                        val child = f.service.startSubCase(f.caseId, f.namespaceId, f.agentName, "task", f.userId)
                        f.keepAlive(child.id)
                        testScheduler.runCurrent()
                        val original = f.userMessages(child.id).single()
                        f.service.resumeSubCase(child.id, f.caseId, f.agentName, "queued", f.userId, listOf(f.agentName))
                        f.edit(original.id, "edited", child.id)
                        blockClose.set(true)
                        val stop = async(Dispatchers.IO) { f.service.interruptCase(child.id) }
                        try {
                            closing.await(5, TimeUnit.SECONDS) shouldBe true
                            val newer = async(Dispatchers.IO) {
                                sending.countDown()
                                f.service.addMessage(child.id, f.author, listOf(MessageContent.Text("three")),
                                    mode = mode, agentName = f.agentName.takeIf { mode != null })
                            }
                            sending.await(5, TimeUnit.SECONDS) shouldBe true
                            if (mode != null) {
                                val statusDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                                while (f.service.getById(child.id).status != CaseStatus.PENDING && System.nanoTime() < statusDeadline) {
                                    Thread.sleep(5)
                                }
                                f.service.getById(child.id).status shouldBe CaseStatus.PENDING
                            }
                            val lockDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                            while (!child.turnBoundaryLock.hasQueuedThreads() && !newer.isCompleted && System.nanoTime() < lockDeadline) {
                                Thread.sleep(5)
                            }
                            child.turnBoundaryLock.hasQueuedThreads() shouldBe true
                            release.countDown()
                            stop.await()
                            newer.await()
                        } finally {
                            release.countDown()
                        }
                        testScheduler.runCurrent()
                        val afterEdit = events.findByParent(child.id).dropWhile { it !is MessageEvent || it.rerunOf == null }
                        val closed = afterEdit.indexOfFirst { it is AgentFinishedEvent }
                        val next = afterEdit.indexOfFirst { it is MessageEvent && it.content == listOf(MessageContent.Text("three")) }
                        (closed in 1 until next) shouldBe true
                        (afterEdit.indexOf(f.stopWarnings(child.id).single()) > closed) shouldBe true
                        f.eventsSeenByRuns.size shouldBe 2
                        f.eventsSeenByRuns.last().texts().last() shouldBe "three"
                        f.service.getById(child.id).status shouldBe CaseStatus.IDLE
                    } finally {
                        release.countDown()
                        f.close()
                    }
                }
            }

            "a newer $mode turn written before finalization is not closed by the abandoned restart" {
                runTest {
                    val f = RerunFixture(StandardTestDispatcher(testScheduler))
                    try {
                        val child = f.service.startSubCase(f.caseId, f.namespaceId, f.agentName, "task", f.userId)
                        testScheduler.runCurrent()
                        val original = f.userMessages(child.id).single()
                        f.service.resumeSubCase(child.id, f.caseId, f.agentName, "follow-up", f.userId, listOf(f.agentName))
                        f.edit(original.id, "edited", child.id)
                        f.service.beforeFinalizeAbandoned = { runtime ->
                            if (runtime === child) {
                                f.service.addMessage(child.id, f.author, listOf(MessageContent.Text("three")),
                                    mode = mode, agentName = f.agentName.takeIf { mode != null })
                            }
                        }
                        f.service.interruptCase(child.id)
                        val afterEdit = f.events.findByParent(child.id).dropWhile { it !is MessageEvent || it.rerunOf == null }
                        afterEdit.filterIsInstance<AgentFinishedEvent>() shouldBe emptyList()
                        f.stopWarnings(child.id).size shouldBe 1
                        testScheduler.runCurrent()
                        f.eventsSeenByRuns.size shouldBe 2
                        f.eventsSeenByRuns.last().texts().last() shouldBe "three"
                        f.service.getById(child.id).status shouldBe CaseStatus.IDLE
                        f.rehydrateAndRun(child.id)
                        f.eventsSeenByRuns.size shouldBe 2
                    } finally {
                        f.service.shutdown()
                    }
                }
            }
        }

        "only the owner of an unstarted replay can leave a marker for the stopper" {
            val f = RerunFixture()
            try {
                val runtime = f.service.getCaseRuntime(f.caseId)
                val owner = checkNotNull(runtime.claimAdmission())
                runtime.addUserMessage(f.author, listOf(MessageContent.Text("edited")), owner = owner) shouldBe true
                val target = f.userMessages().single()
                runtime.markRestartLaunched(owner) shouldBe true
                runtime.takeAbandonedRestart() shouldBe null
                runtime.requestInterrupt()
                runtime.markRestartLaunched(owner) shouldBe false
                runtime.run(owner)
                val abandoned = checkNotNull(runtime.takeAbandonedRestart())
                abandoned.messageId shouldBe target.id
                runtime.takeAbandonedRestart() shouldBe null
                runtime.closeAbandonedTurn(abandoned) shouldBe true
                runtime.closeAbandonedTurn(abandoned) shouldBe true
                f.events.findByParent(f.caseId).filterIsInstance<AgentFinishedEvent>().size shouldBe 1
                runtime.addUserMessage(f.author, listOf(MessageContent.Text("new turn")))
                runtime.closeAbandonedTurn(abandoned) shouldBe false
                f.events.findByParent(f.caseId).filterIsInstance<AgentFinishedEvent>().size shouldBe 1
                runtime.releaseAdmission(owner)
            } finally {
                f.service.shutdown()
            }
        }

        "a request remains unarmed until its own stop completes" {
            val f = RerunFixture()
            try {
                val runtime = f.service.getCaseRuntime(f.caseId)
                val first = CaseRuntime.RestartRequest(f.author, listOf(MessageContent.Text("A")), UUID.randomUUID(), null)
                val second = first.copy(content = listOf(MessageContent.Text("B")))
                runtime.claimPending() shouldBe CaseStatus.PENDING
                runtime.scheduleRestartIfRunning(first) shouldBe true
                runtime.takeScheduledRestart() shouldBe null
                runtime.scheduleRestartIfRunning(second) shouldBe true
                runtime.armScheduledRestart(first)
                runtime.takeScheduledRestart() shouldBe null
                runtime.armScheduledRestart(second)
                runtime.takeScheduledRestart() shouldBe second
                listOf(runtime::requestKill, runtime::requestShutdownStop).forEach { stop ->
                    runtime.scheduleRestartIfRunning(first) shouldBe true
                    stop()
                    runtime.armScheduledRestart(first)
                    runtime.hasScheduledRestart() shouldBe false
                    runtime.takeScheduledRestart() shouldBe null
                }
            } finally {
                f.service.shutdown()
            }
        }

        "a competing pending turn prevents replay and warns rather than writing the edit" {
            runTest {
                val f = RerunFixture(StandardTestDispatcher(testScheduler))
                try {
                    val child = f.service.startSubCase(f.caseId, f.namespaceId, f.agentName, "task", f.userId)
                    testScheduler.runCurrent()
                    val target = f.userMessages(child.id).single().id
                    f.service.resumeSubCase(child.id, f.caseId, f.agentName, "queued", f.userId, listOf(f.agentName))
                    f.service.beforeFinalizeAbandoned = { runtime ->
                        if (runtime === child) runtime.claimPending() shouldBe CaseStatus.PENDING
                    }
                    f.edit(target, "edited", child.id)
                    testScheduler.runCurrent()
                    f.userMessages(child.id).none { it.rerunOf != null } shouldBe true
                    f.events.findByParent(child.id).filterIsInstance<WarnEvent>().single().message shouldBe
                        "Another turn started before the edited message could be run again. Send it again."
                    f.eventsSeenByRuns.size shouldBe 1
                } finally {
                    f.service.shutdown()
                }
            }
        }

        "the old turn can end normally while the edit is waiting to stop it" {
            runTest {
                val reached = CountDownLatch(1)
                val release = CountDownLatch(1)
                val block = AtomicBoolean(false)
                val inner = InMemoryCaseRepository()
                val repository = object : CaseRepository by inner {
                    override fun findActiveDescendants(caseId: UUID): List<Case> {
                        if (block.compareAndSet(true, false)) {
                            reached.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        return inner.findActiveDescendants(caseId)
                    }
                }
                val f = RerunFixture(StandardTestDispatcher(testScheduler), repository = repository)
                try {
                    f.keepAlive(f.caseId)
                    f.hold()
                    f.sendWithoutWaiting("one")
                    testScheduler.runCurrent()
                    val original = f.userMessages().single()
                    block.set(true)
                    val edit = async(Dispatchers.IO) { f.edit(original.id, "edited") }
                    try {
                        reached.await(5, TimeUnit.SECONDS) shouldBe true
                        f.release()
                        testScheduler.runCurrent()
                        f.eventsSeenByRuns.size shouldBe 1
                        f.userMessages().single().id shouldBe original.id
                        f.service.getById(f.caseId).status shouldBe CaseStatus.IDLE
                    } finally {
                        release.countDown()
                    }
                    edit.await()
                    testScheduler.runCurrent()
                    f.eventsSeenByRuns.last().texts() shouldBe listOf("edited")
                    f.events.findByParent(f.caseId).texts().last() shouldBe "reply to edited"
                    f.service.getById(f.caseId).status shouldBe CaseStatus.IDLE
                } finally {
                    release.countDown()
                    f.close()
                }
            }
        }

        listOf(false, true).forEach { stop ->
            "a ${if (stop) "Stop" else "second edit"} waits for the first edit's stop passes" {
                runTest {
                    val reached = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val secondStarted = CountDownLatch(1)
                    val firstLookup = AtomicBoolean(false)
                    val store = InMemoryCaseRepository()
                    val repository = object : CaseRepository by store {
                        override fun findActiveDescendants(caseId: UUID): List<Case> {
                            if (firstLookup.compareAndSet(true, false)) {
                                reached.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                            }
                            return store.findActiveDescendants(caseId)
                        }
                    }
                    val f = RerunFixture(StandardTestDispatcher(testScheduler), repository = repository)
                    try {
                        f.keepAlive(f.caseId)
                        f.hold()
                        f.sendWithoutWaiting("one")
                        testScheduler.runCurrent()
                        val target = f.userMessages().single().id
                        firstLookup.set(true)
                        val first = async(Dispatchers.IO) { f.edit(target, "A") }
                        try {
                            reached.await(5, TimeUnit.SECONDS) shouldBe true
                            val runtime = f.service.getCaseRuntime(f.caseId)
                            val second = async(Dispatchers.IO) {
                                secondStarted.countDown()
                                if (stop) f.service.interruptCase(f.caseId) else f.edit(target, "B")
                            }
                            secondStarted.await(5, TimeUnit.SECONDS) shouldBe true
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                            while (!runtime.editLock.hasQueuedThreads() && !second.isCompleted && System.nanoTime() < deadline) {
                                Thread.sleep(5)
                            }
                            runtime.editLock.hasQueuedThreads() shouldBe true
                            release.countDown()
                            first.await()
                            second.await()
                        } finally {
                            release.countDown()
                        }
                        f.release()
                        testScheduler.runCurrent()
                        f.eventsSeenByRuns.last().texts() shouldBe listOf(if (stop) "one" else "B")
                        if (!stop) f.userMessages().filter { it.rerunOf != null }.texts() shouldBe listOf("B")
                        f.eventsSeenByRuns.size shouldBe if (stop) 1 else 2
                        f.stopWarnings().size shouldBe if (stop) 1 else 0
                        f.service.getById(f.caseId).status shouldBe CaseStatus.IDLE
                        if (stop) {
                            f.rehydrateAndRun(f.caseId)
                            f.eventsSeenByRuns.size shouldBe 1
                        }
                    } finally {
                        release.countDown()
                        f.close()
                    }
                }
            }
        }

        "only the author of a message can re-run it" {
            val f = RerunFixture()
            try {
                f.send("one")
                val stranger = Actor(UUID.randomUUID().toString(), "Bob", ActorRole.USER)

                shouldThrow<AccessDeniedException> {
                    f.service.addMessage(f.caseId, stranger, listOf(MessageContent.Text("mine now")), rerunOf = f.userMessages().single().id)
                }

                f.userMessages().size shouldBe 1
            } finally {
                f.service.shutdown()
            }
        }

        "the target must be a user message: an agent message, an unknown id and an event of another case are refused" {
            val f = RerunFixture()
            val other = RerunFixture()
            try {
                f.send("one")
                other.send("elsewhere")
                val agentMessage = f.events.findByParent(f.caseId).filterIsInstance<MessageEvent>().first { it.actor.role == ActorRole.AGENT }
                val ofOtherCase = other.userMessages().single()

                listOf(agentMessage.id, UUID.randomUUID(), ofOtherCase.id).forEach { target ->
                    shouldThrow<BadRequestException> {
                        f.service.addMessage(f.caseId, f.author, listOf(MessageContent.Text("x")), rerunOf = target)
                    }
                }
            } finally {
                f.service.shutdown()
                other.service.shutdown()
            }
        }

        "rerunOf and answerToEventId are mutually exclusive" {
            val f = RerunFixture()
            try {
                f.send("one")

                shouldThrow<BadRequestException> {
                    f.service.addMessage(
                        f.caseId,
                        f.author,
                        listOf(MessageContent.Text("x")),
                        answerToEventId = UUID.randomUUID(),
                        rerunOf = f.userMessages().single().id,
                    )
                }
            } finally {
                f.service.shutdown()
            }
        }

        "a message that is no longer in the conversation cannot be re-run" {
            val f = RerunFixture()
            try {
                f.send("one")
                f.send("two")
                val two = f.userMessages().last()
                f.send("two, edited", rerunOf = two.id)

                shouldThrow<ConflictException> {
                    f.service.addMessage(f.caseId, f.author, listOf(MessageContent.Text("again")), rerunOf = two.id)
                }
            } finally {
                f.service.shutdown()
            }
        }

        "the text of a re-run cannot be empty" {
            val f = RerunFixture()
            try {
                f.send("one")

                shouldThrow<BadRequestException> {
                    f.service.addMessage(f.caseId, f.author, listOf(MessageContent.Text("   ")), rerunOf = f.userMessages().single().id)
                }
            } finally {
                f.service.shutdown()
            }
        }
    })

/**
 * Real [CaseServiceImpl] on in-memory stores. The agent answers "reply to <last user text>" and records what it
 * is handed (the events of the run, and what the provider of the case events returns when it finishes).
 */
internal class RerunFixture(
    private val coroutineContext: CoroutineContext = Dispatchers.IO,
    val events: CaseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository()),
    private val repository: CaseRepository = InMemoryCaseRepository(),
    roomObserverService: CaseRoomObserverService? = null,
    launchGate: CaseLaunchGate? = null,
    usage: InMemoryUsageRecordRepository? = null,
) {
    val namespaceId = UUID.randomUUID()
    val userId = UUID.randomUUID()
    val agentName = "rerun-agent"
    private val agentId = UUID.randomUUID()
    val eventsSeenByRuns = CopyOnWriteArrayList<List<CaseEvent>>()
    val providerSnapshots = CopyOnWriteArrayList<List<CaseEvent>>()
    val author = Actor(userId.toString(), "Rerun User", ActorRole.USER)

    @Volatile
    private var gate: CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { it.complete(Unit) }

    private val agents =
        mockk<AgentService> {
            every { resolveAgentName(any(), any(), any()) } returns agentName
            coEvery { findAgentByName(agentName, any(), any()) } answers {
                val context = secondArg<AgentExecutionContext>()
                object : Agent {
                    override val metadata = EntityMetadata(id = agentId)
                    override val name = agentName
                    override val llmProvider = "deterministic-provider"
                    override val llmModel = "deterministic-model"

                    override fun run(
                        events: List<CaseEvent>,
                        shouldContinue: () -> Boolean,
                    ): Flow<CaseEvent> =
                        flow {
                            eventsSeenByRuns.add(events)
                            context.usageAccumulator?.let {
                                it.beforeCall().join()
                                it.record(LlmUsage(totalTokens = 10, estimatedCostUsd = 0.001))
                            }
                            gate.await()
                            providerSnapshots.add(context.caseEventsProvider())
                            val lastUserText =
                                events
                                    .filterIsInstance<MessageEvent>()
                                    .last { it.actor.role == ActorRole.USER }
                                    .content
                                    .filterIsInstance<MessageContent.Text>()
                                    .joinToString { it.content }
                            emit(
                                MessageEvent(
                                    namespaceId = namespaceId,
                                    caseId = checkNotNull(context.caseId),
                                    actor = Actor(agentId.toString(), agentName, ActorRole.AGENT),
                                    content = listOf(MessageContent.Text("reply to $lastUserText")),
                                ),
                            )
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = checkNotNull(context.caseId),
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                }
            }
        }
    private val user = User(metadata = EntityMetadata(id = userId), externalId = "rerun-user", email = "rerun@example.test")
    private val namespaces = mockk<NamespaceService> {
        every { findById(namespaceId) } returns
            Namespace(metadata = EntityMetadata(id = namespaceId), name = "rerun", defaultAgentName = agentName)
        every { resolveRunCostThreshold(namespaceId) } returns null
    }
    private val usageConfig = UsageConfigProperties(enabled = usage != null)
    private val records = UsageRecordServiceImpl(usage ?: InMemoryUsageRecordRepository())

    private fun newService(roomObserverService: CaseRoomObserverService?, launchGate: CaseLaunchGate?) =
        CaseServiceImpl(
            agentService = agents,
            agentConfigService =
                mockk<AgentConfigService> {
                    every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns
                        listOf(AgentConfig(namespaceId = namespaceId, name = agentName))
                },
            agentConfigProperties = AgentConfigProperties(),
            caseRepository = repository,
            caseEventService = events,
            userService =
                mockk<UserService> {
                    every { findById(userId) } returns user
                    every { getById(userId) } returns user
                },
            namespaceService = namespaces,
            caseConfig = CaseConfigProperties(),
            permissionService = mockk(relaxed = true),
            promptService = mockk(relaxed = true),
            caseNamingService = mockk(relaxed = true),
            limitsConfig = LimitsConfigProperties(),
            usageRecordService = records,
            usageConfig = usageConfig,
            runCostService = if (usageConfig.enabled) RunCostService(repository, events, namespaces, records, usageConfig) else null,
            caseListUpdateBroadcaster = mockk(relaxed = true),
            coroutineContext = coroutineContext,
            roomObserverService = roomObserverService,
            caseLaunchGate = launchGate,
        )
    val service = newService(roomObserverService, launchGate)
    private val case = service.create(Case(namespaceId = namespaceId))
    val caseId: UUID = case.id
    private val subscriberScope = CoroutineScope(Dispatchers.Unconfined)

    fun keepAlive(id: UUID = caseId) {
        val runtime = service.getCaseRuntime(id)
        subscriberScope.launch { runtime.events.collect {} }
    }

    fun close() {
        subscriberScope.cancel()
        service.shutdown()
    }

    fun userMessages(id: UUID = caseId): List<MessageEvent> =
        events.findByParent(id).filterIsInstance<MessageEvent>().filter { it.actor.role == ActorRole.USER }

    fun edit(target: UUID, text: String, id: UUID = caseId) {
        service.addMessage(id, author, listOf(MessageContent.Text(text)), rerunOf = target)
    }

    fun stopWarnings(id: UUID = caseId): List<WarnEvent> =
        events.findByParent(id).filterIsInstance<WarnEvent>().filter { it.message == CaseServiceImpl.RERUN_STOPPED_MESSAGE }

    suspend fun rehydrateAndRun(id: UUID) {
        val other = newService(null, null)
        try {
            other.getCaseRuntime(id).run()
        } finally {
            // The fixture shares storage between the two services; don't leave it marked KILLED.
            other.shutdown()
            other.reopenCase(id)
        }
    }

    fun hold() {
        gate = CompletableDeferred()
    }

    fun release() {
        gate.complete(Unit)
    }

    /** IDLE is published before run() lets go of the runtime: wait for the release too, like the other specs. */
    suspend fun awaitIdleRelease() {
        val runtime = service.getCaseRuntime(caseId)
        withTimeout(8_000) { while (runtime.isRunning()) delay(5) }
    }

    suspend fun send(
        text: String,
        rerunOf: UUID? = null,
    ) = send(listOf(MessageContent.Text(text)), rerunOf)

    suspend fun send(
        content: List<MessageContent>,
        rerunOf: UUID? = null,
    ) = coroutineScope {
        val runtime = service.getCaseRuntime(caseId)
        val idle =
            async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(8_000) {
                    runtime.events.filterIsInstance<CaseStatusEvent>().first { it.status == CaseStatus.IDLE }
                }
            }
        runtime.subscriptionCount.first { it >= 1 }
        service.addMessage(caseId, author, content, rerunOf = rerunOf)
        idle.await()
        awaitIdleRelease()
    }

    fun sendWithoutWaiting(text: String) {
        service.addMessage(caseId, author, listOf(MessageContent.Text(text)))
    }
}
