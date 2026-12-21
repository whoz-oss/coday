package io.whozoss.agentos.caseEvent

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseConfigProperties
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.bufferedFrames
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [CaseEventSseController.streamEvents].
 *
 * All controller instances are built with sseHeartbeatIntervalMs set to a very large
 * value (Long.MAX_VALUE) so the heartbeat coroutine never fires during the test.
 * Tests that specifically exercise the heartbeat/disconnect path set a short interval
 * and drive the disconnect themselves.
 *
 * The live events come from a real [InMemoryCaseEventBus]: no runtime is ever created, which is the point, since the
 * stream must not depend on one.
 *
 * Validates the connection scenarios:
 * 1. Non-terminal case — history replayed, live bus subscribed, stream kept open, presence and hand raises sent.
 * 2. Terminal case     — history replayed, emitter completed, nothing subscribed.
 * 3. Unknown case      — refused with a 404, never served as an empty stream (#1616).
 */
class CaseEventSseControllerUnitSpec : StringSpec() {
    val namespaceId: UUID = UUID.randomUUID()
    val userActor = Actor(id = "u1", displayName = "User", role = ActorRole.USER)

    fun msgEvent(
        caseId: UUID,
        timestamp: Instant = Instant.now(),
    ) = MessageEvent(
        metadata = EntityMetadata(),
        namespaceId = namespaceId,
        caseId = caseId,
        timestamp = timestamp,
        actor = userActor,
        content = listOf(MessageContent.Text("hello")),
    )

    fun warnEvent(caseId: UUID) =
        WarnEvent(
            metadata = EntityMetadata(),
            namespaceId = namespaceId,
            caseId = caseId,
            message = "something happened",
        )

    /** Waits until what the emitter holds satisfies [condition]; fails after two seconds. */
    suspend fun SseEmitter.writtenWhere(condition: (String) -> Boolean): String =
        withTimeout(2000) {
            var text = bufferedFrames()
            while (!condition(text)) {
                delay(10)
                text = bufferedFrames()
            }
            text
        }

    /**
     * Whether the emitter was completed, normally or with an error. Spring refuses any send on a completed emitter,
     * which is what the probe observes (it adds one comment frame to what the emitter holds when it is still open).
     */
    fun SseEmitter.isCompleted(): Boolean =
        try {
            send(SseEmitter.event().comment("probe"))
            false
        } catch (e: IllegalStateException) {
            true
        }

    suspend fun SseEmitter.awaitCompleted() =
        withTimeout(2000) {
            while (!isCompleted()) delay(10)
        }

    /** Waits until [count] collectors listen to [caseId] on the bus. */
    suspend fun CaseEventBus.awaitSubscribers(
        caseId: UUID,
        count: Int = 1,
    ) = withTimeout(2000) { subscriberCount(caseId).first { it >= count } }

    /** How many frames carry the event [event], counted on their `id:` line. */
    fun String.framesOf(event: CaseEvent): Int = Regex(Regex.escape("id:${event.id}")).findAll(this).count()

    fun caseOf(
        caseId: UUID,
        status: CaseStatus = CaseStatus.IDLE,
    ) = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId, status = status)

    /** A case service that knows only [caseId]: any call to a runtime accessor fails the test through its verify. */
    fun caseServiceOf(
        caseId: UUID,
        status: CaseStatus = CaseStatus.IDLE,
    ): CaseService = mockk<CaseService> { every { findById(caseId, any()) } returns caseOf(caseId, status) }

    fun eventServiceOf(
        caseId: UUID,
        history: List<CaseEvent> = emptyList(),
    ): CaseEventService = mockk<CaseEventService> { every { findByParent(caseId) } returns history }

    fun controllerOf(
        caseService: CaseService,
        caseEventService: CaseEventService,
        bus: CaseEventBus = InMemoryCaseEventBus(),
        heartbeatIntervalMs: Long = Long.MAX_VALUE,
        presenceRegistry: CasePresenceRegistry? = null,
        userService: UserService? = null,
        handRaiseRegistry: CaseHandRaiseRegistry? = null,
    ) = CaseEventSseController(
        caseService = caseService,
        caseEventService = caseEventService,
        caseConfig = CaseConfigProperties(sseHeartbeatIntervalMs = heartbeatIntervalMs),
        presenceRegistry = presenceRegistry,
        userService = userService,
        handRaiseRegistry = handRaiseRegistry,
        caseEventBus = bus,
    )

    fun streamController(
        caseId: UUID,
        registry: CaseHandRaiseRegistry,
        bus: CaseEventBus = InMemoryCaseEventBus(),
    ) = controllerOf(caseServiceOf(caseId), eventServiceOf(caseId), bus = bus, handRaiseRegistry = registry)

    init {
        // -------------------------------------------------------------------------
        // Hand raises — on every stream of a non-terminal case, no flag needed
        // -------------------------------------------------------------------------

        "a stream sends the raised hands at once, then the new list at each change" {
            val caseId = UUID.randomUUID()
            val registry = CaseHandRaiseRegistry()
            registry.replaceAll(caseId, listOf(HandRaise("qa", "flaky test", Instant.parse("2026-01-01T10:00:00Z"))))

            val emitter = streamController(caseId, registry).streamEvents(caseId)

            val snapshot = emitter.writtenWhere { it.contains("event:case-hand-raises") }
            snapshot shouldContain "agentName=qa"
            snapshot shouldContain "reason=flaky test"
            snapshot shouldContain "raisedAt=2026-01-01T10:00:00Z"

            registry.dismiss(caseId, "qa")

            val afterDismiss = emitter.writtenWhere { it.split("event:case-hand-raises").size == 3 }
            afterDismiss shouldContain "{handRaises=[]}"
            emitter.complete()
        }

        "a stream of a case where nobody raised a hand starts with an empty list" {
            val caseId = UUID.randomUUID()

            val emitter = streamController(caseId, CaseHandRaiseRegistry()).streamEvents(caseId)

            emitter.writtenWhere { it.contains("{handRaises=[]}") } shouldContain "event:case-hand-raises"
            emitter.complete()
        }

        "the hand raises channel is the stable case-hand-raises frame" {
            CaseEventSseController.CASE_HAND_RAISES_CHANNEL shouldBe "case-hand-raises"
        }

        // -------------------------------------------------------------------------
        // Presence — on every stream of a non-terminal case, no flag needed
        // -------------------------------------------------------------------------

        "a stream sends the presence of the viewer without any collaborative parameter" {
            val caseId = UUID.randomUUID()
            val user = User(externalId = "viewer")
            val users = mockk<UserService> { every { getCurrentUser() } returns user }
            val presence = CasePresenceRegistry()
            val controller =
                controllerOf(
                    caseServiceOf(caseId),
                    eventServiceOf(caseId),
                    presenceRegistry = presence,
                    userService = users,
                )

            val emitter = controller.streamEvents(caseId)

            val frames = emitter.writtenWhere { it.contains("event:case-presence") }
            frames shouldContain "userIds=[${user.id}]"
            presence.usersOf(caseId) shouldBe setOf(user.id)
            emitter.complete()
        }

        "collaborative true and false produce the same frames" {
            val framesByFlag =
                listOf(true, false).map { collaborative ->
                    val caseId = UUID.randomUUID()
                    val user = User(externalId = "viewer")
                    val controller =
                        controllerOf(
                            caseServiceOf(caseId),
                            eventServiceOf(caseId),
                            presenceRegistry = CasePresenceRegistry(),
                            userService = mockk<UserService> { every { getCurrentUser() } returns user },
                            handRaiseRegistry = CaseHandRaiseRegistry(),
                        )

                    val emitter = controller.streamEvents(caseId, collaborative = collaborative)

                    val frames =
                        emitter.writtenWhere {
                            it.contains("event:case-presence") && it.contains("event:case-hand-raises")
                        }
                    emitter.complete()
                    Regex("event:([a-z-]+)").findAll(frames).map { it.groupValues[1] }.toSet()
                }

            framesByFlag[0] shouldBe setOf("case-presence", "case-hand-raises")
            framesByFlag[1] shouldBe framesByFlag[0]
        }

        "SSE protocol uses stable case-event channel" {
            CaseEventSseController.CASE_EVENT_CHANNEL shouldBe "case-event"
        }

        // -------------------------------------------------------------------------
        // No runtime needed — the stream lives on the bus
        // -------------------------------------------------------------------------

        "a stream of a case without runtime stays open and delivers an event published afterwards" {
            val caseId = UUID.randomUUID()
            val bus = InMemoryCaseEventBus()
            val service = caseServiceOf(caseId)
            val controller = controllerOf(service, eventServiceOf(caseId), bus = bus)

            val emitter = controller.streamEvents(caseId, includePreviousEvents = false)

            bus.awaitSubscribers(caseId)
            emitter.isCompleted() shouldBe false

            val event = msgEvent(caseId)
            bus.publish(event) shouldBe true

            emitter.writtenWhere { it.framesOf(event) == 1 }
            emitter.isCompleted() shouldBe false
            // The reader neither restores a runtime nor looks one up.
            verify(exactly = 0) { service.getCaseRuntime(any()) }
            verify(exactly = 0) { service.findActiveRuntime(any()) }
        }

        "a stream of a case with history and without runtime stays open after the replay" {
            val caseId = UUID.randomUUID()
            val history = msgEvent(caseId, Instant.ofEpochMilli(1000))
            val bus = InMemoryCaseEventBus()
            val service = caseServiceOf(caseId, CaseStatus.CREATED)
            val emitter = controllerOf(service, eventServiceOf(caseId, listOf(history)), bus = bus).streamEvents(caseId)

            emitter.writtenWhere { it.framesOf(history) == 1 }
            bus.awaitSubscribers(caseId)

            val live = warnEvent(caseId)
            bus.publish(live)

            emitter.writtenWhere { it.framesOf(live) == 1 }
            emitter.isCompleted() shouldBe false
            verify(exactly = 0) { service.getCaseRuntime(any()) }
            verify(exactly = 0) { service.findActiveRuntime(any()) }
        }

        "live events published during the history replay are delivered once, after the history" {
            val caseId = UUID.randomUUID()
            val persisted = msgEvent(caseId, Instant.ofEpochMilli(1000))
            val liveOnly = warnEvent(caseId)
            val bus = InMemoryCaseEventBus()
            val replayStarted = CountDownLatch(1)
            val replayMayFinish = CountDownLatch(1)
            val eventService =
                mockk<CaseEventService> {
                    every { findByParent(caseId) } answers {
                        replayStarted.countDown()
                        replayMayFinish.await(5, TimeUnit.SECONDS)
                        listOf(persisted)
                    }
                }
            val emitter = controllerOf(caseServiceOf(caseId), eventService, bus = bus).streamEvents(caseId)

            replayStarted.await(2, TimeUnit.SECONDS) shouldBe true
            // Already persisted, so also read by the replay: it must reach the client once. Then an event the
            // replay will not see.
            bus.publish(persisted)
            bus.publish(liveOnly)
            replayMayFinish.countDown()

            val frames = emitter.writtenWhere { it.framesOf(liveOnly) == 1 }
            frames.framesOf(persisted) shouldBe 1
            (frames.indexOf("id:${persisted.id}") < frames.indexOf("id:${liveOnly.id}")) shouldBe true
        }

        "a saturated bus closes the stream so that the client replays" {
            val caseId = UUID.randomUUID()
            val bus = FakeCaseEventBus()
            val emitter = controllerOf(caseServiceOf(caseId), eventServiceOf(caseId), bus = bus).streamEvents(caseId)

            withTimeout(2000) {
                bus.events.subscriptionCount.first { it >= 1 }
                // The watcher drops the value it starts from: it must be collecting before the failure is counted.
                bus.failures.subscriptionCount.first { it >= 1 }
            }
            delay(100) // let the watcher read its starting value
            emitter.isCompleted() shouldBe false

            bus.failures.value = 1L

            emitter.awaitCompleted()
            // The connection scope was cancelled with it: nobody collects the bus anymore.
            withTimeout(2000) { bus.events.subscriptionCount.first { it == 0 } }
        }

        // -------------------------------------------------------------------------
        // Unknown case — refused, so that the client gives up instead of reconnecting
        // -------------------------------------------------------------------------

        "unknown case: refuses the stream instead of completing an empty one" {
            val caseId = UUID.randomUUID()
            val caseService = mockk<CaseService> { every { findById(caseId, any()) } returns null }
            val caseEventService = mockk<CaseEventService>()
            val bus = InMemoryCaseEventBus()

            val controller = controllerOf(caseService, caseEventService, bus = bus)

            shouldThrow<ResourceNotFoundException> { controller.streamEvents(caseId) }

            // Refused before any work: no history read, no runtime looked up, nobody subscribed.
            verify(exactly = 0) { caseEventService.findByParent(caseId) }
            verify(exactly = 0) { caseService.findActiveRuntime(caseId) }
            verify(exactly = 0) { caseService.getCaseRuntime(caseId) }
            bus.subscriberCount(caseId).value shouldBe 0
        }

        // -------------------------------------------------------------------------
        // Terminal case — history, then the end of the stream, nothing live
        // -------------------------------------------------------------------------

        listOf(CaseStatus.KILLED, CaseStatus.ERROR).forEach { status ->
            "terminal case ($status): replays persisted events, completes the emitter and subscribes to nothing" {
                val caseId = UUID.randomUUID()
                val history = listOf(msgEvent(caseId, Instant.ofEpochMilli(1000)), warnEvent(caseId))
                val bus = InMemoryCaseEventBus()
                val service = caseServiceOf(caseId, status)
                val presence = CasePresenceRegistry()
                val controller =
                    controllerOf(
                        service,
                        eventServiceOf(caseId, history),
                        bus = bus,
                        presenceRegistry = presence,
                        userService = mockk<UserService> { every { getCurrentUser() } returns User(externalId = "viewer") },
                        handRaiseRegistry = CaseHandRaiseRegistry(),
                    )

                val emitter = controller.streamEvents(caseId)

                emitter.awaitCompleted()
                val frames = emitter.bufferedFrames()
                history.forEach { frames.framesOf(it) shouldBe 1 }
                (frames.indexOf("id:${history[0].id}") < frames.indexOf("id:${history[1].id}")) shouldBe true
                frames shouldNotContain "event:case-presence"
                frames shouldNotContain "event:case-hand-raises"
                presence.usersOf(caseId) shouldBe emptySet()
                bus.subscriberCount(caseId).value shouldBe 0
                verify(exactly = 0) { service.getCaseRuntime(any()) }
                verify(exactly = 0) { service.findActiveRuntime(any()) }
            }
        }

        "terminal case with no events: completes the emitter without error" {
            val caseId = UUID.randomUUID()
            val latch = CountDownLatch(1)
            val eventService =
                mockk<CaseEventService> {
                    every { findByParent(caseId) } answers {
                        latch.countDown()
                        emptyList()
                    }
                }
            val controller = controllerOf(caseServiceOf(caseId, CaseStatus.KILLED), eventService)

            val emitter = controller.streamEvents(caseId)

            latch.await(2, TimeUnit.SECONDS) shouldBe true
            emitter.awaitCompleted()
            verify(exactly = 1) { eventService.findByParent(caseId) }
        }

        "terminal case without includePreviousEvents: completes without reading history" {
            val caseId = UUID.randomUUID()
            val eventService = eventServiceOf(caseId)
            val controller = controllerOf(caseServiceOf(caseId, CaseStatus.ERROR), eventService)

            val emitter = controller.streamEvents(caseId, includePreviousEvents = false)

            emitter.awaitCompleted()
            verify(exactly = 0) { eventService.findByParent(caseId) }
        }

        // -------------------------------------------------------------------------
        // Non-terminal case — history replayed, bus subscribed
        // -------------------------------------------------------------------------

        "omitted includePreviousEvents replays persisted events" {
            val caseId = UUID.randomUUID()
            val caseEventService = eventServiceOf(caseId)
            val controller = controllerOf(caseServiceOf(caseId), caseEventService)

            controller.streamEvents(caseId)

            verify(timeout = 2000, exactly = 1) { caseEventService.findByParent(caseId) }
        }

        "case with history: history is queried and the bus is subscribed" {
            val caseId = UUID.randomUUID()
            val history = msgEvent(caseId)
            val bus = InMemoryCaseEventBus()
            val caseEventService = eventServiceOf(caseId, listOf(history))
            val controller = controllerOf(caseServiceOf(caseId), caseEventService, bus = bus)

            val emitter = controller.streamEvents(caseId)

            verify(timeout = 2000, exactly = 1) { caseEventService.findByParent(caseId) }
            bus.awaitSubscribers(caseId)
            emitter.writtenWhere { it.framesOf(history) == 1 }
        }

        "case with no history: subscribes to the bus without error" {
            val caseId = UUID.randomUUID()
            val bus = InMemoryCaseEventBus()
            val caseEventService = eventServiceOf(caseId)
            val controller = controllerOf(caseServiceOf(caseId), caseEventService, bus = bus)

            val emitter = controller.streamEvents(caseId)

            verify(timeout = 2000, exactly = 1) { caseEventService.findByParent(caseId) }
            bus.awaitSubscribers(caseId)
            emitter.isCompleted() shouldBe false
        }

        "the stream writes a frame before the handler returns, so that its response headers leave at once" {
            val caseId = UUID.randomUUID()
            // An idle case with no history: without the open frame, nothing would be written before its next event.
            val controller = controllerOf(caseServiceOf(caseId), eventServiceOf(caseId))

            controller.streamEvents(caseId, includePreviousEvents = false).bufferedFrames() shouldStartWith ":open"
        }

        // -------------------------------------------------------------------------
        // Heartbeat — disconnect detection
        // -------------------------------------------------------------------------
        //
        // The full disconnect path (heartbeat write fails → Tomcat calls onError →
        // scope.cancel() → subscriberCount drops) requires a live Servlet container
        // and cannot be exercised in a unit test without a full Spring MVC context.
        //
        // The eviction behaviour that depends on the subscriber count is covered by the
        // integration-level tests in CaseServiceImplSpec
        // ("idle runtime is evicted after all SSE subscribers disconnect...").
        //
        // What we can test here is that the controller subscribes to the bus
        // (subscriberCount reaches 1) and that the heartbeat interval is accepted
        // without error.

        "case: collector subscribes to the bus and heartbeat config is accepted" {
            val caseId = UUID.randomUUID()
            val bus = InMemoryCaseEventBus()

            // Use a short heartbeat interval to confirm the config is wired through.
            val controller = controllerOf(caseServiceOf(caseId), eventServiceOf(caseId), bus = bus, heartbeatIntervalMs = 50L)
            val emitter = controller.streamEvents(caseId)

            // The collector coroutine must subscribe to the bus.
            bus.awaitSubscribers(caseId)
            bus.subscriberCount(caseId).value shouldBe 1
            // And the keep-alive reaches the client.
            emitter.writtenWhere { it.contains("keep-alive") }
        }
    }
}

/**
 * A bus whose delivery failures the test drives by hand: the real one only rejects a publish when a collector lags
 * behind its buffer, which a test cannot provoke deterministically.
 */
private class FakeCaseEventBus : CaseEventBus {
    val events = MutableSharedFlow<CaseEvent>(extraBufferCapacity = 100)
    val failures = MutableStateFlow(0L)

    override fun publish(event: CaseEvent): Boolean = events.tryEmit(event)

    override fun subscribe(caseId: UUID): SharedFlow<CaseEvent> = events

    override fun subscriberCount(caseId: UUID): StateFlow<Int> = events.subscriptionCount

    override fun deliveryFailureCount(caseId: UUID): StateFlow<Long> = failures

    override fun release(caseId: UUID) = Unit
}
