package io.whozoss.agentos.integrationConfig

import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.RunIntegrationCustomizer
import io.whozoss.agentos.agent.RunIntegrationCustomizerOrder
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.jsonTokensPresent
import io.whozoss.agentos.util.substituteJsonTokens
import mu.KLogging
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component

/**
 * Resolves the user's external identity for an integration header towards a trusted service such as Factory,
 * without hardcoding a user. Every resolution covers configs of every origin and never rewrites stored configs.
 * Only parameters are substituted, never the name, type or description. An unresolvable identity drops the
 * integration instead of sending a literal identity token. Runs at [RunIntegrationCustomizerOrder.USER_EXTERNAL_ID].
 */
@Component
@Order(RunIntegrationCustomizerOrder.USER_EXTERNAL_ID)
class UserExternalIdRunIntegration(
    private val userService: UserService,
) : RunIntegrationCustomizer {
    override fun customize(
        configs: List<IntegrationConfig>,
        context: AgentExecutionContext,
    ): List<IntegrationConfig> {
        val carrying = configs.filter { carriesToken(it) }
        return when {
            carrying.isEmpty() -> configs
            else -> substituted(configs, externalId(context), context)
        }
    }

    private fun externalId(context: AgentExecutionContext): String? =
        context.userId
            ?.let { id -> runCatching { userService.findById(id)?.externalId }.getOrNull() }
            ?.takeIf { it.isNotBlank() }

    private fun substituted(
        configs: List<IntegrationConfig>,
        externalId: String?,
        context: AgentExecutionContext,
    ): List<IntegrationConfig> =
        when {
            externalId != null -> {
                val tokens = mapOf(USER_EXTERNAL_ID_TOKEN to externalId)
                configs.map { config ->
                    when {
                        carriesToken(config) -> config.copy(parameters = substituteJsonTokens(config.parameters, tokens))
                        else -> config
                    }
                }
            }

            else -> {
                val reason = if (context.userId == null) "no user on this resolution" else "the user has no externalId"
                configs.filterNot { config ->
                    carriesToken(config).also { carries -> if (carries) logDrop(config, reason, context.caseId != null) }
                }
            }
        }

    private fun carriesToken(config: IntegrationConfig): Boolean = jsonTokensPresent(config.parameters, TOKENS).isNotEmpty()

    private fun logDrop(
        config: IntegrationConfig,
        reason: String,
        isRun: Boolean,
    ) {
        val message = {
            "Integration '${config.name}' provides no tool: $USER_EXTERNAL_ID_TOKEN could not be resolved ($reason)"
        }
        when {
            isRun -> logger.warn(message)
            else -> logger.debug(message)
        }
    }

    companion object : KLogging() {
        const val USER_EXTERNAL_ID_TOKEN = "{{USER_EXTERNAL_ID}}"
        private val TOKENS = setOf(USER_EXTERNAL_ID_TOKEN)
    }
}
