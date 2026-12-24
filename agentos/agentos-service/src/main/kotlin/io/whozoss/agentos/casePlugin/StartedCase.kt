package io.whozoss.agentos.casePlugin

import java.util.UUID

/**
 * What [CaseStarterService.start] returns: the case it started. It exists and its first turn has been handed to
 * the runtime, so it runs in the background.
 *
 * @param userId The user the case runs for: the caller, or the user the caller named.
 * @param agentName The canonical name of the agent that works on it, as deployed, not as the caller typed it.
 * @param projectId The project the case belongs to, null at the namespace level.
 * @param projectName The name of that project, null at the namespace level or when it could not be loaded.
 */
data class StartedCase(
    val caseId: UUID,
    val userId: UUID,
    val agentName: String,
    val projectId: UUID? = null,
    val projectName: String? = null,
)
