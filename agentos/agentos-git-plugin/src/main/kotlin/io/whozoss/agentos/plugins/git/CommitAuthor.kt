package io.whozoss.agentos.plugins.git

/**
 * Who a workspace's commits are authored as.
 *
 * In a case Git workspace the author is the run initiator, resolved by the service from its own records
 * and injected into the context; it never depends on who runs the current step. Outside a workspace there
 * is no such record, so the author stays the user running the case.
 */
internal sealed interface CommitAuthor {
    /** A configured repository, outside a workspace: the author is the user running the case. */
    data object RunningUser : CommitAuthor

    /** A case Git workspace: the author is the run initiator, or null when the service could not resolve one. */
    data class Initiator(val identity: GitForgeAccess.Identity?) : CommitAuthor
}
