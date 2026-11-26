package io.whozoss.agentos.plugins.kotlin

import com.fasterxml.jackson.databind.JsonNode
import java.io.File

/**
 * Configuration of the KOTLIN integration.
 *
 * @property projectDirectory Absolute path of the Kotlin project the tools work in.
 */
internal data class KotlinIntegrationConfig(
    val projectDirectory: String,
)

/**
 * Parses and validates a [JsonNode] config into a [KotlinIntegrationConfig].
 *
 * Validation rules:
 * - `projectDirectory` must be present, non-blank, and an absolute path.
 *
 * The language server binary is deliberately not a parameter: it is chosen by whoever operates the service (see
 * [KotlinLspBinaryResolver]), never by an integration config, which a namespace administrator can write.
 */
internal object KotlinConfigParser {
    const val PROJECT_DIRECTORY = "projectDirectory"

    /**
     * @throws IllegalArgumentException when `projectDirectory` is missing, blank or not an absolute path.
     */
    fun parse(config: JsonNode): KotlinIntegrationConfig {
        val projectDirectory = textOf(config = config, key = PROJECT_DIRECTORY)
        require(!projectDirectory.isNullOrBlank()) {
            "KOTLIN integration config: '$PROJECT_DIRECTORY' is required and must not be blank"
        }
        require(File(projectDirectory).isAbsolute) {
            "KOTLIN integration config: '$PROJECT_DIRECTORY' must be an absolute path, got: $projectDirectory"
        }
        return KotlinIntegrationConfig(projectDirectory = projectDirectory)
    }

    private fun textOf(
        config: JsonNode,
        key: String,
    ): String? =
        config
            .get(key)
            ?.takeIf { !it.isNull }
            ?.asText()
            ?.trim()
}
