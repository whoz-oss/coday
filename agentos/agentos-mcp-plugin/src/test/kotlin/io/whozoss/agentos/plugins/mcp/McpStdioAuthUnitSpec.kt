package io.whozoss.agentos.plugins.mcp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.whozoss.agentos.sdk.auth.CredentialProvider
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.credential.CredentialType
import io.whozoss.agentos.sdk.tool.ToolContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class McpStdioAuthUnitSpec :
    StringSpec({
        fun credential(
            type: CredentialType,
            vararg data: Pair<String, String>,
        ) = Credential(
            userId = UUID.randomUUID(),
            authSettingId = UUID.randomUUID(),
            credentialType = type,
            data = mapOf(*data),
        )

        fun context(
            name: String?,
            provider: CredentialProvider?,
        ) = ToolContext(
            namespaceId = UUID.randomUUID(),
            userId = null,
            userExternalId = null,
            caseEvents = emptyList(),
            credentialProvider = provider,
            authSettingName = name,
        )

        "no context or no provider gives None" {
            McpStdioAuth.resolve("it", null) shouldBe McpStdioAuth.None
            McpStdioAuth.resolve("it", context(null, null)) shouldBe McpStdioAuth.None
        }

        "an API key, a bearer token and a basic auth give the variables named after the setting" {
            McpStdioAuth.resolve("it", context("K", { credential(CredentialType.API_KEY, "key" to "k-1") })) shouldBe
                McpStdioAuth.Variables(mapOf("K" to "k-1"))
            McpStdioAuth.resolve("it", context("T", { credential(CredentialType.BEARER_TOKEN, "token" to "t-1") })) shouldBe
                McpStdioAuth.Variables(mapOf("T" to "t-1"))
            McpStdioAuth.resolve(
                "it",
                context("B", { credential(CredentialType.BASIC_AUTH, "username" to "alice", "password" to "p-1") }),
            ) shouldBe McpStdioAuth.Variables(mapOf("B" to "p-1", "B_USERNAME" to "alice"))
        }

        "an invalid or reserved name is refused without invoking the provider" {
            val calls = AtomicInteger()
            val provider: CredentialProvider = {
                calls.incrementAndGet()
                credential(CredentialType.API_KEY, "key" to "k-1")
            }

            listOf(null, "", "my-token", "PATH", "LD_PRELOAD").forEach { name ->
                McpStdioAuth.resolve("it", context(name, provider)).shouldBeInstanceOf<McpStdioAuth.Refused>()
            }
            calls.get() shouldBe 0
        }

        "a provider returning null is refused with the no-credential reason" {
            McpStdioAuth.resolve("it", context("K", { null })) shouldBe
                McpStdioAuth.Refused("Auth Setting 'K' gave no credential: its secret is empty, or it is an OAuth setting whose authorization was not completed.")
        }

        "blank material is refused" {
            McpStdioAuth.resolve("it", context("K", { credential(CredentialType.API_KEY, "key" to " ") })) shouldBe
                McpStdioAuth.Refused("Auth Setting 'K' (API_KEY) carries no usable secret.")
        }

        "a provider that throws is refused with a reason that does not carry the exception message" {
            val result = McpStdioAuth.resolve("it", context("K", { error("boom-with-internal-id-42") }))

            val refused = result.shouldBeInstanceOf<McpStdioAuth.Refused>()
            refused.reason shouldContain "could not be resolved"
            refused.reason shouldNotContain "boom-with-internal-id-42"
        }

        "an OAuth credential is refused" {
            val result =
                McpStdioAuth.resolve(
                    "it",
                    context("K", { credential(CredentialType.OAUTH_TOKENS, "accessToken" to "oauth-secret") }),
                )

            val refused = result.shouldBeInstanceOf<McpStdioAuth.Refused>()
            refused.reason shouldContain "OAuth"
            refused.reason shouldContain "not supported for MCP_STDIO"
            refused.reason shouldNotContain "oauth-secret"
        }

        "Variables.toString prints the names and never a value" {
            val text = McpStdioAuth.Variables(mapOf("K" to "s3cr3t-value", "K_USERNAME" to "alice")).toString()

            text shouldContain "K_USERNAME"
            text shouldContain "values redacted"
            text shouldNotContain "s3cr3t-value"
            text shouldNotContain "alice"
        }
    })
