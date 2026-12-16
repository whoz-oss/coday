package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/**
 * [ChatBridgeThreadKey]: the key is a persistent contract. Its exact values are pinned here: a change of one of them orphans
 * every stored conversation.
 */
class ChatBridgeThreadKeyUnitSpec :
    StringSpec({
        fun key(
            channel: String?,
            thread: String? = null,
        ) = ChatBridgeThreadKey.of(channel, thread).shouldBeInstanceOf<ChatBridgeThreadKey.Key>()

        "a channel without a thread is chat-bridge:<CHANNEL>, pinned for Slack" {
            key("SLACK").value shouldBe "chat-bridge:SLACK"
            key("TEAMS").value shouldBe "chat-bridge:TEAMS"
            key("GOOGLE_CHAT").value shouldBe "chat-bridge:GOOGLE_CHAT"
        }

        "a channel with a thread is chat-bridge:<CHANNEL>:<thread>, the thread as received" {
            key("SLACK", "1700000000.0001").value shouldBe "chat-bridge:SLACK:1700000000.0001"
            key("SLACK", "1700000000.0001").hasThread shouldBe true
            key("TEAMS", "19:abc@thread.v2").value shouldBe "chat-bridge:TEAMS:19:abc@thread.v2"
        }

        "an absent, blank or malformed channel is the literal UNKNOWN, pinned" {
            listOf(null, "", " ", "SLA CK", "SLACK:evil", "sl\nack", "é", "x".repeat(33), "SLACK-1").forEach {
                key(it).value shouldBe "chat-bridge:UNKNOWN"
                key(it).channel shouldBe "UNKNOWN"
            }
            key(null, "t1").value shouldBe "chat-bridge:UNKNOWN:t1"
        }

        "a channel with a colon is never used: it cannot change which conversation a key designates" {
            key("SLACK:123").value shouldBe "chat-bridge:UNKNOWN"
            key("SLACK:123", "x").value shouldBe "chat-bridge:UNKNOWN:x"
        }

        "a channel of letters, digits and underscore up to 32 characters is kept, as written" {
            key("a1_B2").value shouldBe "chat-bridge:a1_B2"
            key("x".repeat(32)).value shouldBe "chat-bridge:${"x".repeat(32)}"
        }

        "an invalid thread is refused, never merged into the channel key" {
            val invalid =
                listOf("", " ", "   ", "a b", "a\tb", "a\nb", "a\rb", "a\u0000b", "a\u007fb", "a\u00a0b", "a\u2003b", "x".repeat(ChatBridgeThreadKey.MAX_THREAD_LENGTH + 1))

            invalid.forEach { ChatBridgeThreadKey.of("SLACK", it) shouldBe ChatBridgeThreadKey.Invalid }
        }

        "only a missing thread (null) means no thread: an empty or blank one is invalid, never the channel conversation" {
            ChatBridgeThreadKey.of("SLACK", null) shouldBe ChatBridgeThreadKey.Key("chat-bridge:SLACK", "SLACK", hasThread = false)
            ChatBridgeThreadKey.of("SLACK", "") shouldBe ChatBridgeThreadKey.Invalid
            ChatBridgeThreadKey.of("SLACK", " ") shouldBe ChatBridgeThreadKey.Invalid
        }

        "a thread of the maximum length is accepted, and an absent thread is not a thread" {
            key("SLACK", "x".repeat(ChatBridgeThreadKey.MAX_THREAD_LENGTH)).hasThread shouldBe true
            key("SLACK", null).hasThread shouldBe false
        }

        "keys are never prefix-equal by construction: the channel key and a thread key differ whole" {
            val channel = key("SLACK").value
            val thread = key("SLACK", "123").value

            (channel == thread) shouldBe false
            thread.startsWith("$channel:") shouldBe true
            (key("SLACK", "17").value == key("SLACK", "170").value) shouldBe false
        }

        // ---- Slack: one conversation per message (interim) ----

        "a Slack message id is the conversation id, a slash, and the timestamp: the key is built from the timestamp after the LAST slash" {
            val key = ChatBridgeThreadKey.slackMessage("D0CPJRK0L9E/1797421248.600609")

            key shouldBe ChatBridgeThreadKey.Key("chat-bridge:SLACK:1797421248.600609", "SLACK", hasThread = true)
            ChatBridgeThreadKey.slackMessage("a/b/c/1797421248.600609")?.value shouldBe "chat-bridge:SLACK:1797421248.600609"
            ChatBridgeThreadKey.slackMessage("1797421248.600609")?.value shouldBe "chat-bridge:SLACK:1797421248.600609"
            ChatBridgeThreadKey.slackTimestamp("D0CPJRK0L9E/1797421248.600609") shouldBe "1797421248.600609"
        }

        "a per-message key has the shape of a thread key, so that the title stays the default and the usual naming applies" {
            ChatBridgeThreadKey.slackMessage("D1/1797421248.600609")!!.hasThread shouldBe true
            ChatBridgeThreadKey.of("SLACK", "1797421248.600609") shouldBe ChatBridgeThreadKey.slackMessage("D1/1797421248.600609")
        }

        "a message id without a well-formed timestamp gives no key: empty, text, too short, too long, a path" {
            listOf(null, "", "x", "1797421248", "1797421248.60060", "17974212480.600609", "1797421248.6006090", "a/b/..", "D1/", "D1/abc", "D1/1797421248,600609", " 1797421248.600609", "D1/1797421248.600609 ", "D1/1797421248.600609\n")
                .forEach { ChatBridgeThreadKey.slackMessage(it) shouldBe null }
        }

        "the exact shape of a per-message key is what the candidate lookup matches, and nothing else" {
            val shape = Regex(ChatBridgeThreadKey.SLACK_MESSAGE_KEY_PATTERN)

            shape.matches("chat-bridge:SLACK:1797421248.600609") shouldBe true
            listOf("chat-bridge:SLACK", "chat-bridge:SLACK:abc", "chat-bridge:SLACK:1797421248.60060", "chat-bridge:TEAMS:1797421248.600609", "chat-bridge:SLACK:1797421248.600609x", "xchat-bridge:SLACK:1797421248.600609")
                .forEach { shape.matches(it) shouldBe false }
            ChatBridgeThreadKey.SLACK_MESSAGE_KEY_PREFIX shouldBe "chat-bridge:SLACK:"
        }

        "the channel reads as a title: Slack, Teams, Google Chat, and Chat for the unknown one" {
            ChatBridgeThreadKey.displayName("SLACK") shouldBe "Slack"
            ChatBridgeThreadKey.displayName("TEAMS") shouldBe "Teams"
            ChatBridgeThreadKey.displayName("GOOGLE_CHAT") shouldBe "Google Chat"
            ChatBridgeThreadKey.displayName("UNKNOWN") shouldBe "Chat"
        }

        "the message id is deterministic, scoped by the tenant, and the same on every call: it is what survives a restart" {
            val id = ChatBridgeThreadKey.messageEventId("acme-42", "event-1")

            id shouldBe UUID.nameUUIDFromBytes("chat-bridge:acme-42:event-1".toByteArray(Charsets.UTF_8))
            ChatBridgeThreadKey.messageEventId("acme-42", "event-1") shouldBe id
            (ChatBridgeThreadKey.messageEventId("beta-7", "event-1") == id) shouldBe false
            (ChatBridgeThreadKey.messageEventId("acme-42", "event-2") == id) shouldBe false
        }
    })
