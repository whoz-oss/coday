package io.whozoss.agentos.plugins.mcp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class McpServerConfigUnitSpec :
    StringSpec({
        "toString prints the env names and never their values, nor the args nor the auth token" {
            val config =
                McpServerConfig(
                    command = "npx",
                    args = listOf("--password=arg-secret"),
                    env = mapOf("API_TOKEN" to "env-secret"),
                )
            val http = McpServerConfig(url = "https://mcp.example.com", authToken = "static-secret")

            config.toString() shouldContain "API_TOKEN"
            config.toString() shouldNotContain "env-secret"
            config.toString() shouldNotContain "arg-secret"
            http.toString() shouldContain "authToken=set"
            http.toString() shouldNotContain "static-secret"
        }

        "toString does not change equality" {
            (McpServerConfig(command = "npx") == McpServerConfig(command = "npx")) shouldBe true
        }
    })
