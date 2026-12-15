package io.whozoss.agentos.agent

import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.agentConfig.shadowedAgentConfig
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The model and reasoning effort the next message of a user will really run with, so the composer can show them.
 *
 * Resolves "which agent" with the rules of the runtime ([AgentService.resolveAgentName] for a typed name,
 * [DefaultAgentResolver] otherwise, then the namespace-over-platform shadowing of the agent configs) and "which model
 * and effort" with [AgentModelResolver], the code the agent launch calls. It builds no tool, MCP client or OAuth flow:
 * it stays a light read.
 *
 * Never throws for "nothing resolves": the answer carries what could be resolved and null for the rest, so the
 * composer degrades instead of failing.
 */
@Component
class EffectiveAgentSettingsResolver(
    private val agentService: AgentService,
    private val agentConfigService: AgentConfigService,
    private val defaultAgentResolver: DefaultAgentResolver,
    private val agentModelResolver: AgentModelResolver,
) {
    /**
     * @param agentName the agent as typed after `@` or as recorded by the last agent selection, matched as a prefix;
     *   null or blank for the namespace default agent
     * @param modelName the case model override (alias or API name), null when the case has none
     * @param reasoningEffort the case reasoning effort override, null when the case has none
     */
    fun resolve(
        namespaceId: UUID,
        userId: UUID,
        agentName: String?,
        modelName: String?,
        reasoningEffort: ReasoningEffort?,
    ): EffectiveAgentSettings {
        val typedName = agentName?.takeIf { it.isNotBlank() }
        val resolvedName =
            when (typedName) {
                null -> defaultAgentResolver.resolve(namespaceId, userId).agentName
                else -> agentService.resolveAgentName(typedName, namespaceId, userId)
            }
        return resolvedName?.let { resolveForAgent(it, namespaceId, userId, modelName, reasoningEffort) }
            ?: EffectiveAgentSettings()
    }

    private fun resolveForAgent(
        name: String,
        namespaceId: UUID,
        userId: UUID,
        modelName: String?,
        reasoningEffort: ReasoningEffort?,
    ): EffectiveAgentSettings {
        val config =
            shadowedAgentConfig(
                agentConfigService
                    .findDeployedByNamespaceIdAndUserIdAndName(
                        namespaceId = namespaceId,
                        userId = userId,
                        agentName = name.lowercase(),
                    ).filter { it.name.equals(name, ignoreCase = true) },
            )
        val resolved =
            config?.let {
                agentModelResolver.resolve(
                    agentModelName = it.modelName,
                    namespaceId = namespaceId,
                    userId = userId,
                    caseModelName = modelName,
                    caseReasoningEffort = reasoningEffort,
                    agentName = it.name,
                )
            }
        return when {
            config == null -> EffectiveAgentSettings(agentName = name)
            resolved == null -> EffectiveAgentSettings(agentName = config.name)
            else ->
                EffectiveAgentSettings(
                    agentName = config.name,
                    modelAlias = resolved.model.alias,
                    apiModelName = resolved.model.apiModelName,
                    reasoningEffort = resolved.sentReasoningEffort,
                    requestedReasoningEffort = resolved.requestedReasoningEffort,
                    effortApplies = resolved.effortApplies,
                )
        }
    }
}

/**
 * What an agent will run with.
 *
 * @property agentName The agent that answers; null when none resolves.
 * @property modelAlias The alias of the resolved model; null when it has none or no model resolves.
 * @property apiModelName The API name of the resolved model; null when no model resolves.
 * @property reasoningEffort The level the provider receives; null when none is sent.
 * @property requestedReasoningEffort The level asked, the case's else the model's; null for the provider default.
 * @property effortApplies False when the provider takes no reasoning effort (Anthropic, Gemini).
 */
data class EffectiveAgentSettings(
    val agentName: String? = null,
    val modelAlias: String? = null,
    val apiModelName: String? = null,
    val reasoningEffort: ReasoningEffort? = null,
    val requestedReasoningEffort: ReasoningEffort? = null,
    val effortApplies: Boolean = true,
)
