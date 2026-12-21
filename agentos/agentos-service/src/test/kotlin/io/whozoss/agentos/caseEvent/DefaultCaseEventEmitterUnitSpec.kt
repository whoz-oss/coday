package io.whozoss.agentos.caseEvent

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.whozoss.agentos.sdk.actor.*
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ThinkingEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import java.time.Instant
import java.util.*

/**
 * Suspends until the [DefaultCaseEventEmitter]'s flow has at least [count] active subscribers.
 * Uses [DefaultCaseEventEmitter.subscriptionCount] which is updated synchronously on subscribe,
 * eliminating the need for arbitrary delays before emitting on a hot flow with replay=0.
 */
private suspend fun DefaultCaseEventEmitter.awaitSubscribers(count: Int = 1) {
    subscriptionCount.first { it >= count }
}

class DefaultCaseEventEmitterUnitSpec :
    StringSpec({
        timeout = 5000

        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()

        fun newEmitter(bus: CaseEventBus = InMemoryCaseEventBus()) = DefaultCaseEventEmitter(caseId, bus)

        fun createMessageEvent(timestamp: Instant = Instant.now()): MessageEvent =
            MessageEvent(
                metadata = EntityMetadata(),
                namespaceId = namespaceId,
                caseId = caseId,
                timestamp = timestamp,
                actor =
                    Actor(
                        id = "test-user",
                        displayName = "Test User",
                        role = ActorRole.USER,
                    ),
                content = listOf(MessageContent.Text("test message")),
            )

        "should emit events to collectors" {
            val emitter = newEmitter()
            val event = createMessageEvent()

            // Start collecting in a coroutine
            val collectedEvents = mutableListOf<CaseEvent>()
            val job =
                launch {
                    emitter.events.take(1).toList(collectedEvents)
                }

            // Wait until the collector is actually subscribed before emitting.
            emitter.awaitSubscribers()

            // Emit event
            emitter.emit(event)

            // Wait for collection to complete
            job.join()

            collectedEvents shouldHaveSize 1
            collectedEvents[0] shouldBe event
        }

        "should emit multiple events in order" {
            val emitter = newEmitter()
            val event1 = createMessageEvent(timestamp = Instant.ofEpochMilli(1000))
            val event2 = createMessageEvent(timestamp = Instant.ofEpochMilli(2000))
            val event3 = createMessageEvent(timestamp = Instant.ofEpochMilli(3000))

            val collectedEvents = mutableListOf<CaseEvent>()
            val job =
                launch {
                    emitter.events.take(3).toList(collectedEvents)
                }

            emitter.awaitSubscribers()

            emitter.emit(event1)
            emitter.emit(event2)
            emitter.emit(event3)

            job.join()

            collectedEvents shouldHaveSize 3
            collectedEvents[0] shouldBe event1
            collectedEvents[1] shouldBe event2
            collectedEvents[2] shouldBe event3
        }

        "should support multiple collectors" {
            val emitter = newEmitter()
            val event = createMessageEvent()

            val collector1Events = mutableListOf<CaseEvent>()
            val collector2Events = mutableListOf<CaseEvent>()

            val job1 =
                launch {
                    emitter.events.take(1).toList(collector1Events)
                }

            val job2 =
                launch {
                    emitter.events.take(1).toList(collector2Events)
                }

            emitter.awaitSubscribers(count = 2)

            emitter.emit(event)

            job1.join()
            job2.join()

            collector1Events shouldHaveSize 1
            collector2Events shouldHaveSize 1
            collector1Events[0] shouldBe event
            collector2Events[0] shouldBe event
        }

        "should not replay events to new collectors" {
            val emitter = newEmitter()
            val event1 = createMessageEvent(timestamp = Instant.ofEpochMilli(1000))
            val event2 = createMessageEvent(timestamp = Instant.ofEpochMilli(2000))

            // Emit first event without collector
            emitter.emit(event1)

            // Start collecting after first event
            val collectedEvents = mutableListOf<CaseEvent>()
            val job =
                launch {
                    emitter.events.take(1).toList(collectedEvents)
                }

            emitter.awaitSubscribers()

            // Emit second event
            emitter.emit(event2)

            job.join()

            // Should only receive event2, not event1 (no replay)
            collectedEvents shouldHaveSize 1
            collectedEvents[0] shouldBe event2
        }

        "should emit events even without collectors (hot flow)" {
            val emitter = newEmitter()
            val event = createMessageEvent()

            // Emit without any collector - should not block or throw
            emitter.emit(event)

            // Verify by starting a collector after emission
            shouldThrow<TimeoutCancellationException> {
                withTimeout(500) {
                    emitter.events.first()
                }
            }
        }

        "should handle rapid emissions" {
            val emitter = newEmitter()
            val eventCount = 50

            val collectedEvents = mutableListOf<CaseEvent>()
            val job =
                launch {
                    emitter.events.take(eventCount).toList(collectedEvents)
                }

            emitter.awaitSubscribers()

            // Emit many events rapidly
            repeat(eventCount) { i ->
                val event = createMessageEvent(timestamp = Instant.ofEpochMilli(i.toLong()))
                emitter.emit(event)
            }

            job.join()

            collectedEvents shouldHaveSize eventCount
        }

        "signals a rejected runtime emission instead of silently dropping it" {
            val emitter = newEmitter()
            val slowCollector = launch {
                emitter.events.collect { delay(Long.MAX_VALUE) }
            }
            emitter.awaitSubscribers()

            repeat(102) { index ->
                emitter.emit(createMessageEvent(timestamp = Instant.ofEpochMilli(index.toLong())))
            }

            emitter.deliveryFailureCount.value shouldBeGreaterThan 0L
            slowCollector.cancel()
        }

        "should handle different event types" {
            val emitter = newEmitter()

            val messageEvent = createMessageEvent()
            val statusEvent =
                CaseStatusEvent(
                    metadata = EntityMetadata(),
                    namespaceId = namespaceId,
                    caseId = caseId,
                    status = CaseStatus.RUNNING,
                )
            val thinkingEvent =
                ThinkingEvent(
                    metadata = EntityMetadata(),
                    namespaceId = namespaceId,
                    caseId = caseId,
                )

            val collectedEvents = mutableListOf<CaseEvent>()
            val job =
                launch {
                    emitter.events.take(3).toList(collectedEvents)
                }

            emitter.awaitSubscribers()

            emitter.emit(messageEvent)
            emitter.emit(statusEvent)
            emitter.emit(thinkingEvent)

            job.join()

            collectedEvents shouldHaveSize 3
            collectedEvents[0].shouldBeInstanceOf<MessageEvent>()
            collectedEvents[1].shouldBeInstanceOf<CaseStatusEvent>()
            collectedEvents[2].shouldBeInstanceOf<ThinkingEvent>()
        }

        "should buffer events for slow collectors" {
            val emitter = newEmitter()
            val eventCount = 10

            val collectedEvents = mutableListOf<CaseEvent>()
            val job =
                launch {
                    emitter.events.take(eventCount).collect { event ->
                        collectedEvents.add(event)
                        // Simulate slow collector
                        delay(50)
                    }
                }

            emitter.awaitSubscribers()

            // Emit events rapidly
            repeat(eventCount) { i ->
                emitter.emit(createMessageEvent(timestamp = Instant.ofEpochMilli(i.toLong())))
            }

            job.join()

            // All events should be received despite slow collection
            collectedEvents shouldHaveSize eventCount
        }

        "a bus subscriber receives what the emitter of that case emits" {
            val bus = InMemoryCaseEventBus()
            val emitter = newEmitter(bus)
            val received = mutableListOf<CaseEvent>()
            val job = launch { bus.subscribe(caseId).take(1).toList(received) }
            bus.subscriberCount(caseId).first { it >= 1 }

            val event = createMessageEvent()
            emitter.emit(event)
            job.join()

            received shouldBe listOf(event)
        }
    })
