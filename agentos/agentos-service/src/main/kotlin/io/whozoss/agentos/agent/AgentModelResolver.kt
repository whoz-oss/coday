package io.whozoss.agentos.agent

import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.chat.sentTo
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import mu.KLogging
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The model an agent runs on, the provider it is called through and the reasoning effort asked, resolved from the
 * agent's own configuration and the case's choices.
 *
 * The single place this rule lives: the agent launch builds its chat client with it, and the composer shows its answer
 * (see [EffectiveAgentSettingsResolver]), so what the user is told and what runs cannot drift apart.
 */
@Component
class AgentModelResolver(
    private val aiModelService: AiModelService,
    private val aiProviderService: AiProviderService,
) {
    /**
     * Resolve the model and provider of an agent.
     *
     * Model, first that resolves: the case model ([caseModelName]), the agent's own ([agentModelName]), the namespace
     * default. A case model that no longer resolves (model deleted or renamed since it was chosen) is logged and read
     * as no override, so the run goes on with the agent's own model instead of failing.
     *
     * Provider: when [userId] is non-null, delegates to [AiProviderService.resolveProvider] which fetches all four
     * overlay layers in a single query and folds them by precedence. When null, falls back to a direct lookup by id,
     * which preserves Epic 4 behaviour.
     *
     * A non-null [caseReasoningEffort] replaces the model's reasoning effort, whatever the model has
     * configured: the level chosen in the case is the one asked. The provider's API type then decides
     * what is sent ([ResolvedModel.sentReasoningEffort]): nothing for Anthropic and Gemini, which the agent's messages
     * show as not applied. A model that rejects the parameter (gpt-4.x on OpenAI) fails the run with the provider's
     * error until the case goes back to the default.
     *
     * [caseId] and [agentName] only feed the log.
     *
     * @return null when no model resolves
     */
    fun resolve(
        agentModelName: String?,
        namespaceId: UUID,
        userId: UUID?,
        caseModelName: String?,
        caseReasoningEffort: ReasoningEffort?,
        caseId: UUID? = null,
        agentName: String? = null,
    ): ResolvedModel? {
        val baseModel =
            findCaseModelOverride(caseModelName, namespaceId, caseId, agentName)
                ?: agentModelName?.let { aiModelService.findAiModel(namespaceId, it) }
                ?: aiModelService.findAiModel(namespaceId)
        return baseModel?.let { applyOverlaysToModel(it, namespaceId, userId, caseReasoningEffort) }
    }

    private fun applyOverlaysToModel(
        baseModel: AiModel,
        namespaceId: UUID,
        userId: UUID?,
        caseReasoningEffort: ReasoningEffort?,
    ): ResolvedModel {
        val baseProvider = aiProviderService.getById(baseModel.aiProviderId)
        val providerConfig =
            if (userId != null) {
                aiProviderService.resolveProvider(namespaceId, userId, baseProvider.name)
            } else {
                baseProvider
            }
        val modelConfig = caseReasoningEffort?.let { baseModel.copy(reasoningEffort = it) } ?: baseModel

        logger.debug {
            "Resolved model '${baseModel.alias ?: baseModel.apiModelName}' " +
                "-> apiName='${baseModel.apiModelName}' (priority=${baseModel.priority}, " +
                "reasoningEffort=${modelConfig.reasoningEffort}, " +
                "provider='${providerConfig.name}', userId=$userId)"
        }
        return ResolvedModel(model = modelConfig, provider = providerConfig)
    }

    private fun findCaseModelOverride(
        caseModelName: String?,
        namespaceId: UUID,
        caseId: UUID?,
        agentName: String?,
    ): AiModel? {
        val requested = caseModelName ?: return null
        val model = aiModelService.findAiModel(namespaceId, requested)
        if (model == null) {
            // Without a case id this is the read-only path of the composer, which asks on every change of the query:
            // it must not flood the log with a warning the runtime emits anyway.
            val message = {
                "Case $caseId: model override '$requested' no longer resolves in namespace " +
                    "$namespaceId, agent '$agentName' falls back to its own model"
            }
            if (caseId != null) logger.warn { message() } else logger.debug { message() }
        }
        return model
    }

    companion object : KLogging()
}

/**
 * A model and the provider it is called through. [model] carries the effective requested effort: the case's, else
 * the model's own.
 */
data class ResolvedModel(
    val model: AiModel,
    val provider: AiProvider,
) {
    /** What is asked: the case effort, else the model's; null = provider default. */
    val requestedReasoningEffort: ReasoningEffort? get() = model.reasoningEffort

    /** What the provider receives: null for Anthropic and Gemini, or when nothing is asked. */
    val sentReasoningEffort: ReasoningEffort? get() = model.reasoningEffort?.sentTo(provider.apiType)

    /** Whether an effort can be sent at all to this provider. */
    val effortApplies: Boolean get() = provider.apiType.supportsReasoningEffort
}
