package io.whozoss.agentos.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.spi.FilterReply
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe

class KnownNoiseTurboFilterUnitSpec :
    StringSpec({
        val context = LoggerContext()
        val filter = KnownNoiseTurboFilter()

        fun decide(
            loggerName: String,
            level: Level,
            format: String,
        ): FilterReply = filter.decide(null, context.getLogger(loggerName), level, format, null, null)

        "drops the known repeated message of each listed logger" {
            KnownNoiseTurboFilter.KNOWN_NOISE.forEach { (name, prefix) ->
                decide(name, Level.WARN, "$prefix and the rest of the message") shouldBe FilterReply.DENY
            }
        }

        "keeps every other message of the same loggers" {
            decide(
                "org.springframework.ai.openai.OpenAiChatModel",
                Level.WARN,
                "Retrying the call after a rate limit",
            ) shouldBe FilterReply.NEUTRAL
        }

        "keeps the same message from another logger" {
            decide("io.whozoss.agentos.Anything", Level.WARN, "Removing streamOptions") shouldBe FilterReply.NEUTRAL
        }

        "never drops an error" {
            decide("org.springframework.ai.openai.OpenAiChatModel", Level.ERROR, "Removing streamOptions") shouldBe
                FilterReply.NEUTRAL
        }

        "drops the SDK errors that print the raw stdout of an MCP server, at every level" {
            KnownNoiseTurboFilter.CONTENT_LEAKS.forEach { (name, prefix) ->
                listOf(Level.ERROR, Level.WARN, Level.INFO).forEach { level ->
                    decide(name, level, "$prefix {}") shouldBe FilterReply.DENY
                }
            }
        }

        "lists the two stdout-printing errors of the MCP stdio transport" {
            KnownNoiseTurboFilter.CONTENT_LEAKS.map { it.second } shouldContainExactlyInAnyOrder
                listOf("Error processing inbound message for line:", "Failed to enqueue inbound message:")
        }

        "keeps the other errors of the MCP stdio transport" {
            decide(
                "io.modelcontextprotocol.client.transport.StdioClientTransport",
                Level.ERROR,
                "Failed to start process with command: {}",
            ) shouldBe FilterReply.NEUTRAL
        }

        "keeps the stdout-printing message from another logger" {
            decide("io.whozoss.agentos.Anything", Level.ERROR, "Failed to enqueue inbound message: {}") shouldBe
                FilterReply.NEUTRAL
        }
    })
