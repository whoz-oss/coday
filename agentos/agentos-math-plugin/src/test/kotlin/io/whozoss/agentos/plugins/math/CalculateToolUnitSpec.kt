package io.whozoss.agentos.plugins.math

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.sdk.tool.ToolContext
import java.util.UUID

class CalculateToolUnitSpec :
    StringSpec({
        val ctx = ToolContext(UUID.randomUUID(), null, null, emptyList())

        "should return the result of an expression with metadata" {
            val result = CalculateTool().execute(CalculateTool.Input(expression = "1 + 2 * 3"), ctx)

            result.success shouldBe true
            result.output shouldBe "7"
            result.metadata["expression"] shouldBe "1 + 2 * 3"
            result.metadata["result"] shouldBe "7"
        }

        "should return exact decimals without trailing zeros" {
            val result = CalculateTool().execute(CalculateTool.Input(expression = "0.1 + 0.2"), ctx)

            result.output shouldBe "0.3"
        }

        "should not use scientific notation for large results" {
            val result = CalculateTool().execute(CalculateTool.Input(expression = "100000000000000000000 * 10"), ctx)

            result.output shouldBe "1000000000000000000000"
            result.output shouldNotContain "E"
        }

        "should use scientific notation when the plain form is too long" {
            val result = CalculateTool().execute(CalculateTool.Input(expression = "10 ^ 500"), ctx)

            result.success shouldBe true
            result.output shouldBe "1E+500"
        }

        "should return zero as 0" {
            val result = CalculateTool().execute(CalculateTool.Input(expression = "1.5 - 1.5"), ctx)

            result.output shouldBe "0"
        }

        "should answer MATH_ERROR on a division by zero" {
            val result = CalculateTool().execute(CalculateTool.Input(expression = "1/0"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "MATH_ERROR"
            result.output shouldContain "zero"
        }

        "should answer INVALID_EXPRESSION on a syntax error" {
            val result = CalculateTool().execute(CalculateTool.Input(expression = "1 +"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "INVALID_EXPRESSION"
            result.output shouldContain "position"
        }

        "should answer INVALID_EXPRESSION without input" {
            val result = CalculateTool().execute(null, ctx)

            result.success shouldBe false
            result.errorType shouldBe "INVALID_EXPRESSION"
        }

        "should answer INVALID_EXPRESSION on a null or blank expression" {
            CalculateTool().execute(CalculateTool.Input(expression = null), ctx).errorType shouldBe "INVALID_EXPRESSION"
            CalculateTool().execute(CalculateTool.Input(expression = "   "), ctx).errorType shouldBe "INVALID_EXPRESSION"
        }

        "should round to the configured precision" {
            val result = CalculateTool(precision = 5).execute(CalculateTool.Input(expression = "1/3"), ctx)

            result.output shouldBe "0.33333"
        }

        "should have correct metadata" {
            val tool = CalculateTool()

            tool.name shouldBe "Calculate"
            tool.version shouldBe "1.0.0"
            tool.inputSchema shouldContain "expression"
            tool.inputSchema shouldContain "required"
        }

        "name should be prefixed with configName when provided" {
            CalculateTool(configName = "CALC").name shouldBe "CALC__Calculate"
        }

        "name should have no suffix when configName is null" {
            CalculateTool(configName = null).name shouldBe "Calculate"
        }

        "description should list the supported syntax and the precision" {
            val tool = CalculateTool(precision = 12)

            tool.description shouldContain "sqrt"
            tool.description shouldContain "min, max"
            tool.description shouldContain "12 significant digits"
        }

        "description should state the default expression length limit" {
            CalculateTool().description shouldContain "limited to 10000 characters"
        }

        "should accept an expression of exactly the configured maximum length" {
            val expression = "1" + "+1".repeat(9) + " "
            expression.length shouldBe 20

            val result = CalculateTool(maxExpressionLength = 20).execute(CalculateTool.Input(expression = expression), ctx)

            result.success shouldBe true
            result.output shouldBe "10"
        }

        "should answer INVALID_EXPRESSION stating the limit when the expression is one character too long" {
            val expression = "1" + "+1".repeat(9) + "  "
            expression.length shouldBe 21

            val result = CalculateTool(maxExpressionLength = 20).execute(CalculateTool.Input(expression = expression), ctx)

            result.success shouldBe false
            result.errorType shouldBe "INVALID_EXPRESSION"
            result.output shouldContain "max 20"
        }

        "description should state the configured expression length limit" {
            CalculateTool(maxExpressionLength = 20).description shouldContain "limited to 20 characters"
        }

        "executeWithJson should deserialize the expression" {
            val result = CalculateTool().executeWithJson("{\"expression\":\"2+2\"}", ctx)

            result.success shouldBe true
            result.output shouldBe "4"
        }
    })
