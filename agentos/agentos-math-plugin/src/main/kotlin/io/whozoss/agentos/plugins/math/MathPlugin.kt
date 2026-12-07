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
 * with the `precision` drawn from the persisted IntegrationConfig parameters (34 when none is stored). A precision
 * outside 1..100 is clamped, a value that is not an integer falls back to the default.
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
        return listOf(CalculateTool(precision = precision, configName = configName))
    }

    companion object : KLogging() {
        private const val MIN_PRECISION = 1
        private const val MAX_PRECISION = 100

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
                        }
                    },
                    "additionalProperties": false
                }
                """.trimIndent(),
            )
    }
}
