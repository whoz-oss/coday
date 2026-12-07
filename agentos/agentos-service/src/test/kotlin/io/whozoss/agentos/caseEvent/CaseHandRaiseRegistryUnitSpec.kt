package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class CaseHandRaiseRegistryUnitSpec :
    StringSpec({
        val t0 = Instant.parse("2026-01-01T10:00:00Z")

        fun hand(
            agent: String,
            reason: String = "a risk",
            at: Instant = t0,
        ) = HandRaise(agent, reason, at)

        /**
         * Runs [action] while listening to the changes of [watched], then returns how many were announced.
         *
         * The subscription is taken before [action] runs (UNDISPATCHED), the flow replays nothing. A short settle
         * delay lets the collector drain what [action] emitted, so that a count of zero really means "nothing was
         * announced" and not "not delivered yet".
         */
        suspend fun announcements(
            registry: CaseHandRaiseRegistry,
            watched: UUID,
            action: () -> Unit,
        ): List<UUID> =
            coroutineScope {
                val seen = CopyOnWriteArrayList<UUID>()
                val listener = launch(start = CoroutineStart.UNDISPATCHED) { registry.changes(watched).collect { seen.add(it) } }
                action()
                delay(SETTLE_MS)
                listener.cancel()
                seen.toList()
            }

        "a case nobody raised a hand in has none, and nothing dismissed" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()

            registry.list(caseId) shouldBe emptyList()
            registry.dismissedOf(caseId) shouldBe emptyList()
        }

        "replaceAll sets the hands, listed oldest first, per case" {
            val registry = CaseHandRaiseRegistry()
            val caseA = UUID.randomUUID()
            val caseB = UUID.randomUUID()

            registry.replaceAll(caseA, listOf(hand("qa", at = t0.plusSeconds(5)), hand("architect", at = t0)))
            registry.replaceAll(caseB, listOf(hand("security")))

            registry.list(caseA).map { it.agentName } shouldBe listOf("architect", "qa")
            registry.list(caseB).map { it.agentName } shouldBe listOf("security")
        }

        "replaceAll replaces what was there: a hand left out is lowered" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("qa"), hand("architect")))

            registry.replaceAll(caseId, listOf(hand("architect")))

            registry.list(caseId).map { it.agentName } shouldBe listOf("architect")
        }

        "replaceAll announces a visible change, and stays silent when only the raising time differs" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("qa", "first")))

            val seen =
                announcements(registry, caseId) {
                    registry.replaceAll(caseId, listOf(hand("qa", "first", t0.plusSeconds(60)))) // same agent and reason
                    registry.replaceAll(caseId, emptyList()) // a hand lowered
                    registry.replaceAll(caseId, emptyList()) // nothing changed
                    registry.replaceAll(caseId, listOf(hand("qa", "second"))) // a hand raised
                }

            seen shouldBe listOf(caseId, caseId)
        }

        "announces the case whose hands changed, and no other" {
            val registry = CaseHandRaiseRegistry()
            val watched = UUID.randomUUID()
            val other = UUID.randomUUID()

            val seen =
                announcements(registry, watched) {
                    registry.replaceAll(other, listOf(hand("qa")))
                    registry.replaceAll(watched, listOf(hand("qa")))
                }

            seen shouldBe listOf(watched)
        }

        "dismiss lowers the hand, returns it, remembers it as dismissed and announces the change" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("qa", "flaky test"), hand("architect")))

            var dismissed: HandRaise? = null
            val seen = announcements(registry, caseId) { dismissed = registry.dismiss(caseId, "qa") }

            dismissed?.reason shouldBe "flaky test"
            seen shouldBe listOf(caseId)
            registry.list(caseId).map { it.agentName } shouldBe listOf("architect")
            registry.dismissedOf(caseId).map { it.agentName to it.reason } shouldBe listOf("qa" to "flaky test")
        }

        "dismiss without recording lowers the hand but remembers nothing: the agent was answered, not ignored" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("qa")))

            registry.dismiss(caseId, "qa", recordDismissal = false)?.agentName shouldBe "qa"

            registry.list(caseId) shouldBe emptyList()
            registry.dismissedOf(caseId) shouldBe emptyList()
        }

        "dismiss matches the agent name whatever its case, and remembers the hand under its real name" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("QA-Architect", "No rollback plan")))

            registry.dismiss(caseId, "qa-architect")?.agentName shouldBe "QA-Architect"

            registry.list(caseId) shouldBe emptyList()
            registry.dismissedOf(caseId).map { it.agentName to it.reason } shouldBe listOf("QA-Architect" to "No rollback plan")
        }

        "the same point dismissed twice is remembered once, with the time of the last dismissal" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("qa", "No rollback plan")))
            registry.dismiss(caseId, "qa")
            val first = registry.dismissedOf(caseId).single().dismissedAt
            registry.replaceAll(caseId, listOf(hand("architect", "Other point")))
            registry.dismiss(caseId, "architect")
            Thread.sleep(5)
            registry.replaceAll(caseId, listOf(hand("qa", "no rollback plan")))

            registry.dismiss(caseId, "qa")

            val remembered = registry.dismissedOf(caseId)
            remembered.map { it.agentName } shouldBe listOf("architect", "qa")
            (remembered.last().dismissedAt > first) shouldBe true
        }

        "dismissing a hand that is not up returns null, remembers nothing and announces nothing" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("architect")))

            var dismissed: HandRaise? = hand("placeholder")
            val seen = announcements(registry, caseId) { dismissed = registry.dismiss(caseId, "qa") }

            dismissed shouldBe null
            seen shouldBe emptyList()
            registry.dismissedOf(caseId) shouldBe emptyList()
            registry.list(caseId).map { it.agentName } shouldBe listOf("architect")
        }

        "dismissed memory is bounded: the oldest dismissals are forgotten first" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()

            (1..CaseHandRaiseRegistry.MAX_DISMISSED + 3).forEach { n ->
                registry.replaceAll(caseId, listOf(hand("qa", "point $n")))
                registry.dismiss(caseId, "qa")
            }

            val remembered = registry.dismissedOf(caseId)
            remembered.size shouldBe CaseHandRaiseRegistry.MAX_DISMISSED
            remembered.first().reason shouldBe "point 4"
            remembered.last().reason shouldBe "point ${CaseHandRaiseRegistry.MAX_DISMISSED + 3}"
        }

        "retainAgents drops the hands and the dismissed hands of the agents that left the room" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("qa", "old point")))
            registry.dismiss(caseId, "qa")
            registry.replaceAll(caseId, listOf(hand("qa"), hand("architect"), hand("security")))
            registry.dismiss(caseId, "security")
            registry.replaceAll(caseId, listOf(hand("qa"), hand("architect")))

            val seen = announcements(registry, caseId) { registry.retainAgents(caseId, setOf("architect")) }

            seen shouldBe listOf(caseId)
            registry.list(caseId).map { it.agentName } shouldBe listOf("architect")
            registry.dismissedOf(caseId) shouldBe emptyList()
        }

        "retainAgents announces nothing when no hand was dropped" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("architect")))

            val seen = announcements(registry, caseId) { registry.retainAgents(caseId, setOf("architect", "qa")) }

            seen shouldBe emptyList()
        }

        "clear forgets the hands and the dismissed history, and announces the change when a hand was up" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("qa"), hand("architect")))
            registry.dismiss(caseId, "qa")

            val seen = announcements(registry, caseId) { registry.clear(caseId) }

            seen shouldBe listOf(caseId)
            registry.list(caseId) shouldBe emptyList()
            registry.dismissedOf(caseId) shouldBe emptyList()
        }

        "clear announces nothing when no hand was up" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("qa")))
            registry.dismiss(caseId, "qa")

            val seen = announcements(registry, caseId) { registry.clear(caseId) }

            seen shouldBe emptyList()
            registry.dismissedOf(caseId) shouldBe emptyList()
        }

        "dismissIfRaised finds the hand whatever the case of the name, and does not remember it" {
            val registry = CaseHandRaiseRegistry()
            val caseId = UUID.randomUUID()
            registry.replaceAll(caseId, listOf(hand("QA-Architect")))

            registry.dismissIfRaised(caseId, "qa-architect")

            registry.list(caseId) shouldBe emptyList()
            registry.dismissedOf(caseId) shouldBe emptyList()
        }
    })

private const val SETTLE_MS = 50L
