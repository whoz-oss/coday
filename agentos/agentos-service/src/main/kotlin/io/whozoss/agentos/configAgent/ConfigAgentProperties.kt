package io.whozoss.agentos.configAgent

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Platform settings of the built-in AGENTOS_CONFIG integration. Bound from `agentos.config-agent`.
 * Env: AGENTOS_CONFIG_AGENT_ALLOW_AGENT_DEPLOYMENT. Read at startup.
 *
 * [allowAgentDeployment]: whether a plan of the config agent may make an agent available to people
 * (see [PlannedOperation.requestsAgentDeployment]). False by default: deployment is a manual action of the
 * namespace admin. It is a platform property on purpose, so that no agent can propose to change it.
 */
@ConfigurationProperties(prefix = "agentos.config-agent")
data class ConfigAgentProperties(
    val allowAgentDeployment: Boolean = false,
)
