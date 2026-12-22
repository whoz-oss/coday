package io.whozoss.agentos.git

/**
 * Lifecycle of the work environment allocated to a case.
 *
 * Deliberately separate from [io.whozoss.agentos.sdk.caseFlow.CaseStatus], which describes an
 * agent turn. A case can be idle while its workspace is still preparing, and a workspace can be
 * removed long after the conversation went quiet.
 *
 * TODO(#2242): rename to `WorkEnvironmentStatus`. It is part of the `CaseWorkspaceView` that the API publishes, so the
 * rename belongs to step 4 with the API.
 */
enum class CaseResourceStatus {
    /** Persisted with the case, not yet picked up by a provisioner. */
    REQUESTED,

    /** Worktree being created, setup possibly running. */
    PREPARING,

    /** Usable: the worktree exists and tools may run in it. */
    READY,

    /** Preparation failed; [WorkEnvironment.failureReason] says why. Retryable. */
    FAILED,

    /** Cleanup in progress. No run may start. */
    DELETING,

    /** The worktree is gone. Git metadata is kept on the environment for history. */
    REMOVED,
    ;

    /** Whether tools may run against this workspace. */
    val isUsable: Boolean get() = this == READY

    /** Whether a run may be held waiting for this workspace to become usable. */
    val isPending: Boolean get() = this == REQUESTED || this == PREPARING

    /** Whether removal has started: the workspace accepts no new work. */
    val isRemovalStarted: Boolean get() = this == DELETING || this == REMOVED
}
