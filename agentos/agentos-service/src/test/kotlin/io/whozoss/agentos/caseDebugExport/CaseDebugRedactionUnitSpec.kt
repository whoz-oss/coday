package io.whozoss.agentos.caseDebugExport

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe

/** Unit tests for [redactCredentials]: credentials masked where config files would refuse them, the rest kept. */
class CaseDebugRedactionUnitSpec :
    StringSpec({
        val mapper = ObjectMapper()

        "credentials are masked, the other values kept, and the input left untouched" {
            val parameters =
                mapper.readTree(
                    """
                    {
                      "env": { "GITHUB_PERSONAL_ACCESS_TOKEN": "ghp_secret", "LOG_LEVEL": "debug" },
                      "args": ["--verbose", "ghp_0123456789"],
                      "url": "https://example.com",
                      "rootPath": "{{CASE_EXCHANGE}}"
                    }
                    """.trimIndent(),
                )

            val (redacted, paths) = redactCredentials(parameters)

            paths shouldBe listOf("env.GITHUB_PERSONAL_ACCESS_TOKEN", "args[1]")
            redacted!!.at("/env/GITHUB_PERSONAL_ACCESS_TOKEN").asText() shouldBe REDACTED
            redacted.at("/env/LOG_LEVEL").asText() shouldBe "debug"
            redacted.at("/args/0").asText() shouldBe "--verbose"
            redacted.at("/args/1").asText() shouldBe REDACTED
            redacted.at("/url").asText() shouldBe "https://example.com"
            redacted.at("/rootPath").asText() shouldBe "{{CASE_EXCHANGE}}"
            parameters.at("/env/GITHUB_PERSONAL_ACCESS_TOKEN").asText() shouldBe "ghp_secret"
        }

        "a credential passed in command arguments or in a URL is masked, and only that part" {
            val parameters =
                mapper.readTree(
                    """
                    {
                      "command": "npx",
                      "args": ["-y", "some-mcp", "--api-key", "k-123", "--token=t-456", "-e", "JIRA_TOKEN=j-789", "--port", "8080"],
                      "url": "https://api.example.com/mcp?access_token=a-1&team=core",
                      "database": "postgres://agent:p4ss@db.example.com/app",
                      "workdir": ["--password", "{{CASE_EXCHANGE}}"]
                    }
                    """.trimIndent(),
                )

            val (redacted, paths) = redactCredentials(parameters)

            redacted!!.at("/args/3").asText() shouldBe REDACTED
            redacted.at("/args/4").asText() shouldBe "--token=$REDACTED"
            redacted.at("/args/6").asText() shouldBe "JIRA_TOKEN=$REDACTED"
            redacted.at("/args/8").asText() shouldBe "8080"
            redacted.at("/url").asText() shouldBe "https://api.example.com/mcp?access_token=$REDACTED&team=core"
            redacted.at("/database").asText() shouldBe "postgres://agent:$REDACTED@db.example.com/app"
            redacted.at("/workdir/1").asText() shouldBe "{{CASE_EXCHANGE}}"
            paths shouldBe listOf("args[3]", "args[4]", "args[6]", "url", "database")
        }

        "parameters without credentials, or none at all, come back as they are" {
            val parameters = mapper.readTree("""{ "maxTokens": 4000 }""")

            redactCredentials(parameters).let { (redacted, paths) ->
                redacted shouldBe parameters
                paths.shouldBeEmpty()
            }
            redactCredentials(null) shouldBe (null to emptyList())
        }
    })
