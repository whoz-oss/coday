package io.whozoss.agentos.caseEvent

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.util.bufferedFrames
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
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
 * Validates the three connection scenarios:
 * 1. Active case  — history replayed, then live flow subscribed.
 * 2. Past case    — history replayed, emitter completed immediately (no live flow).
 * 3. Unknown case — refused with a 404, never served as an empty stream (#1616).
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

    fun collaborativeController(
        caseId: UUID,
        registry: CaseHandRaiseRegistry,
    ): CaseEventSseController {
        val runtime =
            mockk<CaseRuntime> {
                every { events } returns MutableSharedFlow<CaseEvent>()
                every { deliveryFailureCount } returns MutableStateFlow(0L)
            }
        val service =
            mockk<CaseService> {
                every { findById(caseId, any()) } returns mockk<Case>()
                every { getCaseRuntime(caseId) } returns runtime
            }
        val events = mockk<CaseEventService> { every { findByParent(caseId) } returns emptyList() }
        return CaseEventSseController(
            service,
            events,
            CaseConfigProperties(sseHeartbeatIntervalMs = Long.MAX_VALUE),
            handRaiseRegistry = registry,
        )
    }

    init {
        "a collaborative stream sends the raised hands at once, then the new list at each change" {
            val caseId = UUID.randomUUID()
            val registry = CaseHandRaiseRegistry()
            registry.replaceAll(caseId, listOf(HandRaise("qa", "flaky test", Instant.parse("2026-01-01T10:00:00Z"))))

            val emitter = collaborativeController(caseId, registry).streamEvents(caseId, collaborative = true)

            val snapshot = emitter.writtenWhere { it.contains("event:case-hand-raises") }
            snapshot shouldContain "agentName=qa"
            snapshot shouldContain "reason=flaky test"
            snapshot shouldContain "raisedAt=2026-01-01T10:00:00Z"

            registry.dismiss(caseId, "qa")

            val afterDismiss = emitter.writtenWhere { it.split("event:case-hand-raises").size == 3 }
            afterDismiss shouldContain "{handRaises=[]}"
            emitter.complete()
        }

        "a collaborative stream of a case where nobody raised a hand starts with an empty list" {
            val caseId = UUID.randomUUID()

            val emitter = collaborativeController(caseId, CaseHandRaiseRegistry()).streamEvents(caseId, collaborative = true)

            emitter.writtenWhere { it.contains("{handRaises=[]}") } shouldContain "event:case-hand-raises"
            emitter.complete()
        }

        "the hand raises channel is the stable case-hand-raises frame" {
            CaseEventSseController.CASE_HAND_RAISES_CHANNEL shouldBe "case-hand-raises"
        }

        "collaborative subscription rehydrates an idle case for subsequent team messages" {
            val caseId = UUID.randomUUID()
            val runtime = mockk<CaseRuntime> {
                every { events } returns MutableSharedFlow<CaseEvent>()
                every { deliveryFailureCount } returns MutableStateFlow(0L)
            }
            val service = mockk<CaseService> {
                every { findById(caseId, any()) } returns mockk<Case>()
                every { findActiveRuntime(caseId) } returns null
                every { getCaseRuntime(caseId) } returns runtime
            }
            val events = mockk<CaseEventService> { every { findByParent(caseId) } returns emptyList() }
            val controller = CaseEventSseController(service, events, CaseConfigProperties(sseHeartbeatIntervalMs = Long.MAX_VALUE))
            controller.streamEvents(caseId, includePreviousEvents = true, collaborative = true)
            verify(exactly = 1) { service.getCaseRuntime(caseId) }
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
            val caseEventService = mockk<CaseEventService>()

            val controller =
                CaseEventSseController(
                    caseService = caseService,
                    caseEventService = caseEventService,
                    caseConfig = CaseConfigProperties(sseHeartbeatIntervalMs = Long.MAX_VALUE),
                )

            shouldThrow<ResourceNotFoundException> { controller.streamEvents(caseId) }

            // Refused before any work: no history read, no runtime looked up.
            verify(exactly = 0) { caseEventService.findByParent(caseId) }
            verify(exactly = 0) { caseService.findActiveRuntime(caseId) }
        }

        // -------------------------------------------------------------------------
        // Past / completed case — only history, no live instance
        // -------------------------------------------------------------------------

        "omitted includePreviousEvents replays persisted events" {
            val caseId = UUID.randomUUID()
            val caseService =
                mockk<CaseService> {
                    every { findById(caseId, any()) } returns mockk<Case>()
                    every { findActiveRuntime(caseId) } returns null
                }
            val caseEventService = mockk<CaseEventService> { every { findByParent(caseId) } returns emptyList() }
            val controller = CaseEventSseController(caseService, caseEventService, CaseConfigProperties(sseHeartbeatIntervalMs = Long.MAX_VALUE))

            controller.streamEvents(caseId)

            verify(timeout = 2000, exactly = 1) { caseEventService.findByParent(caseId) }
        }

        "past case: replays persisted events and completes the emitter" {
            val caseId = UUID.randomUUID()
            val history = listOf(msgEvent(caseId, Instant.ofEpochMilli(1000)), warnEvent(caseId))
            val latch = CountDownLatch(1)

            val caseService =
                mockk<CaseService> {
                    every { findById(caseId, any()) } returns mockk<Case>()
                    every { findActiveRuntime(caseId) } returns null
                }
            val caseEventService =
                mockk<CaseEventService> {
                    every { findByParent(caseId) } answers {
                        latch.countDown()
                        history
                    }
                }

            val controller =
                CaseEventSseController(
                    caseService = caseService,
                    caseEventService = caseEventService,
                    caseConfig = CaseConfigProperties(sseHeartbeatIntervalMs = Long.MAX_VALUE),
                )
            controller.streamEvents(caseId)

            latch.await(2, TimeUnit.SECONDS)
            verify(exactly = 1) { caseEventService.findByParent(caseId) }
            verify(timeout = 2000, exactly = 1) { caseService.findActiveRuntime(caseId) }
        }

        "past case with no events: completes the emitter without error" {
            val caseId = UUID.randomUUID()
            val latch = CountDownLatch(1)

            val caseService =
                mockk<CaseService> {
                    every { findById(caseId, any()) } returns mockk<Case>()
                    every { findActiveRuntime(caseId) } returns null
                }
            val caseEventService =
                mockk<CaseEventService> {
                    every { findByParent(caseId) } answers {
                        latch.countDown()
                        emptyList()
                    }
                }

            val controller =
                CaseEventSseController(
                    caseService = caseService,
                    caseEventService = caseEventService,
                    caseConfig = CaseConfigProperties(sseHeartbeatIntervalMs = Long.MAX_VALUE),
                )
            controller.streamEvents(caseId)

            latch.await(2, TimeUnit.SECONDS)
            verify(exactly = 1) { caseEventService.findByParent(caseId) }
        }

        // -------------------------------------------------------------------------
        // Active case — history replayed then live flow subscribed
        // -------------------------------------------------------------------------

        "active case: history is queried and live flow is subscribed" {
            val caseId = UUID.randomUUID()
            val history = listOf(msgEvent(caseId))
            val latch = CountDownLatch(1)
            val liveFlow = MutableSharedFlow<CaseEvent>()

            val activeCase =
                mockk<CaseRuntime> {
                    every { events } returns liveFlow
                    every { deliveryFailureCount } returns MutableStateFlow(0L)
                }
            val caseService =
                mockk<CaseService> {
                    every { findById(caseId, any()) } returns mockk<Case>()
                    every { findActiveRuntime(caseId) } answers {
                        latch.countDown()
                        activeCase
                    }
                }
            val caseEventService =
                mockk<CaseEventService> {
                    every { findByParent(caseId) } returns history
                }

            val controller =
                CaseEventSseController(
                    caseService = caseService,
                    caseEventService = caseEventService,
                    caseConfig = CaseConfigProperties(sseHeartbeatIntervalMs = Long.MAX_VALUE),
                )
            controller.streamEvents(caseId)

            latch.await(2, TimeUnit.SECONDS)
            verify(timeout = 2000, exactly = 1) { caseEventService.findByParent(caseId) }
            verify(exactly = 1) { caseService.findActiveRuntime(caseId) }
        }

        "active case with no history: subscribes to live flow without error" {
            val caseId = UUID.randomUUID()
            val latch = CountDownLatch(1)
            val liveFlow = MutableSharedFlow<CaseEvent>()

            val activeCase =
                mockk<CaseRuntime> {
                    every { events } returns liveFlow
                    every { deliveryFailureCount } returns MutableStateFlow(0L)
                }
            val caseService =
                mockk<CaseService> {
                    every { findById(caseId, any()) } returns mockk<Case>()
                    every { findActiveRuntime(caseId) } answers {
                        latch.countDown()
                        activeCase
                    }
                }
            val caseEventService =
                mockk<CaseEventService> {
                    every { findByParent(caseId) } returns emptyList()
                }

            val controller =
                CaseEventSseController(
                    caseService = caseService,
                    caseEventService = caseEventService,
                    caseConfig = CaseConfigProperties(sseHeartbeatIntervalMs = Long.MAX_VALUE),
                )
            controller.streamEvents(caseId)

            latch.await(2, TimeUnit.SECONDS)
            verify(timeout = 2000, exactly = 1) { caseEventService.findByParent(caseId) }
            verify(exactly = 1) { caseService.findActiveRuntime(caseId) }
        }

        "the stream writes a frame before the handler returns, so that its response headers leave at once" {
            val caseId = UUID.randomUUID()
            val activeCase =
                mockk<CaseRuntime> {
                    every { events } returns MutableSharedFlow<CaseEvent>()
                    every { deliveryFailureCount } returns MutableStateFlow(0L)
                }
            val caseService =
                mockk<CaseService> {
                    every { findById(caseId, any()) } returns mockk<Case>()
                    every { findActiveRuntime(caseId) } returns activeCase
                }
            // An idle case with no history: without the open frame, nothing would be written before its next event.
            val caseEventService = mockk<CaseEventService> { every { findByParent(caseId) } returns emptyList() }
            val controller =
                CaseEventSseController(
                    caseService = caseService,
                    caseEventService = caseEventService,
                    caseConfig = CaseConfigProperties(sseHeartbeatIntervalMs = Long.MAX_VALUE),
                )

            controller.streamEvents(caseId, includePreviousEvents = false).bufferedFrames() shouldStartWith ":open"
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
        // (subscriptionCount reaches 1) when an active runtime is present, confirming
        // the collector coroutine is launched and the heartbeat interval is accepted
        // without error.

        "active case: collector subscribes to live flow and heartbeat config is accepted" {
            val caseId = UUID.randomUUID()
            val liveFlow = MutableSharedFlow<CaseEvent>(replay = 0)
            val subscriptionCount: StateFlow<Int> = liveFlow.subscriptionCount

            val activeCase =
                mockk<CaseRuntime> {
                    every { events } returns liveFlow
                    every { deliveryFailureCount } returns MutableStateFlow(0L)
                }
            val caseService =
                mockk<CaseService> {
                    every { findById(caseId, any()) } returns mockk<Case>()
                    every { findActiveRuntime(caseId) } returns activeCase
                }
            val caseEventService = mockk<CaseEventService> { every { findByParent(caseId) } returns emptyList() }

            // Use a short heartbeat interval to confirm the config is wired through.
            val controller =
                CaseEventSseController(
                    caseService,
                    caseEventService,
                    CaseConfigProperties(sseHeartbeatIntervalMs = 50L),
                )
            controller.streamEvents(caseId)

            // The collector coroutine must subscribe to the live flow.
            subscriptionCount.first { it >= 1 }
            subscriptionCount.value shouldBe 1
        }
    }
}
