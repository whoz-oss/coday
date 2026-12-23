package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.util.UUID

class ChatBridgeConversationUnitSpec :
    StringSpec({
        val ns = UUID.randomUUID()
        val user = UUID.randomUUID()
        val parts = listOf("slack", "C1", "t1")

        "the key is deterministic, a SHA-256 hex digest" {
            conversationKey(ns, user, parts) shouldBe conversationKey(ns, user, parts)
            conversationKey(ns, user, parts).matches(Regex("[0-9a-f]{64}")) shouldBe true
        }

        "each component changes the key" {
            val keys =
                setOf(
                    conversationKey(ns, user, parts),
                    conversationKey(UUID.randomUUID(), user, parts),
                    conversationKey(ns, UUID.randomUUID(), parts),
                    conversationKey(ns, user, listOf("teams", "C1", "t1")),
                    conversationKey(ns, user, listOf("slack", "C2", "t1")),
                    conversationKey(ns, user, listOf("slack", "C1", "t2")),
                    conversationKey(ns, user, listOf("slack", "C1", null)),
                )
            keys.size shouldBe 7
        }

        "parts cannot collide through a delimiter, and an absent part is not an empty one" {
            conversationKey(ns, user, listOf("a", "bc")) shouldNotBe conversationKey(ns, user, listOf("ab", "c"))
            conversationKey(ns, user, listOf("a|b", "c")) shouldNotBe conversationKey(ns, user, listOf("a", "b|c"))
            conversationKey(ns, user, listOf("a", null)) shouldNotBe conversationKey(ns, user, listOf("a", ""))
            conversationKey(ns, user, listOf("a")) shouldNotBe conversationKey(ns, user, listOf("a", null))
        }

        "the thread of a reply gives the key of the message it answers" {
            val first = ChatBridgeEvent.Conversation(channel = "slack", conversationId = "C1", newThreadId = "ts1")
            val reply = ChatBridgeEvent.Conversation(channel = "slack", conversationId = "C1", threadId = "ts1")

            conversationKey(ns, user, first.keyParts()!!) shouldBe conversationKey(ns, user, reply.keyParts()!!)
        }

        "no conversation id, or a blank one, gives no key parts; blank parts read as absent" {
            ChatBridgeEvent.Conversation(channel = "slack").keyParts() shouldBe null
            ChatBridgeEvent.Conversation(channel = "slack", conversationId = "  ").keyParts() shouldBe null
            ChatBridgeEvent.Conversation(channel = " ", conversationId = "C1", threadId = "").keyParts() shouldBe listOf(null, "C1", null)
        }
    })
