package io.whozoss.agentos.configFile

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import tools.jackson.databind.ObjectMapper

class ConfigFileSecretsUnitSpec :
    StringSpec({
        val mapper = ObjectMapper()

        "a key that only contains a credential word, or a value shaped like a known token, is a credential" {
            val parameters =
                mapper.readTree(
                    """
                    {
                      "env": { "GITHUB_PERSONAL_ACCESS_TOKEN": "x", "LOG_LEVEL": "debug" },
                      "headers": { "X-API-Key": "y", "Accept": "application/json" },
                      "jiraToken": "z",
                      "args": ["--verbose", "ghp_0123456789"],
                      "url": "https://example.com"
                    }
                    """.trimIndent(),
                )

            credentialParameters(parameters) shouldBe
                listOf("env.GITHUB_PERSONAL_ACCESS_TOKEN", "headers.X-API-Key", "jiraToken", "args[1]")
        }

        "numbers, blank values and AgentOS tokens are not credentials" {
            val parameters =
                mapper.readTree("""{ "maxTokens": 4000, "token": "  ", "rootPath": "{{CASE_EXCHANGE}}", "apiKey": "{{API_KEY}}" }""")

            credentialParameters(parameters).shouldBeEmpty()
        }
    })
