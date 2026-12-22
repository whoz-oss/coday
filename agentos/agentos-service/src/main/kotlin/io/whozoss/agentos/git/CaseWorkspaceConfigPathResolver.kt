package io.whozoss.agentos.git

import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.integrationConfig.DefaultNamespaceConfigPathResolver
import io.whozoss.agentos.integrationConfig.NamespaceConfigPathResolution
import io.whozoss.agentos.integrationConfig.NamespaceConfigPathResolver
import io.whozoss.agentos.permissions.Action
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Makes `{{NAMESPACE_CONFIG_PATH}}` follow the case's Git worktree.
 *
 * The namespace's `configPath` lives inside the main clone of its repository. A case with a worktree
 * works on its own copy of that repository, so an integration that must run in the code (the build, the
 * scripts, a ktlint) has to run in the worktree, at the same place inside it: the location of the
 * configuration in the repository is frozen on the environment ([WorkEnvironment.configPathInRepository]).
 *
 * | The run | The token stands for |
 * |---|---|
 * | no case (a definition preview, a listing), or a family with no workspace | the namespace's `configPath` ([DefaultNamespaceConfigPathResolver]) |
 * | workspace ready, directory on disk, user holds Case `WRITE` on the root case | `<worktree>/<configPathInRepository>` |
 * | a legacy workspace (no frozen path) that froze a location | `<root exchange>/repo/<configPathInRepository>` |
 * | a legacy workspace that froze none | the namespace's `configPath`, the rule before this existed |
 * | not ready, directory missing, permission denied, or a new workspace allocated for a namespace without a config path | nothing: the integrations carrying the token are left out of the run |
 *
 * It **never falls back to the main clone** when the worktree exists but cannot be used: a build or a
 * script pointed at the namespace clone would change the repository of someone else's checkout, and
 * nothing would tell the person that their case worked elsewhere.
 *
 * Lazy: nothing is read at construction. The customizer only calls it when a config of the run carries
 * the token, and it reads the case and its environment only then.
 *
 * Only the **value** of the token follows the worktree. The configurations that carry it (agents,
 * integrations, skills, prompts) are still read from the namespace's `configPath`, in the main clone,
 * never from the worktree: the worktree is where agents write freely, and the configuration decides what
 * they may run, so reading it from there would let an agent widen its own tools for its next run. It is
 * also frozen at the case base, and the configuration is a namespace setting used outside any case. See
 * `docs/git-workspaces.md`.
 *
 * Installed only with `agentos.git.workspaces.enabled`. Without it, the default resolver answers.
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class CaseWorkspaceConfigPathResolver(
    private val workspaces: CaseWorkspaceResolver,
    private val access: CaseWorkspaceAccess,
    private val default: DefaultNamespaceConfigPathResolver,
) : NamespaceConfigPathResolver {
    override fun resolve(context: AgentExecutionContext): NamespaceConfigPathResolution {
        val caseId = context.caseId ?: return default.resolve(context)
        val workspace = workspaces.resolve(caseId) ?: return default.resolve(context)
        val environment = workspace.environment
        val legacy = environment.worktreePath == null
        return when {
            // A legacy environment that never recorded where its configuration sits keeps the historic meaning.
            legacy && environment.configPathInRepository == null -> {
                default.resolve(context)
            }

            !access.can(context.userId?.toString(), workspace, Action.WRITE) -> {
                unavailable(caseId, "the user of this run may not write the workspace of case ${workspace.ownerCaseId}")
            }

            !legacy && environment.configPathInRepository == null -> {
                unavailable(caseId, "the namespace had no config path when this workspace was created")
            }

            else -> {
                inWorktree(caseId, workspace, requireNotNull(environment.configPathInRepository) { "checked above" })
            }
        }
    }

    /** `<worktree>/<configPathInRepository>`, once the workspace is ready and its directory exists. */
    private fun inWorktree(
        caseId: UUID,
        workspace: CaseWorkspace,
        configPathInRepository: String,
    ): NamespaceConfigPathResolution =
        workspace.unavailableReason()?.let { unavailable(caseId, it) }
            ?: worktreeDirectory(workspace.worktreePath)?.let { NamespaceConfigPathResolution.Resolved(inside(it, configPathInRepository)) }
            ?: unavailable(caseId, "the worktree directory ${workspace.worktreePath} does not exist")

    private fun worktreeDirectory(path: Path): Path? = path.takeIf { Files.isDirectory(it) }

    /** Joined, never normalized: an empty relative path is the worktree itself. */
    private fun inside(
        worktree: Path,
        relative: String,
    ): String = if (relative.isEmpty()) worktree.toString() else worktree.resolve(relative).toString()

    private fun unavailable(
        caseId: UUID,
        reason: String,
    ): NamespaceConfigPathResolution {
        val message = "the case worktree cannot serve the config path of case $caseId: $reason"
        logger.debug { message }
        return NamespaceConfigPathResolution.Unavailable(message)
    }

    companion object : KLogging()
}
