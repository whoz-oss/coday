package io.whozoss.agentos.chatbridge

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

/** [ChatBridgeProperties]: what an enabled bridge needs to start, and what it never prints. */
class ChatBridgePropertiesUnitSpec :
    StringSpec({
        val configured =
            ChatBridgeProperties(
                enabled = true,
                inboundToken = "inbound-token-value",
                signingSecret = "signing-secret-value-0123456789abcdef",
                answerUrl = "https://bridge.example.com/product/answers",
            )

        // ---- one conversation per message (interim) ----

        "the conversation per message is off by default, and never checks the answer url when it is off" {
            ChatBridgeProperties().conversationPerMessageChannels shouldBe emptyList()
            configured.copy(answerUrl = "https://bridge.example.com/anything-else").requireConfigured()
        }

        "a channel is per-message only when listed: trimmed, blanks ignored, an empty list lists none" {
            val on = configured.copy(conversationPerMessageChannels = listOf(" SLACK ", "", "  ", "TEAMS"))

            on.isConversationPerMessage("SLACK") shouldBe true
            on.isConversationPerMessage("TEAMS") shouldBe true
            on.isConversationPerMessage("GOOGLE_CHAT") shouldBe false
            on.isConversationPerMessage("slack") shouldBe false
            configured.isConversationPerMessage("SLACK") shouldBe false
            configured.copy(conversationPerMessageChannels = listOf(" ", "")).isConversationPerMessage("") shouldBe false
        }

        "with a channel listed, an answer url that does not end with /product/answers fails, naming the setting and not its value" {
            listOf(
                "https://bridge.example.com/product/answers/",
                "https://bridge.example.com/product/messages",
                "https://bridge.example.com/answers",
                "https://secret-host.example.com/x",
            ).forEach { url ->
                val failure = shouldThrow<IllegalStateException> { configured.copy(conversationPerMessageChannels = listOf("SLACK"), answerUrl = url).requireConfigured() }

                failure.message shouldContain "answer-url"
                failure.message shouldContain "conversation-per-message-channels"
                failure.message shouldNotContain "secret-host"
                failure.message shouldNotContain url
            }
        }

        "with a channel listed, an answer url that ends with /product/answers starts, and the proactive urls are derived from it" {
            val on = configured.copy(conversationPerMessageChannels = listOf("SLACK"), answerUrl = "  https://bridge.example.com/base/product/answers ")

            on.requireConfigured()
            on.messagesUrl shouldBe "https://bridge.example.com/base/product/messages"
            on.messagesStatusUrl shouldBe "https://bridge.example.com/base/product/messages/status"
        }

        "the listed channels are shown in the log line of the properties, the urls are not" {
            val line = configured.copy(conversationPerMessageChannels = listOf("SLACK", "TEAMS")).toString()

            line shouldContain "conversationPerMessageChannels=[SLACK, TEAMS]"
            line shouldNotContain "bridge.example.com"
        }

        "the bridge is disabled by default" {
            ChatBridgeProperties().enabled shouldBe false
        }

        "a fully configured bridge starts" {
            configured.requireConfigured()
        }

        "each missing setting is named in the failure, all of them at once" {
            val failure = shouldThrow<IllegalStateException> { ChatBridgeProperties(enabled = true).requireConfigured() }

            listOf("inbound-token", "signing-secret", "answer-url").forEach {
                failure.message shouldContain it
            }
        }

        "a blank token or secret counts as missing" {
            shouldThrow<IllegalStateException> { configured.copy(inboundToken = "   ").requireConfigured() }.message shouldContain "inbound-token"
            shouldThrow<IllegalStateException> { configured.copy(signingSecret = "").requireConfigured() }.message shouldContain "signing-secret"
        }

        "a signing secret shorter than 32 characters is refused, without printing it" {
            val short = "short-secret-0123456789"
            val failure = shouldThrow<IllegalStateException> { configured.copy(signingSecret = short).requireConfigured() }

            failure.message shouldContain "signing-secret is shorter than 32 characters"
            failure.message shouldNotContain short
            configured.copy(signingSecret = "x".repeat(31)).let { shouldThrow<IllegalStateException> { it.requireConfigured() } }
            configured.copy(signingSecret = "x".repeat(32)).requireConfigured()
        }

        "an inbound token equal to the signing secret is refused, without printing it" {
            val shared = "a-single-credential-used-for-both-0123456789"
            val failure =
                shouldThrow<IllegalStateException> {
                    configured.copy(inboundToken = shared, signingSecret = shared).requireConfigured()
                }

            failure.message shouldContain "inbound-token must differ from signing-secret"
            failure.message shouldNotContain shared
        }

        "an answer URL that is not an http(s) URL is refused" {
            shouldThrow<IllegalStateException> { configured.copy(answerUrl = "bridge.example.com/answers").requireConfigured() }
                .message shouldContain "answer-url"
            shouldThrow<IllegalStateException> { configured.copy(answerUrl = "file:///etc/passwd").requireConfigured() }
                .message shouldContain "answer-url"
            configured.copy(answerUrl = "http://localhost:8893/product/answers").requireConfigured()
        }

        "the failure never prints a value" {
            val failure =
                shouldThrow<IllegalStateException> {
                    configured.copy(caseLinkTemplate = "ftp://a-private-host/{x}", answerUrl = "not a url with a-secret-in-it").requireConfigured()
                }

            failure.message shouldNotContain "inbound-token-value"
            failure.message shouldNotContain "signing-secret-value-0123456789abcdef"
            failure.message shouldNotContain "a-secret-in-it"
            failure.message shouldNotContain "a-private-host"
        }

        "the signature scheme defaults to the contract, and bad values are named without being printed" {
            ChatBridgeProperties().signature shouldBe ChatBridgeProperties.SignatureScheme("v0", "HmacSHA256", "X-Lumisdata-Timestamp", "X-Lumisdata-Signature")
            fun refused(scheme: ChatBridgeProperties.SignatureScheme) =
                shouldThrow<IllegalStateException> { configured.copy(signature = scheme).requireConfigured() }.message
            val default = ChatBridgeProperties.SignatureScheme()

            listOf("v:0", "v=0", "", " ", "v 0").forEach { refused(default.copy(version = it)) shouldContain "signature.version" }
            listOf("HmacMD5", "HmacSHA1", "hmacsha256", "AES").forEach {
                val message = refused(default.copy(algorithm = it))
                message shouldContain "signature.algorithm"
                message shouldNotContain it
            }
            listOf("", "Bad Header", "X:Y", "Authorization", "authorization").forEach {
                refused(default.copy(timestampHeader = it)) shouldContain "signature.timestamp-header"
                refused(default.copy(signatureHeader = it)) shouldContain "signature.signature-header"
            }
            refused(default.copy(signatureHeader = "x-lumisdata-timestamp")) shouldContain "must differ"
            configured.copy(signature = ChatBridgeProperties.SignatureScheme("v1", "HmacSHA512", "X-A", "X-B")).requireConfigured()
        }

        "the product and assistant names default to Whoz and Astra and cannot be blank" {
            ChatBridgeProperties().productName shouldBe "Whoz"
            ChatBridgeProperties().assistantName shouldBe "Astra"
            shouldThrow<IllegalStateException> { configured.copy(productName = " ").requireConfigured() }.message shouldContain "product-name is blank"
            shouldThrow<IllegalStateException> { configured.copy(assistantName = "").requireConfigured() }.message shouldContain "assistant-name is blank"
        }

        "the case link is off by default, and a valid template starts the bridge" {
            ChatBridgeProperties().caseLinkTemplate shouldBe ""
            configured.requireConfigured()
            listOf(
                "https://app.example.com/agentos/home?ns={namespaceId}&case={caseId}",
                "http://localhost:4200/c/{caseId}",
                "https://app.example.com/{namespaceExternalId}/cases/{caseId}",
                "https://app.example.com/cases/{caseId}",
            ).forEach { configured.copy(caseLinkTemplate = it).requireConfigured() }
        }

        "a case link template without {caseId}, or not an http(s) URL, is refused without printing it" {
            listOf(
                "https://private-host.example.com/cases",
                "https://private-host.example.com/{namespaceId}",
                "private-host.example.com/{caseId}",
                "ftp://private-host.example.com/{caseId}",
                "https:///{caseId}",
            ).forEach {
                val failure = shouldThrow<IllegalStateException> { configured.copy(caseLinkTemplate = it).requireConfigured() }
                failure.message shouldContain "case-link-template must be an http(s) URL containing {caseId}"
                failure.message shouldNotContain "private-host"
            }
        }

        "printing the properties hides the token, the secret and the answer URL" {
            val printed = configured.toString()

            printed shouldNotContain "inbound-token-value"
            printed shouldNotContain "signing-secret-value-0123456789abcdef"
            printed shouldNotContain "bridge.example.com"
            configured.copy(caseLinkTemplate = "https://link-host.example.com/{caseId}").toString() shouldNotContain "link-host"
        }
    })
