package io.whozoss.agentos.git

import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Reads the Git association of a namespace.
 *
 * The single entry point every Git-aware code path uses to answer "is this namespace associated
 * with a repository, and how". It deliberately offers no way to ask the question through the
 * layered [IntegrationConfigService.findEffective] resolution.
 */
@Service
class GitRepositoryAssociationService(
    private val integrationConfigService: IntegrationConfigService,
    private val gitRepoSettingsFactory: GitRepositorySettingsFactory,
) {
    /**
     * The namespace's parsed Git association, or null when it has none.
     *
     * Invalid stored fields raise rather than silently disabling Git. DNS and transport checks
     * are repeated by the runner before network operations, without blocking configuration reads.
     *
     * @throws io.whozoss.agentos.exception.BadRequestException when the stored row is not a usable
     *   association.
     */
    fun findSettings(namespaceId: UUID): GitRepositorySettings? =
        activeConfig(namespaceId)?.let { gitRepoSettingsFactory.fromConfig(it, validateRemote = false) }

    /**
     * What the namespace's settings mean for a new root case: [WorktreeAutomation.ENABLED] only when the
     * switch is on **and** a Git root path is set. The switch (`autoWorktreeForRootCases`) stays as stored
     * for the settings screen, but a worktree needs a Git root to be placed from and that has no default,
     * so a namespace with the switch on and no Git root equips nothing ([WorktreeAutomation.MISSING_GIT_ROOT]).
     * Reads the two raw parameters only, never the other fields, so a case creation never parses the rest.
     */
    fun worktreeAutomation(namespaceId: UUID): WorktreeAutomation =
        activeConfig(namespaceId)?.let { GitRepositoryIntegration.worktreeAutomation(it.parameters) }
            ?: WorktreeAutomation.DISABLED

    /**
     * Disabled automation must never make ordinary conversation creation depend on Git. The saved
     * shape is parsed here. DNS and transport checks belong to actual Git execution. Null as well when
     * automation is on without a Git root path: nothing can be equipped then ([worktreeAutomation]).
     */
    fun findAutomaticSettings(namespaceId: UUID): GitRepositorySettings? =
        activeConfig(namespaceId)
            ?.takeIf { GitRepositoryIntegration.worktreeAutomation(it.parameters) == WorktreeAutomation.ENABLED }
            ?.let { gitRepoSettingsFactory.fromConfig(it, validateRemote = false) }

    private fun activeConfig(namespaceId: UUID): IntegrationConfig? =
        integrationConfigService.findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE)
}
