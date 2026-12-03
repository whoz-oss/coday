package io.whozoss.factory.workflow.web

import io.swagger.v3.oas.annotations.media.Schema

/**
 * Documented shape of the body of `POST /api/factory/workflows/{workflowId}/steps/{stepId}/agent-continuations`.
 *
 * Documentation only: the controller reads the body as a `Map` so that an unknown field is refused with
 * `INVALID_REQUEST` (a typed body would silently drop it). Keep this class in sync with the key whitelist of
 * `WorkflowController.continueAgent`.
 */
@Schema(description = "Continuation of an agent paused at its iteration limit. No other field is accepted.")
data class AgentContinuationRequestDto(
    @field:Schema(description = "Namespace of the workflow.", requiredMode = Schema.RequiredMode.REQUIRED)
    val namespaceId: String,
    @field:Schema(
        description = "Id of the paused agent event to continue, as advertised by the `continue_agent` allowed action.",
        requiredMode = Schema.RequiredMode.REQUIRED,
    )
    val pauseEventId: String,
    @field:Schema(
        description = "Attempt revision the continuation is fenced on, as advertised by the `continue_agent` allowed action.",
        requiredMode = Schema.RequiredMode.REQUIRED,
    )
    val expectedRevision: Int,
    @field:Schema(
        description = "Optional message posted to the agent. Absent, null and blank all mean `Continue`. " +
            "At most 2000 characters after trimming.",
        maxLength = 2000,
        nullable = true,
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val message: String? = null,
)
