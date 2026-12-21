package io.whozoss.agentos.integrationConfig

import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.RunIntegrationCustomizer
import io.whozoss.agentos.agent.RunIntegrationCustomizerOrder
import io.whozoss.agentos.plugin.filesystem.NAMESPACE_CONFIG_PATH_TOKEN
import io.whozoss.agentos.util.jsonTokensPresent
import io.whozoss.agentos.util.substituteJsonTokens
import mu.KLogging
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component

/**
 * Resolves [NAMESPACE_CONFIG_PATH_TOKEN] in the parameters of every integration of a run, for configs of
 * every origin: filesystem, persisted through the API, platform.
 *
 * ## Why at run time
 *
 * The token used to be substituted when a filesystem YAML file was loaded, and so only for those files, with
 * a value frozen in a cache shared by every case of the namespace. What it stands for can depend on the run
 * (the case's worktree, see [NamespaceConfigPathResolver]), which a cache cannot express. It now stays in
 * the parameters as written until a run asks for them, here, with the same lifecycle as the exchange tokens
 * of [io.whozoss.agentos.exchange.ExchangePathRunIntegration].
 *
 * ## What it does
 *
 * - A run whose integrations mention no token returns the very same list and never calls the resolver, which
 *   may read the database: a run that does not use the token must not pay for it. A config without the token
 *   is returned as the same instance.
 * - Otherwise the resolver is asked once for the whole run, and the token is replaced in `parameters` only,
 *   never in the name, the type or the description. The replacement is textual and never normalized:
 *   `{{NAMESPACE_CONFIG_PATH}}/..` stays literal for the plugin to resolve.
 * - When the token stands for nothing on this run ([NamespaceConfigPathResolution.Unavailable]), every
 *   integration that carries it is left out of the run, with no tool and no exception, as
 *   [io.whozoss.agentos.exchange.ExchangePathRunIntegration] does for its own tokens: a literal
 *   `{{NAMESPACE_CONFIG_PATH}}` would be read by a plugin as a relative path, and run or write somewhere
 *   nobody looks. The drop is a warning on a real run and a debug line otherwise, since this customizer is
 *   handed every integration config of the namespace, also where there is no run (a definition preview, an
 *   agent listing).
 *
 * It is installed whatever `agentos.git.workspaces.enabled` says: the token has a meaning without Git.
 *
 * ## Order
 *
 * After [io.whozoss.agentos.git.GitToolsRunIntegration] and before the exchange tokens, see
 * [RunIntegrationCustomizerOrder.NAMESPACE_CONFIG_PATH].
 */
@Component
@Order(RunIntegrationCustomizerOrder.NAMESPACE_CONFIG_PATH)
class NamespaceConfigPathRunIntegration(
    private val resolver: NamespaceConfigPathResolver,
) : RunIntegrationCustomizer {
    override fun customize(
        configs: List<IntegrationConfig>,
        context: AgentExecutionContext,
    ): List<IntegrationConfig> {
        val carrying = configs.filter { carriesToken(it) }
        return when {
            carrying.isEmpty() -> configs
            else -> substituted(configs, resolver.resolve(context), context.caseId != null)
        }
    }

    private fun substituted(
        configs: List<IntegrationConfig>,
        resolution: NamespaceConfigPathResolution,
        isRun: Boolean,
    ): List<IntegrationConfig> =
        when (resolution) {
            is NamespaceConfigPathResolution.Resolved -> {
                val tokens = mapOf(NAMESPACE_CONFIG_PATH_TOKEN to resolution.path)
                configs.map { config ->
                    when {
                        carriesToken(config) -> config.copy(parameters = substituteJsonTokens(config.parameters, tokens))
                        else -> config
                    }
                }
            }

            is NamespaceConfigPathResolution.Unavailable -> {
                configs.filterNot { config ->
                    carriesToken(config).also { carries -> if (carries) logDrop(config, resolution.reason, isRun) }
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
            "Integration '${config.name}' provides no tool: $NAMESPACE_CONFIG_PATH_TOKEN could not be resolved ($reason)"
        }
        when {
            isRun -> logger.warn(message) // safe: a message lambda, not a throwable
            else -> logger.debug(message)
        }
    }

    companion object : KLogging() {
        private val TOKENS = setOf(NAMESPACE_CONFIG_PATH_TOKEN)
    }
}
