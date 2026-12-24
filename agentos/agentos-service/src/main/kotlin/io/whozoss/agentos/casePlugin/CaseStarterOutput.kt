package io.whozoss.agentos.casePlugin

import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

/**
 * The whole output of the starter tools ([FreeCaseStarterTool], [FreeCaseStarterForUserTool]), as [SCHEMA]
 * declares it: the id of the case they started. A caller that reads the structured output (AgentLoop) parses it
 * back into this class, whichever starter it called.
 */
data class CaseStarterOutput(
    val caseId: UUID,
    val projectId: UUID? = null,
) {
    companion object {
        /** The `outputSchema` of both starter tools. */
        val SCHEMA: JsonNode =
            jacksonObjectMapper().readTree(
                """
                {
                  "type": "object",
                  "properties": {
                    "caseId": { "type": "string", "format": "uuid", "description": "Id of the case that was started." },
                    "projectId": { "type": ["string", "null"], "format": "uuid", "description": "Id of the project the case was created in, null at the namespace level." }
                  },
                  "required": ["caseId"]
                }
                """.trimIndent(),
            )
    }
}
