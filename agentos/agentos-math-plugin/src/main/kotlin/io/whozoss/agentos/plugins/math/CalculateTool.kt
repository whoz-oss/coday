package io.whozoss.agentos.plugins.math

import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.sdk.tool.prefixedToolName
import java.math.BigDecimal
import java.math.MathContext

/**
 * Tool that evaluates an arithmetic expression exactly and safely (see [ExpressionEvaluator]).
 *
 * [precision] is the number of significant digits of decimal results, injected at construction time from the
 * integration config. [maxExpressionLength] is the maximum number of characters of an expression, injected the
 * same way.
 */
class CalculateTool(
    private val precision: Int = DEFAULT_PRECISION,
    configName: String? = null,
    private val maxExpressionLength: Int = DEFAULT_MAX_EXPRESSION_LENGTH,
) : StandardTool<CalculateTool.Input> {
    private val evaluator = ExpressionEvaluator(MathContext(precision), maxExpressionLength)

    override val name: String = prefixedToolName(configName, "Calculate")

    override val description: String =
        """
        Evaluate an arithmetic expression exactly and return the result. Always use this tool instead of computing
        in your head: it does not make arithmetic mistakes (0.1 + 0.2 is exactly 0.3).
        Numbers: 12, 3.5, .5, 1e3.
        Operators: + - * / % (remainder), ^ (power, right-associative), unary + and -, parentheses.
        Constants: pi, e.
        Functions: sqrt, abs, round, floor, ceil, ln, log10, exp, sin, cos, tan (one argument, angles in radians)
        and min, max (one or more arguments separated by commas).
        Decimal results are rounded to $precision significant digits.
        Expressions are limited to $maxExpressionLength characters.
        """.trimIndent()

    override val version: String = "1.0.0"

    override fun getEffect(argsJson: String?, context: ToolContext?): ToolEffect = ToolEffect.READ

    override val paramType: Class<Input> = Input::class.java

    // language=JSON
    override val inputSchema: String =
        """
        {
            "${"\$"}schema": "https://json-schema.org/draft/2020-12/schema",
            "type": "object",
            "properties": {
                "expression": {
                    "type": "string",
                    "description": "Arithmetic expression to evaluate, for example '(1250 * 0.2) + sqrt(16)'."
                }
            },
            "required": ["expression"],
            "additionalProperties": false
        }
        """.trimIndent()

    data class Input(
        val expression: String? = null,
    )

    override suspend fun execute(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult {
        val expression = input?.expression
        return when {
            expression.isNullOrBlank() ->
                ToolExecutionResult.error(
                    output = "The 'expression' parameter is required and must not be blank",
                    errorType = "INVALID_EXPRESSION",
                    errorMessage = "Expression is empty",
                )
            else -> evaluate(expression)
        }
    }

    private fun evaluate(expression: String): ToolExecutionResult =
        try {
            val result = format(evaluator.evaluate(expression))
            ToolExecutionResult.success(
                output = result,
                metadata = mapOf("expression" to expression, "result" to result),
            )
        } catch (e: ExpressionException) {
            ToolExecutionResult.error(
                output = "Invalid expression: ${e.message}",
                errorType = "INVALID_EXPRESSION",
                errorMessage = e.message,
            )
        } catch (e: ArithmeticException) {
            ToolExecutionResult.error(
                output = "Math error: ${e.message}",
                errorType = "MATH_ERROR",
                errorMessage = e.message,
            )
        } catch (e: Exception) {
            ToolExecutionResult.error(
                output = "Error evaluating expression: ${e.message}",
                errorType = "EXECUTION_ERROR",
                errorMessage = e.message,
            )
        }

    /** Plain notation without trailing zeros, scientific notation when the plain one would be too long. */
    private fun format(value: BigDecimal): String {
        val normalized = if (value.signum() == 0) BigDecimal.ZERO else value.stripTrailingZeros()
        val plain = normalized.toPlainString()
        return when {
            plain.length > MAX_PLAIN_LENGTH -> normalized.toString()
            else -> plain
        }
    }

    companion object {
        const val DEFAULT_PRECISION = ExpressionEvaluator.DEFAULT_PRECISION
        const val DEFAULT_MAX_EXPRESSION_LENGTH = ExpressionEvaluator.DEFAULT_MAX_LENGTH
        private const val MAX_PLAIN_LENGTH = 100
    }
}
