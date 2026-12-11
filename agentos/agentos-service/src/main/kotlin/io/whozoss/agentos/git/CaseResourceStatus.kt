package io.whozoss.agentos.git

/**
 * Lifecycle of the workspace allocated to a case family.
 *
 * Deliberately separate from [io.whozoss.agentos.sdk.caseFlow.CaseStatus], which describes an
 * agent turn. A case can be idle while its workspace is still preparing, and a workspace can be
 * removed long after the conversation went quiet.
 *
 * Two paths remove a worktree: the deletion of the family ([DELETING], [REMOVED], final) and the release
 * of an inactive family whose work is on the remote ([RELEASING], [RELEASED]), which a later run or an
 * explicit restore undoes by going back to [REQUESTED].
 */
enum class CaseResourceStatus {
    /** Persisted with the case, not yet picked up by a provisioner. */
    REQUESTED,

    /** Worktree being created, setup possibly running. */
    PREPARING,

    /** Usable: the worktree exists and tools may run in it. */
    READY,

    /** The worktree is being removed to free disk space; the family stays active. No run may start. */
    RELEASING,

    /**
     * The worktree is gone but the family is active: it is recreated when a run needs it. Git metadata,
     * frozen settings and the last summary are kept.
     */
    RELEASED,

    /** Preparation failed; [CaseResourceBinding.failureReason] says why. Retryable. */
    FAILED,

    /** Cleanup in progress. No run may start. */
    DELETING,

    /** The worktree is gone. Git metadata is kept on the binding for history. */
    REMOVED,
    ;

    /** Whether tools may run against this workspace. */
    val isUsable: Boolean get() = this == READY

    /** Whether a run may be held waiting for this workspace to become usable. */
    val isPending: Boolean get() = this == REQUESTED || this == PREPARING

    /** Whether removal has started: the workspace accepts no new work. */
    val isRemovalStarted: Boolean get() = this == DELETING || this == REMOVED

    /** Whether the worktree was, or is being, released while the family stays active. */
    val isReleased: Boolean get() = this == RELEASING || this == RELEASED
}
