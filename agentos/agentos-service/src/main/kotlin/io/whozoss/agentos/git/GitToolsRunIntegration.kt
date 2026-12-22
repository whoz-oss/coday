package io.whozoss.agentos.git

import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.RunIntegrationCustomizer
import io.whozoss.agentos.agent.RunIntegrationCustomizerOrder
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.core.GitToolParameters
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.permissions.Action
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Binds the `GIT` tool integration to the case's work environment for each run of a case that has one.
 *
 * There the tools only ever work in the worktree, with the Git context recorded when the environment was
 * allocated. The administrative directory is pinned by name, so they never trust the worktree's own
 * `.git` pointer file, which an agent can rewrite, and saved values never override this context. A
 * user who cannot write to the workspace gets no Git tool: the right is Case `WRITE` on the case the environment
 * was created for ([CaseWorkspaceAccess]), whichever case of the environment the run belongs to, since
 * delegation does not confer rights. The worktree is [CaseWorkspace.worktreePath], wherever it is: outside
 * every exchange for a new environment, `repo/` in the exchange of that case for a legacy one. For a case on the
 * namespace root, a `GIT`
 * integration is an ordinary one and reaches the run as configured, as it does on an instance
 * without `agentos.git.workspaces.enabled`, where this customizer is not installed.
 */
@Component
@Order(RunIntegrationCustomizerOrder.GIT_TOOLS)
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class GitToolsRunIntegration(
    private val workspaces: CaseWorkspaceResolver,
    private val access: CaseWorkspaceAccess,
    private val exchangeStorageService: ExchangeStorageService,
) : RunIntegrationCustomizer {
    override fun customize(
        configs: List<IntegrationConfig>,
        context: AgentExecutionContext,
    ): List<IntegrationConfig> {
        if (configs.none { it.integrationType == GitAvailability.TOOLS_INTEGRATION_TYPE }) return configs
        val caseId = context.caseId ?: return configs
        val workspace = workspaces.resolve(caseId) ?: return configs
        val parameters = toolParameters(workspace, context.userId)
        return configs.mapNotNull { config ->
            if (config.integrationType != GitAvailability.TOOLS_INTEGRATION_TYPE) config
            else parameters?.let { withParameters(config, it) }
        }
    }

    private fun toolParameters(
        workspace: CaseWorkspace,
        userId: UUID?,
    ): Map<String, String>? {
        val environment = workspace.environment
        val settings = environment.settings ?: return null
        if (!access.can(userId?.toString(), workspace, Action.WRITE)) return null
        val worktree = workspace.requireUsable()
        val common = exchangeStorageService.namespaceGitDirectory(environment.namespaceId).toAbsolutePath().normalize()
        return mapOf(
            GitToolParameters.WORKING_DIRECTORY to worktree.toString(),
            GitToolParameters.GIT_DIR to common.worktreeRegistration(environment.id).toString(),
            GitToolParameters.COMMON_GIT_DIR to common.toString(),
            GitToolParameters.REPOSITORY_URL to settings.repositoryUrl,
            GitToolParameters.MAIN_BRANCH to settings.mainBranch,
        )
    }

    private fun withParameters(
        config: IntegrationConfig,
        values: Map<String, String>,
    ): IntegrationConfig? {
        val parameters =
            when (val saved = config.parameters) {
                null -> JsonNodeFactory.instance.objectNode()
                is ObjectNode -> saved.deepCopy()
                else -> if (saved.isNull) JsonNodeFactory.instance.objectNode() else return null
            }
        values.forEach { (key, value) -> parameters.put(key, value) }
        return config.copy(parameters = parameters)
    }
}
