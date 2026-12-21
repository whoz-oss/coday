package io.whozoss.agentos.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.spi.FilterReply
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class KnownNoiseTurboFilterUnitSpec :
    StringSpec({
        val context = LoggerContext()
        val filter = KnownNoiseTurboFilter()
        fun decide(loggerName: String, level: Level, format: String): FilterReply =
            filter.decide(null, context.getLogger(loggerName), level, format, null, null)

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
    })
