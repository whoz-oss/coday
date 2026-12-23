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
import io.whozoss.agentos.caseFlow.CaseRuntime
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.bufferedFrames
import io.whozoss.agentos.util.isCompleted
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.time.Instant
import java.util.UUID

/**
 * Unit tests for [CaseEventSseController.streamEvents].
 *
 * All controller instances are built with sseHeartbeatIntervalMs set to a very large
 * value (Long.MAX_VALUE) so the heartbeat coroutine never fires during the test.
 * Tests that specifically exercise the heartbeat/disconnect path set a short interval
 * and drive the disconnect themselves.
 *
 * The stream carries live events only (the history is read by REST), whatever the state of the case:
 * 1. Non-terminal case — its runtime is looked up (and rehydrated when inactive), live events are forwarded,
 *    presence and hand raises are served on every stream.
 * 2. Terminal case    — the open frame, then the emitter completes at once: no runtime, no presence, no hand raises.
 * 3. Unknown case     — refused with a 404, never served as an empty stream (#1616).
 */
class CaseEventSseControllerUnitSpec : StringSpec() {
    val namespaceId: UUID = UUID.randomUUID()
    val userActor = Actor(id = "u1", displayName = "User", role = ActorRole.USER)

    fun msgEvent(caseId: UUID) =
        MessageEvent(
            metadata = EntityMetadata(),
            namespaceId = namespaceId,
            caseId = caseId,
            timestamp = Instant.now(),
            actor = userActor,
            content = listOf(MessageContent.Text("hello live")),
        )

    fun caseOf(status: CaseStatus) = Case(namespaceId = namespaceId, status = status)

    fun runtimeOf(liveFlow: MutableSharedFlow<CaseEvent> = MutableSharedFlow()) =
        mockk<CaseRuntime> {
            every { events } returns liveFlow
            every { deliveryFailureCount } returns MutableStateFlow(0L)
        }

    /** A service whose [caseId] is a case of the given [status], and whose runtime, when asked, is [runtime]. */
    fun serviceOf(
        caseId: UUID,
        status: CaseStatus,
        runtime: CaseRuntime = runtimeOf(),
    ) = mockk<CaseService> {
        every { findById(caseId, any()) } returns caseOf(status)
        every { getCaseRuntime(caseId) } returns runtime
    }

    fun controllerOf(
        service: CaseService,
        heartbeatIntervalMs: Long = Long.MAX_VALUE,
        presence: CasePresenceRegistry? = null,
        userService: UserService? = null,
        handRaises: CaseHandRaiseRegistry? = null,
    ) = CaseEventSseController(
        caseService = service,
        caseConfig = CaseConfigProperties(sseHeartbeatIntervalMs = heartbeatIntervalMs),
        presenceRegistry = presence,
        userService = userService,
        handRaiseRegistry = handRaises,
    )

    /**
     * Waits until what the emitter holds satisfies [condition]; fails after two seconds.
     *
     * The background jobs of the stream write to the list Spring buffers while this reads it: [bufferedFrames]
     * retries a read that collides with a write, and this loop reads again until the expected frame is there.
     */
    suspend fun SseEmitter.writtenWhere(condition: (String) -> Boolean): String =
        withTimeout(2000) {
            var text = bufferedFrames()
            while (!condition(text)) {
                delay(10)
                text = bufferedFrames()
            }
            text
        }

    init {
        // -------------------------------------------------------------------------
        // Hand raises and presence: on every stream, without any flag
        // -------------------------------------------------------------------------

        "a stream sends the raised hands at once, then the new list at each change" {
            val caseId = UUID.randomUUID()
            val registry = CaseHandRaiseRegistry()
            registry.replaceAll(caseId, listOf(HandRaise("qa", "flaky test", Instant.parse("2026-01-01T10:00:00Z"))))

            val emitter = controllerOf(serviceOf(caseId, CaseStatus.IDLE), handRaises = registry).streamEvents(caseId)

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

            val emitter =
                controllerOf(serviceOf(caseId, CaseStatus.CREATED), handRaises = CaseHandRaiseRegistry()).streamEvents(caseId)

            emitter.writtenWhere { it.contains("{handRaises=[]}") } shouldContain "event:case-hand-raises"
            emitter.complete()
        }

        "a stream sends the people present, with no flag" {
            val caseId = UUID.randomUUID()
            val userId = UUID.randomUUID()
            val userService =
                mockk<UserService> {
                    every { getCurrentUser() } returns User(metadata = EntityMetadata(id = userId), externalId = "u1")
                }
            val presence = CasePresenceRegistry()

            val emitter =
                controllerOf(serviceOf(caseId, CaseStatus.IDLE), presence = presence, userService = userService)
                    .streamEvents(caseId)

            val frames = emitter.writtenWhere { it.contains("event:case-presence") }
            frames shouldContain "userIds=[$userId]"
            presence.usersOf(caseId) shouldBe setOf(userId)
            emitter.complete()
        }

        "the hand raises channel is the stable case-hand-raises frame" {
            CaseEventSseController.CASE_HAND_RAISES_CHANNEL shouldBe "case-hand-raises"
        }

        "SSE protocol uses stable case-event channel" {
            CaseEventSseController.CASE_EVENT_CHANNEL shouldBe "case-event"
        }

        // -------------------------------------------------------------------------
        // Unknown case — refused, so that the client gives up instead of reconnecting
        // -------------------------------------------------------------------------

        "unknown case: refuses the stream instead of completing an empty one" {
            val caseId = UUID.randomUUID()
            val caseService = mockk<CaseService> { every { findById(caseId, any()) } returns null }

            shouldThrow<ResourceNotFoundException> { controllerOf(caseService).streamEvents(caseId) }

            // Refused before any work: no runtime looked up.
            verify(exactly = 0) { caseService.getCaseRuntime(caseId) }
            verify(exactly = 0) { caseService.findActiveRuntime(caseId) }
        }

        // -------------------------------------------------------------------------
        // Terminal case — the open frame, then the stream completes at once
        // -------------------------------------------------------------------------

        listOf(CaseStatus.KILLED, CaseStatus.ERROR).forEach { status ->
            "$status case: only the open frame, the emitter completes at once, no runtime, presence or hand raise" {
                val caseId = UUID.randomUUID()
                val caseService = serviceOf(caseId, status)
                val presence = CasePresenceRegistry()
                val userService = mockk<UserService>()

                val emitter =
                    controllerOf(
                        caseService,
                        presence = presence,
                        userService = userService,
                        handRaises = CaseHandRaiseRegistry(),
                    ).streamEvents(caseId)

                val frames = emitter.bufferedFrames()
                frames shouldStartWith ":open"
                frames shouldNotContain "event:"
                // Completed: nothing more can be written to it.
                emitter.isCompleted() shouldBe true
                verify(exactly = 0) { caseService.getCaseRuntime(caseId) }
                verify(exactly = 0) { caseService.findActiveRuntime(caseId) }
                verify(exactly = 0) { userService.getCurrentUser() }
                presence.usersOf(caseId) shouldBe emptySet()
            }
        }

        // -------------------------------------------------------------------------
        // Non-terminal case — live only, runtime rehydrated when inactive
        // -------------------------------------------------------------------------

        "a case without an active runtime: the runtime is looked up, the stream stays open and a live event is forwarded" {
            val caseId = UUID.randomUUID()
            val liveFlow = MutableSharedFlow<CaseEvent>()
            val caseService = serviceOf(caseId, CaseStatus.IDLE, runtimeOf(liveFlow))

            val emitter = controllerOf(caseService).streamEvents(caseId)

            verify(exactly = 1) { caseService.getCaseRuntime(caseId) }
            // The runtime is the one of getCaseRuntime (rehydrating), never of findActiveRuntime (which may be null).
            verify(exactly = 0) { caseService.findActiveRuntime(caseId) }
            // UNDISPATCHED: subscribed when the handler returns, so that the emission below cannot be missed.
            liveFlow.subscriptionCount.value shouldBe 1

            val event = msgEvent(caseId)
            liveFlow.emit(event)

            val frames = emitter.writtenWhere { it.contains("event:case-event") }
            frames shouldContain "id:${event.id}"
            // Still open: the stream is not completed once its events are sent.
            emitter.isCompleted() shouldBe false
            emitter.complete()
        }

        "a newly opened stream sends nothing but the open frame until a live event comes: no history" {
            val caseId = UUID.randomUUID()
            val caseService = serviceOf(caseId, CaseStatus.RUNNING)

            val emitter = controllerOf(caseService).streamEvents(caseId)

            val frames = emitter.bufferedFrames()
            frames shouldStartWith ":open"
            frames shouldNotContain "event:"
            emitter.complete()
        }

        "the stream writes a frame before the handler returns, so that its response headers leave at once" {
            val caseId = UUID.randomUUID()
            // An idle case with nothing to say: without the open frame, nothing would be written before its next event.
            val emitter = controllerOf(serviceOf(caseId, CaseStatus.IDLE)).streamEvents(caseId)

            emitter.bufferedFrames() shouldStartWith ":open"
            emitter.complete()
        }

        // -------------------------------------------------------------------------
        // Heartbeat — disconnect detection
        // -------------------------------------------------------------------------
        //
        // The full disconnect path (heartbeat write fails → Tomcat calls onError →
        // scope.cancel() → subscriptionCount drops) requires a live Servlet container
        // and cannot be exercised in a unit test without a full Spring MVC context.
        //
        // The eviction behaviour that depends on subscriptionCount is covered by the
        // integration-level tests in CaseServiceImplSpec
        // ("idle runtime is evicted after all SSE subscribers disconnect...").
        //
        // What we can test here is that the controller subscribes to the live flow
        // (subscriptionCount reaches 1) when the case is not terminal, confirming
        // the collector coroutine is launched and the heartbeat interval is accepted
        // without error.

        "non-terminal case: collector subscribes to live flow and heartbeat config is accepted" {
            val caseId = UUID.randomUUID()
            val liveFlow = MutableSharedFlow<CaseEvent>(replay = 0)
            val subscriptionCount: StateFlow<Int> = liveFlow.subscriptionCount
            val caseService = serviceOf(caseId, CaseStatus.IDLE, runtimeOf(liveFlow))

            // Use a short heartbeat interval to confirm the config is wired through.
            val emitter = controllerOf(caseService, heartbeatIntervalMs = 50L).streamEvents(caseId)

            // The collector coroutine must subscribe to the live flow.
            subscriptionCount.first { it >= 1 }
            subscriptionCount.value shouldBe 1
            emitter.complete()
        }
    }
}
