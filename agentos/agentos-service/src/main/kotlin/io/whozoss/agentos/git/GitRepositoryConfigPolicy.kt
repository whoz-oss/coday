package io.whozoss.agentos.git

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigPolicy
import io.whozoss.agentos.logging.errorSafe
import mu.KLogging
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

/**
 * Validates namespace Git settings and queues preparation after either configuration API saves them.
 *
 * Both APIs end in [io.whozoss.agentos.integrationConfig.IntegrationConfigServiceImpl.create] or `update`,
 * the dedicated namespace screen included, so every rule checked in [validate] holds for both.
 *
 * Reuses [GitRepositorySettingsFactory] for the same stored shape on reads and saves. Saving
 * additionally validates the remote URL and its current DNS resolution; ordinary reads avoid
 * network validation, and the Git runner checks the destination again before remote work.
 */
@Component
class GitRepositoryConfigPolicy(
    private val gitRepoSettingsFactory: GitRepositorySettingsFactory,
    private val checkoutService: RepositoryCheckoutService,
    private val checkoutProvisioner: RepositoryCheckoutProvisioner,
    private val availability: GitAvailability,
    private val worker: ObjectProvider<CaseWorkspaceWorker>,
    private val locationValidator: GitWorkspaceLocationValidator,
) : IntegrationConfigPolicy {
    override fun supports(integrationType: String): Boolean = integrationType.equals(GitRepositoryIntegration.TYPE, ignoreCase = true)

    override fun <T> aroundSave(
        config: IntegrationConfig,
        action: () -> T,
    ): T {
        val namespaceId = config.namespaceId ?: return action() // Validation reports an invalid scope.
        return WorkspaceLifecycleLocks.withNamespace(namespaceId, action)
    }

    override fun afterSave(config: IntegrationConfig) {
        // Both the dedicated settings screen and generic integration CRUD use this path. If queuing the
        // clone fails, the association stays saved: preparing the first case worktree also clones the
        // repository when it is not ready yet.
        try {
            checkoutProvisioner.requestPreparation(gitRepoSettingsFactory.fromConfig(config, validateRemote = false))
        } catch (e: Exception) {
            // The settings factory quotes the repository URL it refuses: DEBUG only.
            logger.errorSafe(e) { "Could not queue the checkout of namespace ${config.namespaceId}" }
        }
    }

    override fun validate(config: IntegrationConfig) {
        if (!availability.isAvailable()) {
            throw BadRequestException("Git repositories require the GIT plugin, which is not loaded on this instance")
        }
        // Without the worker nothing would ever prepare the repository: the checkout would stay
        // PREPARING. Refuse rather than record an association this instance cannot serve.
        if (worker.getIfAvailable() == null) {
            throw ConflictException(
                "Git repositories require the Git worker, which is disabled on this instance (AGENTOS_GIT_WORKER_ENABLED)",
            )
        }
        // Parsing is the validation: the factory raises BadRequestException on anything unusable.
        val settings = gitRepoSettingsFactory.fromConfig(config)
        // Where the worktrees would live needs the namespace and the host's filesystem, so it is a save-time
        // check like the remote URL: reading a saved association never repeats it. Both configuration APIs
        // reach this method (the dedicated screen through unsecuredCreate/unsecuredUpdate), so the rules
        // live here once.
        locationValidator.validate(settings)
        val checkout = checkoutService.findByNamespaceId(settings.namespaceId) ?: return
        if ((checkout.repositoryUrl != settings.repositoryUrl || checkout.mainBranch != settings.mainBranch) &&
            !checkoutProvisioner.canReplaceFailedCheckout(checkout)
        ) {
            throw ConflictException(
                "This namespace already has a checkout of a different repository or main branch. " +
                    "Changing it requires an explicit migration; other settings can still be changed.",
            )
        }
    }

    companion object : KLogging()
}
