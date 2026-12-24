package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper

/**
 * Tool that tells the agent the id of the case it runs in, the id of the namespace of that case and the project the
 * case belongs to, if any.
 *
 * The ids come from the [ToolContext] set by the runtime ([ToolContext.caseId], fed by `runCaseId`, and
 * [ToolContext.namespaceId]), never from what the LLM sent: the tool has no input. The project is read by
 * [CaseToolService.findCurrentCaseProject] from the case of the run. Showing an agent the identifiers of its own run
 * grants nothing, so the tool needs no user and no permission check.
 *
 * When the context has no case (no live case), it returns the error `MISSING_CASE_CONTEXT`, as [ShareCaseTool] does.
 *
 * @param configName The integration config name, used as tool-name prefix.
 * @param caseToolService Gives the project of the current case.
 */
class CurrentCaseTool(
    configName: String?,
    private val caseToolService: CaseToolService,
) : StandardTool<Nothing> {
    override val name: String = buildToolName(configName)
    override val version: String = "1.1.0"
    override val paramType: Class<Nothing>? = null

    override val description: String =
        "Get the id of the current case (the conversation this agent runs in), the id of its namespace and the " +
            "project it belongs to (none when the case is at the namespace level). Use it when another tool, a file " +
            "or a message needs these ids. It takes no input."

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
                val project = caseToolService.findCurrentCaseProject(caseId)
                val projectLine =
                    project?.let { "Current project: ${it.name} (${it.id})" } ?: "Current project: none (namespace level)"
                ToolExecutionResult.success(
                    output = "Current case id: $caseId\nCurrent namespace id: ${context.namespaceId}\n$projectLine",
                    structuredOutput =
                        objectMapper.valueToTree(
                            mapOf(
                                "caseId" to caseId.toString(),
                                "namespaceId" to context.namespaceId.toString(),
                                "projectId" to project?.id?.toString(),
                                "projectName" to project?.name,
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

        /** The `outputSchema`: the ids of the current case, of its namespace and of its project (null at the namespace level). */
        val OUTPUT_SCHEMA: JsonNode =
            objectMapper.readTree(
                """
                {
                  "type": "object",
                  "properties": {
                    "caseId": { "type": "string", "format": "uuid", "description": "Id of the current case." },
                    "namespaceId": { "type": "string", "format": "uuid", "description": "Id of the namespace of the current case." },
                    "projectId": { "type": ["string", "null"], "format": "uuid", "description": "Id of the project of the current case, null at the namespace level." },
                    "projectName": { "type": ["string", "null"], "description": "Name of the project of the current case, null at the namespace level." }
                  },
                  "required": ["caseId", "namespaceId"]
                }
                """.trimIndent(),
            )
    }
}
