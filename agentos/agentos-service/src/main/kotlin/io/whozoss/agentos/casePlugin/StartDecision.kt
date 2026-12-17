package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.user.User

/**
 * What [CaseStarterService.checkCanStart] concludes when a start is allowed: the user the case would run for and the
 * agent that would run it, as deployed to that user.
 */
data class StartDecision(
    val targetUser: User,
    val agent: AgentConfig,
)
