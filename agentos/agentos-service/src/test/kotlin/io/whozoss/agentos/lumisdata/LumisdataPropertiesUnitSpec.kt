package io.whozoss.agentos.lumisdata

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.util.UUID

/**
 * [LumisdataProperties]: what an enabled bridge needs to start, and what it never prints.
 */
class LumisdataPropertiesUnitSpec :
    StringSpec({
        val configured =
            LumisdataProperties(
                enabled = true,
                inboundToken = "inbound-token-value",
                signingSecret = "signing-secret-value",
                answerUrl = "https://bridge.example.com/product/answers",
                namespaceId = UUID.randomUUID(),
                agentName = "Astra",
            )

        "the bridge is disabled by default" {
            LumisdataProperties().enabled shouldBe false
        }

        "a fully configured bridge starts" {
            configured.requireConfigured()
        }

        "each missing setting is named in the failure, all of them at once" {
            val failure = shouldThrow<IllegalStateException> { LumisdataProperties(enabled = true).requireConfigured() }

            listOf("inbound-token", "signing-secret", "answer-url", "namespace-id", "agent-name").forEach {
                failure.message shouldContain it
            }
        }

        "a blank token or secret counts as missing" {
            shouldThrow<IllegalStateException> { configured.copy(inboundToken = "   ").requireConfigured() }.message shouldContain "inbound-token"
            shouldThrow<IllegalStateException> { configured.copy(signingSecret = "").requireConfigured() }.message shouldContain "signing-secret"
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
                    configured.copy(namespaceId = null, answerUrl = "not a url with a-secret-in-it").requireConfigured()
                }

            failure.message shouldNotContain "inbound-token-value"
            failure.message shouldNotContain "signing-secret-value"
            failure.message shouldNotContain "a-secret-in-it"
        }

        "printing the properties hides the token, the secret and the answer URL" {
            val printed = configured.toString()

            printed shouldNotContain "inbound-token-value"
            printed shouldNotContain "signing-secret-value"
            printed shouldNotContain "bridge.example.com"
        }
    })
