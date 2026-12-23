package io.whozoss.agentos.git

import tools.jackson.databind.ObjectMapper
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.namespace.NamespaceService
import jakarta.validation.Valid
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Namespace settings: associate a repository, and choose whether new root cases get a worktree.
 *
 * A dedicated surface rather than the generic integration-configuration screens, for two
 * reasons this feature made concrete:
 *
 * - the association is a **capability of the namespace**, not a tool an agent can pick, and the
 *   generic screens list every namespace configuration as agent-selectable;
 * - the screen needs the checkout's preparation state next to the settings, which the generic
 *   CRUD has no notion of.
 *
 * Underneath it is still one namespace-shared `GIT_REPOSITORY` configuration, so the existing
 * persistence, uniqueness constraint, audit and validation all apply unchanged.
 */
@RestController
class NamespaceGitController(
    private val integrationConfigService: IntegrationConfigService,
    private val associationService: GitRepositoryAssociationService,
    private val checkoutService: RepositoryCheckoutService,
    private val objectMapper: ObjectMapper,
    private val namespaceService: NamespaceService,
    private val gitAvailability: GitAvailability,
) {
    @GetMapping("/api/namespaces/{namespaceId}/git", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    fun getAssociation(
        @PathVariable namespaceId: UUID,
    ): NamespaceGitResource {
        requireGit()
        val settings =
            try {
                associationService.findSettings(namespaceId)
            } catch (e: Exception) {
                // A stored-but-unusable association must still be visible in the screen that can
                // repair it, so report it rather than failing the whole page.
                // The settings factory quotes the repository URL it refuses: DEBUG only.
                logger.warnSafe(e) { "Namespace $namespaceId has an unusable Git association" }
                return NamespaceGitResource(
                    associated = true,
                    checkoutStatus = RepositoryCheckoutStatus.FAILED,
                    checkoutFailureReason = "Cannot load the saved Git association. Retry before changing its settings.",
                )
            } ?: return NamespaceGitResource(associated = false)

        val checkout = checkoutService.findByNamespaceId(namespaceId)
        // What the saved expressions resolve to now, for the admin screen. Pure computation, no filesystem
        // access, and only when a Git root is set: reading never depends on the host, like the other fields.
        val locations =
            settings.gitRootPath?.let {
                GitWorkspaceLocations.resolveOrNull(it, settings.worktreesPath, namespaceService.findById(namespaceId)?.configPath)
            }
        return NamespaceGitResource(
            associated = true,
            repositoryUrl = settings.repositoryUrl,
            mainBranch = settings.mainBranch,
            serviceAuthSettingName = settings.serviceAuthSettingName,
            serviceAuthSettingId = settings.serviceAuthSettingId,
            autoWorktreeForRootCases = settings.autoWorktreeForRootCases,
            setupCommand = settings.setupCommand,
            gitRootPath = settings.gitRootPath,
            worktreesPath = settings.worktreesPath,
            resolvedGitRootPath = locations?.gitRoot?.toString(),
            resolvedWorktreesPath = locations?.worktreesRoot?.toString(),
            checkoutStatus = checkout?.status,
            checkoutFailureReason = checkout?.failureReason,
            lastFetchedAt = checkout?.lastFetchedAt,
        )
    }

    /**
     * Associate a repository, or update the existing association.
     *
     * Idempotent by namespace: there is at most one association, so this creates it or edits it in
     * place. Values are validated server-side before anything is stored: the shape here and in the
     * settings factory, the rest (locations, remote, checkout) by [GitRepositoryConfigPolicy] on the
     * `unsecuredCreate` / `unsecuredUpdate` below, which go through the same policies as the generic CRUD.
     */
    @PutMapping(
        "/api/namespaces/{namespaceId}/git",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    fun setAssociation(
        @PathVariable namespaceId: UUID,
        @Valid @RequestBody request: NamespaceGitRequest,
    ): NamespaceGitResource {
        requireGit()
        namespaceService.findById(namespaceId)
            ?: throw ResourceNotFoundException("Namespace not found: $namespaceId")
        val existing = integrationConfigService.findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE)
        val serviceAuthSettingName = request.serviceAuthSettingName?.trim()?.takeIf { it.isNotEmpty() }
        if (serviceAuthSettingName == null && request.serviceAuthSettingId == null) {
            throw BadRequestException("serviceAuthSettingName is required")
        }

        val parameters =
            objectMapper.valueToTree<tools.jackson.databind.JsonNode>(
                buildMap {
                    put(GitRepositoryIntegration.PARAM_REPOSITORY_URL, request.repositoryUrl.trim())
                    put(
                        GitRepositoryIntegration.PARAM_MAIN_BRANCH,
                        request.mainBranch?.trim()?.takeIf { it.isNotEmpty() } ?: GitRepositoryIntegration.DEFAULT_MAIN_BRANCH,
                    )
                    // Saving by name drops the legacy id: the row then carries exactly one reference.
                    when (serviceAuthSettingName) {
                        null -> put(GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_ID, request.serviceAuthSettingId.toString())
                        else -> put(GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME, serviceAuthSettingName)
                    }
                    put(GitRepositoryIntegration.PARAM_AUTO_WORKTREE, request.autoWorktreeForRootCases)
                    request.setupCommand?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        put(GitRepositoryIntegration.PARAM_SETUP_COMMAND, it)
                    }
                    // Stored as entered (trimmed): the expressions are the admin's, resolved only when used.
                    request.gitRootPath?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        put(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH, it)
                    }
                    request.worktreesPath?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        put(GitRepositoryIntegration.PARAM_WORKTREES_PATH, it)
                    }
                },
            )

        val config =
            existing?.copy(parameters = parameters)
                ?: IntegrationConfig(
                    namespaceId = namespaceId,
                    userId = null,
                    name = DEFAULT_CONFIG_NAME,
                    integrationType = GitRepositoryIntegration.TYPE,
                    description = "Repository associated with this namespace",
                    parameters = parameters,
                )

        when (existing) {
            null -> integrationConfigService.unsecuredCreate(config)
            else -> integrationConfigService.unsecuredUpdate(config)
        }
        logger.info { "Namespace $namespaceId associated with a repository" }

        return getAssociation(namespaceId)
    }

    /**
     * Remove the association.
     *
     * Only the configuration is removed. Existing workspaces keep their binding and their
     * worktree: a family is equipped by the presence of its binding, never by the namespace's
     * current settings, so disassociating must not strip work in progress.
     */
    @DeleteMapping("/api/namespaces/{namespaceId}/git", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    fun removeAssociation(
        @PathVariable namespaceId: UUID,
    ): NamespaceGitResource {
        requireGit()
        val existing =
            integrationConfigService.findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE)
                ?: throw ResourceNotFoundException("Namespace $namespaceId has no repository associated")

        // Using the unchecked `delete` rather than a hypothetical `deleteForCaller` is deliberate
        // here: this endpoint is a namespace capability, not a user-owned overlay. Authorization
        // is already enforced by the `@PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")`
        // annotation above — the caller has already proven WRITE on the namespace. A `deleteForCaller`
        // path would require a `Caller` built from `userService.getCurrentUser()`, which would
        // add a DB round-trip and then re-check the same namespace permission `ScopedAccessPolicy`
        // already enforced by the annotation. The GIT_REPOSITORY config is always namespace-shared
        // (namespaceId non-null, userId null), so `ScopedAccessPolicy.requireAdminForPlatform`
        // would be a no-op anyway.
        integrationConfigService.delete(existing.id)
        logger.info { "Namespace $namespaceId disassociated from its repository" }
        return NamespaceGitResource(associated = false)
    }

    /** These settings exist only while the GIT plugin is loaded, see [GitAvailability]. */
    private fun requireGit() {
        if (!gitAvailability.isAvailable()) {
            throw ResourceNotFoundException("Git is not available on this instance: the GIT plugin is not loaded")
        }
    }

    companion object : KLogging() {
        private const val DEFAULT_CONFIG_NAME = "project-repository"
    }
}
