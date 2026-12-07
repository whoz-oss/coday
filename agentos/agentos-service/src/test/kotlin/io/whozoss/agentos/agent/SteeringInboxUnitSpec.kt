package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SteeringInboxUnitSpec :
    StringSpec({
        timeout = 20_000

        val userId = UUID.randomUUID()

        fun message(text: String = "hello") =
            SteeringMessage(UUID.randomUUID(), Actor(userId.toString(), "User", ActorRole.USER), listOf(MessageContent.Text(text)))

        "an inbox knows the user of the run" {
            SteeringInbox(userId).userId shouldBe userId
        }

        "messages are taken all at once, oldest first, and taken only once" {
            val inbox = SteeringInbox(userId)
            val first = message("one")
            val second = message("two")
            inbox.offer(first) shouldBe true
            inbox.offer(second) shouldBe true
            inbox.claim() shouldBe true

            inbox.takeAll().shouldContainExactly(first, second)

            inbox.takeAll().shouldBeEmpty()
            inbox.takeAll().shouldBeEmpty()
        }

        "a waiting message can be taken back by its id, once" {
            val inbox = SteeringInbox(userId)
            val kept = message("kept")
            val withdrawn = message("withdrawn")
            inbox.offer(kept)
            inbox.offer(withdrawn)

            inbox.remove(withdrawn.id) shouldBe true
            inbox.remove(withdrawn.id) shouldBe false

            inbox.takeAll().shouldContainExactly(kept)
        }

        "a message the agent has taken cannot be taken back" {
            val inbox = SteeringInbox(userId)
            val taken = message()
            inbox.offer(taken)
            inbox.takeAll()

            inbox.remove(taken.id) shouldBe false
        }

        "closeIfEmpty closes an empty inbox, which then refuses messages" {
            val inbox = SteeringInbox(userId)

            inbox.closeIfEmpty() shouldBe true

            inbox.offer(message()) shouldBe false
            inbox.takeAll().shouldBeEmpty()
        }

        "closeIfEmpty leaves an inbox with a message open" {
            val inbox = SteeringInbox(userId)
            val waiting = message()
            inbox.offer(waiting)

            inbox.closeIfEmpty() shouldBe false

            inbox.offer(message()) shouldBe true
            inbox.takeAll().size shouldBe 2
        }

        "close refuses every later message and drops the waiting ones" {
            val inbox = SteeringInbox(userId)
            val waiting = message()
            inbox.offer(waiting)

            inbox.close()

            inbox.offer(message()) shouldBe false
            inbox.remove(waiting.id) shouldBe false
            inbox.takeAll().shouldBeEmpty()
        }

        "claim says whether anything waits, and a claimed message can no longer be taken back" {
            val inbox = SteeringInbox(userId)
            inbox.claim() shouldBe false
            val claimed = message("claimed")
            inbox.offer(claimed)

            inbox.claim() shouldBe true

            inbox.remove(claimed.id) shouldBe false
            inbox.closeIfEmpty() shouldBe false
            // Claiming again keeps the answer: the run still holds the message.
            inbox.claim() shouldBe true
        }

        "takeAll gives the claimed messages first, then the ones that came after, which can still be taken back" {
            val inbox = SteeringInbox(userId)
            val first = message("first")
            val second = message("second")
            val late = message("late")
            val withdrawn = message("withdrawn")
            inbox.offer(first)
            inbox.offer(second)
            inbox.claim()
            inbox.offer(withdrawn)
            inbox.offer(late)

            inbox.remove(withdrawn.id) shouldBe true

            inbox.takeAll().shouldContainExactly(first, second, late)
            inbox.takeAll().shouldBeEmpty()
        }

        "a message offered while the run ends is either refused or taken, never accepted and forgotten" {
            val pool = Executors.newFixedThreadPool(2)
            try {
                repeat(2_000) {
                    val inbox = SteeringInbox(userId)
                    val start = CountDownLatch(1)
                    val accepted = pool.submit<Boolean> {
                        start.await()
                        inbox.offer(message())
                    }
                    // The run: its last look at the inbox, as AgentSimple makes it before it finishes.
                    val taken = pool.submit<Int> {
                        start.await()
                        var count = 0
                        do {
                            inbox.claim()
                            count += inbox.takeAll().size
                        } while (!inbox.closeIfEmpty())
                        count
                    }
                    start.countDown()

                    val wasAccepted = accepted.get(5, TimeUnit.SECONDS)
                    taken.get(5, TimeUnit.SECONDS) shouldBe if (wasAccepted) 1 else 0
                    inbox.takeAll().shouldBeEmpty()
                }
            } finally {
                pool.shutdownNow()
            }
        }
    })
