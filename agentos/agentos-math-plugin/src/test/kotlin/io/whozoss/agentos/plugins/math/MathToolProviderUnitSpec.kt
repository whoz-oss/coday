package io.whozoss.agentos.plugins.math

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.tool.ToolContext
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

        "integration type is MATH" {
            provider.integrationType shouldBe "MATH"
        }

        "config schema exposes the precision property" {
            val schema = provider.configSchema.shouldNotBeNull()

            schema.get("properties").get("precision").get("type").asText() shouldBe "integer"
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
    })
