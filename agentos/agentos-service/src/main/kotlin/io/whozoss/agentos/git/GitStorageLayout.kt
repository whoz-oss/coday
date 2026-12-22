package io.whozoss.agentos.git

import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.core.GitLayout
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

/**
 * Internal bare repository of the namespace, beside its Exchange roots and never under them, so the
 * file APIs never expose it. The Exchange only knows its own roots; the Git layout belongs here.
 */
fun ExchangeStorageService.namespaceGitDirectory(namespaceId: UUID): Path =
    namespaceDirectory(namespaceId).resolve("repository.git")

/** Workspace-owned setup state, outside both browsable Exchange roots and the Git checkout. */
fun ExchangeStorageService.workspaceSupportDirectory(
    namespaceId: UUID,
    environmentId: UUID,
): Path = namespaceDirectory(namespaceId).resolve("workspace-support").resolve(environmentId.toString())

/** Git's administrative directory for the worktree of [environmentId], in this namespace repository. */
fun Path.worktreeRegistration(environmentId: UUID): Path = resolve(GitLayout.WORKTREES_DIR).resolve(environmentId.toString())

/**
 * Hidden folder of a worktrees root where a checkout interrupted before its workspace was ever ready is
 * set aside, as `<environmentId>-<millis>`. In the worktrees root so the move is a same-volume rename, and
 * dot-prefixed so it can never collide with an environment id, which names the worktrees.
 */
internal const val INTERRUPTED_CHECKOUTS_DIRECTORY = ".interrupted"

/** Where the checkouts set aside next to the worktree [worktree] (new layout) are kept. */
internal fun interruptedCheckoutsDirectory(worktree: Path): Path = worktree.parent.resolve(INTERRUPTED_CHECKOUTS_DIRECTORY)

/** Delete [path] and its content. Symbolic links are deleted themselves, never followed to their targets. */
internal fun deleteTreeWithoutFollowingLinks(path: Path) {
    if (Files.exists(path, NOFOLLOW_LINKS)) {
        Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}
