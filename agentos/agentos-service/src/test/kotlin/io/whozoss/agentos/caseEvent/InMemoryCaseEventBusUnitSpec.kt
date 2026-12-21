package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID

class InMemoryCaseEventBusUnitSpec :
    StringSpec({
        timeout = 5000

        val namespaceId = UUID.randomUUID()

        fun message(
            caseId: UUID,
            timestamp: Instant = Instant.now(),
        ): MessageEvent =
            MessageEvent(
                metadata = EntityMetadata(),
                namespaceId = namespaceId,
                caseId = caseId,
                timestamp = timestamp,
                actor = Actor(id = "u", displayName = "U", role = ActorRole.USER),
                content = listOf(MessageContent.Text("hello")),
            )

        // Invariant 1: no orphan subscriber.
        "release never removes a flow that has a live collector, which keeps receiving" {
            val bus = InMemoryCaseEventBus()
            val caseId = UUID.randomUUID()
            val received = mutableListOf<CaseEvent>()
            val collector = launch { bus.subscribe(caseId).take(1).toList(received) }
            bus.subscriberCount(caseId).first { it >= 1 }

            bus.release(caseId)

            val event = message(caseId)
            bus.publish(event) shouldBe true
            collector.join()
            received shouldBe listOf(event)
            bus.subscriberCount(caseId).value shouldBe 0
        }

        "a collector that subscribes after a release still receives the later publishes" {
            val bus = InMemoryCaseEventBus()
            val caseId = UUID.randomUUID()
            bus.publish(message(caseId))
            bus.release(caseId)

            val received = mutableListOf<CaseEvent>()
            val collector = launch { bus.subscribe(caseId).take(1).toList(received) }
            bus.subscriberCount(caseId).first { it >= 1 }
            val event = message(caseId)
            bus.publish(event)
            collector.join()

            received shouldBe listOf(event)
        }

        "release drops the state of a case nobody listens to" {
            val bus = InMemoryCaseEventBus()
            val caseId = UUID.randomUUID()
            bus.publish(message(caseId))
            bus.deliveryFailureCount(caseId).value shouldBe 0L
            val before = bus.subscribe(caseId)

            bus.release(caseId)

            // A fresh flow is created on the next access: the released one is no longer the live one.
            (bus.subscribe(caseId) === before) shouldBe false
        }

        // Invariant 2: a publish with no subscriber succeeds and is not a failure.
        "a publish without any subscriber succeeds and is not counted as a failure" {
            val bus = InMemoryCaseEventBus()
            val caseId = UUID.randomUUID()

            repeat(300) { bus.publish(message(caseId)) shouldBe true }

            bus.deliveryFailureCount(caseId).value shouldBe 0L
        }

        // Invariant 3: subscriberCount of an unknown case is 0, then 1 when a collector starts.
        "subscriberCount is 0 for an unknown case and becomes 1 when a collector starts" {
            val bus = InMemoryCaseEventBus()
            val caseId = UUID.randomUUID()
            bus.subscriberCount(caseId).value shouldBe 0

            val collector = launch { bus.subscribe(caseId).collect { } }
            bus.subscriberCount(caseId).first { it == 1 }

            collector.cancel()
            bus.subscriberCount(caseId).first { it == 0 }
        }

        "asking the subscriber count of an unknown case does not leak once released" {
            val bus = InMemoryCaseEventBus()
            val caseId = UUID.randomUUID()
            val first = bus.subscriberCount(caseId)

            bus.release(caseId)

            (bus.subscriberCount(caseId) === first) shouldBe false
        }

        "a subscriber registered before any publish receives the first events" {
            val bus = InMemoryCaseEventBus()
            val caseId = UUID.randomUUID()
            val received = mutableListOf<CaseEvent>()
            val collector = launch { bus.subscribe(caseId).take(2).toList(received) }
            bus.subscriberCount(caseId).first { it >= 1 }

            val first = message(caseId, Instant.ofEpochMilli(1))
            val second = message(caseId, Instant.ofEpochMilli(2))
            bus.publish(first)
            bus.publish(second)
            collector.join()

            received shouldBe listOf(first, second)
        }

        "cases do not see each other's events" {
            val bus = InMemoryCaseEventBus()
            val caseA = UUID.randomUUID()
            val caseB = UUID.randomUUID()
            val received = mutableListOf<CaseEvent>()
            val collector = launch { bus.subscribe(caseA).take(1).toList(received) }
            bus.subscriberCount(caseA).first { it >= 1 }

            bus.publish(message(caseB))
            val expected = message(caseA)
            bus.publish(expected)
            collector.join()

            received shouldHaveSize 1
            received[0] shouldBe expected
        }

        "the failure counter increments when the buffer is full with a stuck collector" {
            val bus = InMemoryCaseEventBus()
            val caseId = UUID.randomUUID()
            val stuck = launch { bus.subscribe(caseId).collect { delay(Long.MAX_VALUE) } }
            bus.subscriberCount(caseId).first { it >= 1 }

            val results = (0 until 120).map { bus.publish(message(caseId, Instant.ofEpochMilli(it.toLong()))) }

            results.any { !it } shouldBe true
            bus.deliveryFailureCount(caseId).value shouldBeGreaterThan 0L
            stuck.cancel()
        }
    })
