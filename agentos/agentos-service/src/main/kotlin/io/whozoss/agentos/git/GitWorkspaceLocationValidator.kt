package io.whozoss.agentos.git

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.namespace.NamespaceService
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path

/**
 * Save-time validation of where a namespace's Git workspaces live.
 *
 * Everything that can be decided from the expressions and the namespace's config path is decided by
 * [GitWorkspaceLocations]. This adds the one thing only the host can answer: that the Git root is
 * a directory holding a `.git` (a directory, or the file of a linked worktree).
 *
 * It runs on save only, through [GitRepositoryConfigPolicy], and never when an association is read:
 * a saved association must stay readable (and the settings screen able to repair it) while the host
 * changes under it, the same way the remote URL is checked on save and re-checked by the Git runner
 * before it is used.
 */
@Component
class GitWorkspaceLocationValidator(
    private val namespaceService: NamespaceService,
) {
    /**
     * @throws BadRequestException when the locations of [settings] are unusable.
     */
    fun validate(settings: GitRepositorySettings) {
        // No Git root, nothing to place worktrees from: a lone worktreesPath is kept as entered and
        // checked together with the Git root once that is set.
        settings.gitRootPath?.let { gitRootPath ->
            val configPath = namespaceService.findById(settings.namespaceId)?.configPath
            val locations = GitWorkspaceLocations.resolve(gitRootPath, settings.worktreesPath, configPath)
            requireGitRepository(locations.gitRoot)
        }
    }

    private fun requireGitRepository(gitRoot: Path) {
        when {
            !Files.isDirectory(gitRoot) -> {
                throw BadRequestException("The Git root '$gitRoot' does not exist or is not a directory on the server")
            }

            !Files.exists(gitRoot.resolve(GIT_ENTRY)) -> {
                throw BadRequestException("The Git root '$gitRoot' does not contain a $GIT_ENTRY: it is not the root of a Git clone")
            }
        }
    }

    private companion object {
        const val GIT_ENTRY = ".git"
    }
}
