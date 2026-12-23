package io.whozoss.agentos.chatbridge

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.datatest.withData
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

        "the bridge is disabled by default" {
            ChatBridgeProperties().enabled shouldBe false
        }

        "a fully configured bridge starts" {
            configured.requireConfigured()
        }

        withData(
            nameFn = { "the missing setting $it is named in the failure, with the others" },
            "inbound-token", "signing-secret", "answer-url",
        ) { setting ->
            shouldThrow<IllegalStateException> { ChatBridgeProperties(enabled = true).requireConfigured() }.message shouldContain setting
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

        "the case link is off by default" {
            ChatBridgeProperties().caseLinkTemplate shouldBe ""
            configured.requireConfigured()
        }

        withData(
            nameFn = { "the case link template $it starts the bridge" },
            "https://app.example.com/agentos/home?ns={namespaceId}&case={caseId}",
            "http://localhost:4200/c/{caseId}",
            "https://app.example.com/{namespaceExternalId}/cases/{caseId}",
            "https://app.example.com/cases/{caseId}",
        ) { template ->
            configured.copy(caseLinkTemplate = template).requireConfigured()
        }

        withData(
            nameFn = { "the case link template $it, without {caseId} or not an http(s) URL, is refused without printing it" },
            "https://private-host.example.com/cases",
            "https://private-host.example.com/{namespaceId}",
            "private-host.example.com/{caseId}",
            "ftp://private-host.example.com/{caseId}",
            "https:///{caseId}",
        ) { template ->
            val failure = shouldThrow<IllegalStateException> { configured.copy(caseLinkTemplate = template).requireConfigured() }
            failure.message shouldContain "case-link-template must be an http(s) URL containing {caseId}"
            failure.message shouldNotContain "private-host"
        }

        "printing the properties hides the token, the secret and the answer URL" {
            val printed = configured.toString()

            printed shouldNotContain "inbound-token-value"
            printed shouldNotContain "signing-secret-value-0123456789abcdef"
            printed shouldNotContain "bridge.example.com"
            configured.copy(caseLinkTemplate = "https://link-host.example.com/{caseId}").toString() shouldNotContain "link-host"
        }
    })
