package io.whozoss.agentos.app

import io.whozoss.agentos.exchange.ExchangeCapabilityService
import io.whozoss.agentos.git.CaseResourceStatus
import io.whozoss.agentos.git.GitExchangeRootResolver
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.user.User
import mu.KLogging
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

/**
 * `GET /api/apps/case-workspaces/{caseId}` — where a case family's Git worktree is, for an app that runs
 * commands in it itself (Factory's build and test steps, on the same host as AgentOS).
 *
 * The public `GET /api/cases/{caseId}/workspace` view deliberately carries no filesystem path; this one
 * does, so it takes the same gates as an app tool call: a registered app key whose registration has
 * `caseWorkspaces: true`, and a caller who can read the case (and the family's owner case).
 *
 * [AppCaseWorkspace.repositoryPath] is set only while the workspace is READY: a caller must never be
 * handed a directory that is still being prepared, or failed, and fall back to running there.
 */
@RestController
@RequestMapping("/api/apps", produces = [MediaType.APPLICATION_JSON_VALUE])
class AppCaseWorkspaceController(
    private val appProperties: AppProperties,
    private val roots: ObjectProvider<GitExchangeRootResolver>,
    private val capabilities: ExchangeCapabilityService,
) {
    @GetMapping("/case-workspaces/{caseId}")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    fun get(
        @RequestHeader(AppToolCallController.APP_KEY_HEADER, required = false) appKey: String?,
        @AuthenticationPrincipal user: User,
        @PathVariable caseId: UUID,
        @RequestHeader(AppToolCallController.APP_NAME_HEADER, required = false) appName: String? = null,
    ): AppCaseWorkspace {
        val app =
            appProperties.resolve(appKey, appName)
                ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unknown or missing ${AppToolCallController.APP_KEY_HEADER}")
        if (!app.caseWorkspaces) {
            logger.warn { "[AppCaseWorkspace] app=${app.name} refused case=$caseId: caseWorkspaces not granted" }
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "App '${app.name}' may not read case workspaces")
        }
        // Git workspaces disabled: no family is ever equipped.
        val resolver = roots.ifAvailable ?: return AppCaseWorkspace(caseId = caseId, equipped = false)
        val root = resolver.resolveGit(caseId)
        capabilities.requireCaseAccess(user.id.toString(), caseId, root.exchange, Action.READ)
        val binding = root.binding ?: return AppCaseWorkspace(caseId = caseId, equipped = false)
        logger.info { "[AppCaseWorkspace] app=${app.name} user=${user.id} case=$caseId status=${binding.status}" }
        return AppCaseWorkspace(
            caseId = caseId,
            equipped = true,
            rootCaseId = binding.rootCaseId,
            status = binding.status,
            repositoryPath = if (binding.status == CaseResourceStatus.READY) root.repositoryPath.toAbsolutePath().normalize().toString() else null,
            branchName = binding.branchName,
            baseSha = binding.baseSha,
            failureReason = binding.failureReason,
        )
    }

    companion object : KLogging()
}

/**
 * A case family's workspace as an app sees it.
 *
 * @param equipped false for a family without a Git workspace (or with Git workspaces disabled).
 * @param repositoryPath absolute path of the worktree, only while [status] is READY.
 */
data class AppCaseWorkspace(
    val caseId: UUID,
    val equipped: Boolean,
    val rootCaseId: UUID? = null,
    val status: CaseResourceStatus? = null,
    val repositoryPath: String? = null,
    val branchName: String? = null,
    val baseSha: String? = null,
    val failureReason: String? = null,
)
