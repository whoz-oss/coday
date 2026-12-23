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
import io.whozoss.agentos.user.UserService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Binds the `GIT` tool integration to the family's worktree for each run of an equipped family.
 *
 * There the tools only ever work in the worktree, with the Git context recorded when the family was
 * equipped. The administrative directory is pinned by name, so they never trust the worktree's own
 * `.git` pointer file, which an agent can rewrite, and saved values never override this context. A
 * user who cannot write to the workspace gets no Git tool: the right is Case `WRITE` on the **root case**
 * that owns the workspace ([CaseWorkspaceAccess]), whichever case of the family the run belongs to, since
 * delegation does not confer rights. The worktree is [CaseWorkspace.worktreePath], wherever it is: outside
 * every exchange for a new binding, `repo/` in the root case's exchange for a legacy one. Outside an
 * equipped family, a `GIT`
 * integration is an ordinary one and reaches the run as configured, as it does on an instance
 * without `agentos.git.workspaces.enabled`, where this customizer is not installed.
 *
 * The same context names the **run initiator**, the Git author of the commits made in the workspace: the
 * creator of the family's root case ([CaseResourceBinding.familyUserId]), resolved from the user records.
 * It is independent of the user running the current step, so a retry, a replay or a continuation by someone
 * else keeps the attribution. The author values are always removed from saved parameters, then written only
 * when the initiator is resolved: a saved value can never stand for it.
 */
@Component
@Order(RunIntegrationCustomizerOrder.GIT_TOOLS)
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class GitToolsRunIntegration(
    private val workspaces: CaseWorkspaceResolver,
    private val access: CaseWorkspaceAccess,
    private val exchangeStorageService: ExchangeStorageService,
    private val users: UserService,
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
        val binding = workspace.binding
        val settings = binding.settings ?: return null
        if (!access.can(userId?.toString(), workspace, Action.WRITE)) return null
        val worktree = workspace.requireUsable()
        val common = exchangeStorageService.namespaceGitDirectory(binding.namespaceId).toAbsolutePath().normalize()
        return mapOf(
            GitToolParameters.WORKING_DIRECTORY to worktree.toString(),
            GitToolParameters.GIT_DIR to common.worktreeRegistration(binding.rootCaseId).toString(),
            GitToolParameters.COMMON_GIT_DIR to common.toString(),
            GitToolParameters.REPOSITORY_URL to settings.repositoryUrl,
            GitToolParameters.MAIN_BRANCH to settings.mainBranch,
        ) + initiatorParameters(binding.familyUserId)
    }

    /**
     * The run initiator as a Git identity, or nothing when it cannot be resolved: no creator (a scheduled
     * prompt, an agent-started family), an unknown user, or no usable name and email. The email is the user's
     * own, else the external id when that is an address. The plugin then refuses to commit.
     */
    private fun initiatorParameters(initiatorId: UUID?): Map<String, String> {
        val initiator = initiatorId?.let { users.findById(it) }
        val email = initiator?.let { listOf(it.email, it.externalId).map(String::trim).firstOrNull { address -> '@' in address } }
        return when {
            initiator == null || email == null -> emptyMap()
            else -> mapOf(GitToolParameters.COMMIT_AUTHOR_NAME to initiator.displayName(), GitToolParameters.COMMIT_AUTHOR_EMAIL to email)
        }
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
        // A saved value must never stand for the initiator: drop it, then write the resolved one if any.
        parameters.remove(GitToolParameters.COMMIT_AUTHOR_NAME)
        parameters.remove(GitToolParameters.COMMIT_AUTHOR_EMAIL)
        values.forEach { (key, value) -> parameters.put(key, value) }
        return config.copy(parameters = parameters)
    }
}
