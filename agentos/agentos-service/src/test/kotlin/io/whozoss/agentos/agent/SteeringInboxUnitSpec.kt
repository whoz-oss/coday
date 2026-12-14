package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.UUID

class SteeringInboxUnitSpec :
    StringSpec({
        val user = UUID.randomUUID()

        fun message() =
            MessageEvent(namespaceId = user, caseId = user, actor = Actor(user.toString(), "Ann", ActorRole.USER), content = emptyList())

        "messages are taken once, in the order they were sent, which is the order of their timestamps" {
            val inbox = SteeringInbox(user)
            val sent = List(3) { message() }.onEach { inbox.offer(it) }

            val taken = inbox.take(closeIfNone = true)

            taken.map { it.id } shouldBe sent.map { it.id }
            taken.zipWithNext().all { (first, second) -> first.timestamp < second.timestamp } shouldBe true
            inbox.remove(sent.first().id) shouldBe false
            // Still open: something waited.
            inbox.offer(message()) shouldBe true
        }

        "a message sent at the last moment is either refused or taken, never lost" {
            repeat(300) {
                val inbox = SteeringInbox(user)
                val (accepted, taken) =
                    coroutineScope {
                        val senders = List(4) { async(Dispatchers.Default) { inbox.offer(message()) } }
                        val run =
                            async(Dispatchers.Default) {
                                generateSequence { inbox.take(closeIfNone = true).size.takeIf { it > 0 } }.sum()
                            }
                        senders.awaitAll().count { it } to run.await()
                    }
                taken shouldBe accepted
            }
        }
    })
