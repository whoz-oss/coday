package io.whozoss.factory.worktree

import java.nio.file.Files
import java.nio.file.Path

/**
 * Resolves mounted paths by real path and absent absolute AgentOS paths lexically.
 *
 * `toRealPath` makes local aliases and symbolic links converge; remote lexical
 * aliases do not converge. Equivalent bind mounts and path replacement (TOCTOU)
 * are not detected.
 */
class LocalWorktreeResourceIdentityResolver {
    fun resolve(path: Path): String {
        if (!Files.exists(path)) {
            require(path.isAbsolute) { "Worktree path must be absolute: $path" }
            return "$PREFIX${path.toAbsolutePath().normalize()}"
        }
        require(Files.isDirectory(path)) { "Worktree path is not a directory: $path" }
        val canonical = try {
            path.toRealPath()
        } catch (error: Exception) {
            throw IllegalArgumentException("Worktree path cannot be canonicalized: $path", error)
        }
        require(Files.isDirectory(canonical)) { "Canonical worktree path is not a directory: $canonical" }
        return "$PREFIX$canonical"
    }

    /** Whether the worktree is mounted on this Factory filesystem. */
    fun isMounted(path: Path): Boolean = Files.isDirectory(path)

    companion object {
        const val PREFIX = "local-worktree:"
    }
}
