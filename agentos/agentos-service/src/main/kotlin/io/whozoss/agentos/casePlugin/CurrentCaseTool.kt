package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper

/**
 * Tool that tells the agent the id of the case it runs in and the id of the namespace of that case.
 *
 * The ids come from the [ToolContext] set by the runtime ([ToolContext.caseId], fed by `runCaseId`, and
 * [ToolContext.namespaceId]), never from what the LLM sent: the tool has no input. Showing an agent the identifiers
 * of its own run grants nothing, so the tool needs no user, no permission check and no service. It is stateless, like
 * [ClearContextTool].
 *
 * When the context has no case (no live case), it returns the error `MISSING_CASE_CONTEXT`, as [ShareCaseTool] does.
 *
 * @param configName The integration config name, used as tool-name prefix.
 */
class CurrentCaseTool(
    configName: String?,
) : StandardTool<Nothing> {
    override val name: String = buildToolName(configName)
    override val version: String = "1.0.0"

    override fun getEffect(argsJson: String?, context: ToolContext?): ToolEffect = ToolEffect.READ
    override val paramType: Class<Nothing>? = null

    override val description: String =
        "Get the id of the current case (the conversation this agent runs in) and the id of its namespace. Use it " +
            "when another tool, a file or a message needs these ids. It takes no input."

    override val inputSchema: String = INPUT_SCHEMA

    override fun outputSchema(): JsonNode = OUTPUT_SCHEMA

    override suspend fun execute(
        input: Nothing?,
        context: ToolContext,
    ): ToolExecutionResult {
        val caseId = context.caseId
        return when (caseId) {
            null -> {
                ToolExecutionResult.error(
                    "There is no current case: the tool runs outside a live case.",
                    errorType = "MISSING_CASE_CONTEXT",
                )
            }

            else -> {
                ToolExecutionResult.success(
                    output = "Current case id: $caseId\nCurrent namespace id: ${context.namespaceId}",
                    structuredOutput =
                        objectMapper.valueToTree(
                            mapOf(
                                "caseId" to caseId.toString(),
                                "namespaceId" to context.namespaceId.toString(),
                            ),
                        ),
                )
            }
        }
    }

    companion object {
        /** Name of the tool, bare or after the `__` that follows its integration config name. */
        const val TOOL_NAME = "CurrentCase"

        fun buildToolName(configName: String?): String = configName?.let { "${it}__$TOOL_NAME" } ?: TOOL_NAME

        private val objectMapper = jacksonObjectMapper()

        private const val INPUT_SCHEMA = """{"type":"object","properties":{},"additionalProperties":false}"""

        /** The `outputSchema`: the ids of the current case and of its namespace. */
        val OUTPUT_SCHEMA: JsonNode =
            objectMapper.readTree(
                """
                {
                  "type": "object",
                  "properties": {
                    "caseId": { "type": "string", "format": "uuid", "description": "Id of the current case." },
                    "namespaceId": { "type": "string", "format": "uuid", "description": "Id of the namespace of the current case." }
                  },
                  "required": ["caseId", "namespaceId"]
                }
                """.trimIndent(),
            )
    }
}
