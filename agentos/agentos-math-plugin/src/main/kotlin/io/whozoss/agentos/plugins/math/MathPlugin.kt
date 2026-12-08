package io.whozoss.agentos.plugins.math

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolPlugin
import mu.KLogging
import org.pf4j.Extension
import org.pf4j.Plugin

class MathPlugin : Plugin() {
    override fun start() {
        logger.info { "Math Plugin started!" }
    }

    override fun stop() {
        logger.info { "Math Plugin stopped!" }
    }

    companion object : KLogging()
}

/**
 * Tool provider for the Math integration.
 *
 * Declares [configSchema] so the service exposes it via IntegrationTypeRegistry, and instantiates [CalculateTool]
 * with the `precision` and the `maxExpressionLength` drawn from the persisted IntegrationConfig parameters (34 and
 * 10000 when none is stored). A precision outside 1..100 and a maximum expression length outside 1..100000 are
 * clamped, a value that is not an integer falls back to the default.
 */
@Extension
class MathToolProvider : ToolPlugin {
    override val integrationType: String = "MATH"

    override val configSchema: JsonNode = CONFIG_SCHEMA

    override fun provideTools(
        config: JsonNode?,
        configName: String?,
        context: ToolContext?,
    ): List<StandardTool<*>> {
        val precision =
            config
                ?.get("precision")
                ?.takeIf { it.isIntegralNumber && it.canConvertToInt() }
                ?.asInt()
                ?.coerceIn(MIN_PRECISION, MAX_PRECISION)
                ?: CalculateTool.DEFAULT_PRECISION
        val maxExpressionLength =
            config
                ?.get("maxExpressionLength")
                ?.takeIf { it.isIntegralNumber && it.canConvertToInt() }
                ?.asInt()
                ?.coerceIn(MIN_MAX_EXPRESSION_LENGTH, ExpressionEvaluator.MAX_LENGTH_CEILING)
                ?: CalculateTool.DEFAULT_MAX_EXPRESSION_LENGTH
        return listOf(
            CalculateTool(
                precision = precision,
                configName = configName,
                maxExpressionLength = maxExpressionLength,
            ),
        )
    }

    companion object : KLogging() {
        private const val MIN_PRECISION = 1
        private const val MAX_PRECISION = 100
        private const val MIN_MAX_EXPRESSION_LENGTH = 1

        private val CONFIG_SCHEMA: JsonNode =
            jacksonObjectMapper().readTree(
                """
                {
                    "type": "object",
                    "title": "Math Configuration",
                    "description": "Configuration for the Math integration.",
                    "properties": {
                        "precision": {
                            "type": "integer",
                            "title": "Precision",
                            "description": "Significant digits of decimal results (1 to 100).",
                            "default": 34,
                            "minimum": 1,
                            "maximum": 100
                        },
                        "maxExpressionLength": {
                            "type": "integer",
                            "title": "Max expression length",
                            "description": "Maximum number of characters of an expression (1 to 100000). Longer expressions are rejected.",
                            "default": 10000,
                            "minimum": 1,
                            "maximum": 100000
                        }
                    },
                    "additionalProperties": false
                }
                """.trimIndent(),
            )
    }
}
