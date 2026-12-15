package io.whozoss.agentos.plugins.math

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

class MathToolProviderUnitSpec :
    StringSpec({
        val ctx = ToolContext(UUID.randomUUID(), null, null, emptyList())
        val mapper = jacksonObjectMapper()
        val provider = MathToolProvider()

        /** Number of significant digits of 1/3 (written 0.333...) as computed by the tool provided for [config]. */
        suspend fun significantDigitsOfOneThird(config: String?): Int {
            val tool = provider.provideTools(config?.let { mapper.readTree(it) }, null, ctx).single() as CalculateTool
            val result = tool.execute(CalculateTool.Input(expression = "1/3"), ctx)
            return result.output.substringAfter("0.").length
        }

        /** Result of the tool provided for [config] on a blank-padded expression of [length] characters. */
        suspend fun answerToExpressionOfLength(
            config: String?,
            length: Int,
        ): ToolExecutionResult {
            val tool = provider.provideTools(config?.let { mapper.readTree(it) }, null, ctx).single() as CalculateTool
            val expression = "1" + " ".repeat(length - 1)
            return tool.execute(CalculateTool.Input(expression = expression), ctx)
        }

        "integration type is MATH" {
            provider.integrationType shouldBe "MATH"
        }

        "config schema exposes the precision property" {
            val schema = provider.configSchema.shouldNotBeNull()

            schema
                .get("properties")
                .get("precision")
                .get("type")
                .asText() shouldBe "integer"
        }

        "config schema exposes the maxExpressionLength property" {
            val property =
                provider.configSchema
                    .shouldNotBeNull()
                    .get("properties")
                    .get("maxExpressionLength")

            property.get("type").asText() shouldBe "integer"
            property.get("default").asInt() shouldBe 10000
            property.get("maximum").asInt() shouldBe 100000
        }

        "provides a single Calculate tool when there is no config" {
            val tools = provider.provideTools(null, null, ctx)

            tools shouldHaveSize 1
            tools.single().name shouldBe "Calculate"
        }

        "prefixes the tool name with the config name" {
            val tools = provider.provideTools(mapper.readTree("{\"precision\": 5}"), "M", ctx)

            tools.single().name shouldBe "M__Calculate"
        }

        "uses 34 digits by default" {
            significantDigitsOfOneThird(null) shouldBe 34
        }

        "applies the configured precision" {
            significantDigitsOfOneThird("{\"precision\": 5}") shouldBe 5
        }

        "clamps a precision below 1 to 1" {
            significantDigitsOfOneThird("{\"precision\": 0}") shouldBe 1
        }

        "clamps a precision above 100 to 100" {
            significantDigitsOfOneThird("{\"precision\": 500}") shouldBe 100
        }

        "falls back to 34 for a precision that is not an integer" {
            significantDigitsOfOneThird("{\"precision\": 5.5}") shouldBe 34
            significantDigitsOfOneThird("{\"precision\": \"abc\"}") shouldBe 34
        }

        "accepts an expression of 10000 characters and rejects 10001 by default" {
            answerToExpressionOfLength(null, 10_000).success shouldBe true

            val rejected = answerToExpressionOfLength(null, 10_001)
            rejected.success shouldBe false
            rejected.output shouldContain "max 10000"
        }

        "applies the configured maximum expression length" {
            val config = "{\"maxExpressionLength\": 100}"

            answerToExpressionOfLength(config, 100).success shouldBe true

            val rejected = answerToExpressionOfLength(config, 101)
            rejected.success shouldBe false
            rejected.output shouldContain "max 100"
        }

        "clamps a maximum expression length below 1 to 1" {
            val config = "{\"maxExpressionLength\": 0}"

            answerToExpressionOfLength(config, 1).success shouldBe true
            answerToExpressionOfLength(config, 2).output shouldContain "max 1)"
        }

        "clamps a maximum expression length above 100000 to 100000" {
            val rejected = answerToExpressionOfLength("{\"maxExpressionLength\": 1000000}", 100_001)

            rejected.success shouldBe false
            rejected.output shouldContain "max 100000"
        }

        "falls back to 10000 for a maximum expression length that is not an integer" {
            answerToExpressionOfLength("{\"maxExpressionLength\": 5.5}", 10_001).output shouldContain "max 10000"
            answerToExpressionOfLength("{\"maxExpressionLength\": \"abc\"}", 10_001).output shouldContain "max 10000"
        }
    })
