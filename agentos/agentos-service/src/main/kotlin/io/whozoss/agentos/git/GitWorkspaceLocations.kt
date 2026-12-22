package io.whozoss.agentos.git

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.plugin.filesystem.NAMESPACE_CONFIG_PATH_TOKEN
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.UUID

/**
 * Where the Git workspaces of a namespace live on the host, computed from what the admin entered.
 *
 * The admin states two expressions, never computed by the service: the Git root of the main clone
 * ([GitRepositoryIntegration.PARAM_GIT_ROOT_PATH]) and, optionally, the folder that holds the case
 * worktrees ([GitRepositoryIntegration.PARAM_WORKTREES_PATH]). Each is either an absolute path or
 * one starting with `{{NAMESPACE_CONFIG_PATH}}`, so a committed configuration can follow wherever
 * a developer cloned the repository. This turns them into absolute normalized paths.
 *
 * Pure on purpose: no filesystem access, so it serves the settings screen (which shows what the
 * expressions resolve to), the save-time validation ([GitWorkspaceLocationValidator], which adds the
 * `.git` check the filesystem alone can answer) and the worktree provisioning, with one set of
 * rules. A violation is a [BadRequestException] with a message the admin can act on.
 *
 * Worktrees are placed at `<worktreesRoot>/<environmentId>` ([worktreeOf]). The default worktrees root
 * is `<parent of the Git root>/<Git root folder name>-worktrees`, which depends on the Git root
 * only: two namespaces sharing a clone share a worktrees root, and the case id keeps them apart.
 *
 * @property gitRoot absolute, normalized, with a parent directory.
 * @property worktreesRoot absolute, normalized, never inside [gitRoot]: a worktree nested in the
 *   working tree of the main clone would show up as untracked content of that clone.
 * @property configPathInRepository the namespace's config path relative to [gitRoot], `""` when
 *   they are the same directory, null when the namespace has no config path. Where the namespace's
 *   configuration lives inside any worktree of the repository.
 */
data class GitWorkspaceLocations(
    val gitRoot: Path,
    val worktreesRoot: Path,
    val configPathInRepository: String?,
) {
    /** The directory of the worktree of the work environment [environmentId]. */
    fun worktreeOf(environmentId: UUID): Path = worktreesRoot.resolve(environmentId.toString())

    companion object {
        /** Suffix of the default worktrees folder, appended to the name of the Git root folder. */
        const val DEFAULT_WORKTREES_SUFFIX: String = "-worktrees"

        /**
         * Resolves the expressions against the namespace's config path.
         *
         * @param gitRootPath expression of the Git root of the main clone.
         * @param worktreesPath expression of the worktrees root, null for the default.
         * @param namespaceConfigPath the namespace's `configPath`, null when it has none. Blank counts as none.
         * @throws BadRequestException when an expression cannot be resolved, or breaks a rule:
         *   the token without a config path, a relative result, a Git root without a parent, a config
         *   path outside the Git root, a worktrees root inside it.
         */
        fun resolve(
            gitRootPath: String,
            worktreesPath: String?,
            namespaceConfigPath: String?,
        ): GitWorkspaceLocations {
            val configPath = namespaceConfigPath?.takeIf { it.isNotBlank() }
            val gitRoot = expand(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH, gitRootPath, configPath)
            val gitRootParent =
                gitRoot.parent
                    ?: throw BadRequestException(
                        "'${GitRepositoryIntegration.PARAM_GIT_ROOT_PATH}' must not be the filesystem root: " +
                            "the worktrees folder is created next to the Git root, in its parent directory",
                    )
            val worktreesRoot =
                when (worktreesPath) {
                    null -> gitRootParent.resolve("${gitRoot.fileName}$DEFAULT_WORKTREES_SUFFIX")
                    else -> expand(GitRepositoryIntegration.PARAM_WORKTREES_PATH, worktreesPath, configPath)
                }
            if (worktreesRoot.startsWith(gitRoot)) {
                throw BadRequestException(
                    "The worktrees folder ($worktreesRoot) must not be inside the Git root ($gitRoot): " +
                        "worktrees nested in the main clone would appear as changes of that clone",
                )
            }
            return GitWorkspaceLocations(gitRoot, worktreesRoot, configPathInRepository(gitRoot, configPath))
        }

        /** Same as [resolve], null instead of an exception: what a screen shows when nothing is resolvable. */
        fun resolveOrNull(
            gitRootPath: String?,
            worktreesPath: String?,
            namespaceConfigPath: String?,
        ): GitWorkspaceLocations? =
            gitRootPath?.let {
                try {
                    resolve(it, worktreesPath, namespaceConfigPath)
                } catch (_: BadRequestException) {
                    null
                }
            }

        /**
         * Substitutes the token (plain textual replacement), then parses and normalizes, so `..` segments
         * are resolved here rather than left for whoever uses the path. The token is only meaningful at
         * the start of an expression: elsewhere it would splice an absolute path into the middle of one.
         */
        private fun expand(
            parameter: String,
            expression: String,
            namespaceConfigPath: String?,
        ): Path {
            val usesToken = expression.contains(NAMESPACE_CONFIG_PATH_TOKEN)
            when {
                usesToken && !expression.startsWith(NAMESPACE_CONFIG_PATH_TOKEN) -> {
                    throw BadRequestException("'$parameter' may only use $NAMESPACE_CONFIG_PATH_TOKEN at its start")
                }

                usesToken && namespaceConfigPath == null -> {
                    throw BadRequestException(
                        "'$parameter' uses $NAMESPACE_CONFIG_PATH_TOKEN but the namespace has no config path",
                    )
                }
            }
            val substituted =
                when (namespaceConfigPath) {
                    null -> expression
                    else -> expression.replace(NAMESPACE_CONFIG_PATH_TOKEN, namespaceConfigPath)
                }
            val path = parse(parameter, substituted).normalize()
            if (!path.isAbsolute) {
                throw BadRequestException("'$parameter' must resolve to an absolute path, got '$path'")
            }
            return path
        }

        private fun configPathInRepository(
            gitRoot: Path,
            namespaceConfigPath: String?,
        ): String? =
            namespaceConfigPath?.let {
                val configPath = parse("configPath", it).normalize()
                when {
                    !configPath.isAbsolute -> {
                        throw BadRequestException(
                            "The namespace config path '$configPath' is not absolute, so it cannot be placed in the Git root",
                        )
                    }

                    !configPath.startsWith(gitRoot) -> {
                        throw BadRequestException(
                            "The namespace config path '$configPath' must be inside the Git root '$gitRoot' (or be it)",
                        )
                    }

                    else -> {
                        gitRoot.relativize(configPath).toString()
                    }
                }
            }

        private fun parse(
            parameter: String,
            value: String,
        ): Path =
            try {
                Path.of(value)
            } catch (e: InvalidPathException) {
                throw BadRequestException("'$parameter' is not a valid path (${e.reason})")
            }
    }
}
