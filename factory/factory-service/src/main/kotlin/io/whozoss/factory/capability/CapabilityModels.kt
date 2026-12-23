package io.whozoss.factory.capability

import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import java.nio.file.Path

/**
 * Capability resolution of a declarative session step (W8.2).
 *
 * A step is resolved by `(kind, name)`:
 *  - `kind=agent` -> persona; the "launch an agent turn" capability is wired in
 *    W8.3 over HTTP AgentOS, so W8.2 returns [CapabilityOutcome.AgentDeferred];
 *  - `kind=code`  -> a verification declared in the *destination* repository
 *    (`factory/verification.json`), executed by `factory-verification-core`;
 *  - `kind=human` -> a human role; the checkpoint goes through
 *    `human_interactions`.
 */

/** Stable marker returned for an `agent` step whose transport is not wired yet. */
const val AGENT_NOT_IMPLEMENTED_YET = "NOT_IMPLEMENTED_YET"

/** A step to resolve plus the destination repository it runs against. */
data class CapabilityStepContext(
    val step: WorkflowStepDefinition,
    val repoRoot: Path,
)

/** Result of resolving (and, for `code`, executing) one step. */
sealed interface CapabilityOutcome {

    /** Factory prepared the work branch in the run's existing worktree. */
    data class BranchPrepared(
        val stepId: String,
        val branch: String,
        val startingHead: String,
        val environmentRoot: String,
        val rootIdentity: String,
        val baselineHash: String,
        val baselinePathCount: Int,
        val inheritedDirty: Boolean,
        val baselinePaths: List<String>,
        val previousBranch: String?,
        val mutationApplied: Boolean,
        val providerId: String,
        val environmentId: String,
        val environmentRevision: Int,
    ) : CapabilityOutcome

    /** A declared code verification ran; the verdict is `exitCode == 0` and not timed out. */
    data class CodeExecuted(
        val stepId: String,
        val verificationName: String,
        val command: String,
        val timeoutMs: Long,
        val exitCode: Int,
        val timedOut: Boolean,
        val durationMs: Long,
        val stdout: String,
        val stderr: String,
        /** Canonical execution root observed by Factory, never supplied by the worker/model. */
        val cwd: String? = null,
        /** Git HEAD observed immediately before execution, when the root is a Git worktree. */
        val observedHead: String? = null,
        /** Stable hash of the canonical root path for cross-log correlation. */
        val rootIdentity: String? = null,
        val observedHeadAfter: String? = null,
        val workspaceStable: Boolean = true,
    ) : CapabilityOutcome {
        val verdict: Boolean get() = exitCode == 0 && !timedOut && workspaceStable
    }

    /**
     * A code step could not be executed: undeclared in the whitelist
     * (`VERIFICATION_NOT_DECLARED`), or the target manifest is missing/invalid.
     * Nothing was spawned.
     */
    data class CodeRefused(
        val stepId: String,
        val verificationName: String?,
        val code: String,
        val message: String,
        val branch: String? = null,
        val previousBranch: String? = null,
        val mutationApplied: Boolean = false,
        val failureStage: String? = null,
        val providerId: String? = null,
        val environmentId: String? = null,
        val environmentRevision: Int? = null,
    ) : CapabilityOutcome

    /** The agent-turn capability is not implemented in W8.2 (see W8.3). */
    data class AgentDeferred(
        val stepId: String,
        val persona: String?,
        val code: String = AGENT_NOT_IMPLEMENTED_YET,
        val message: String = "Agent turn execution is scheduled for W8.3",
    ) : CapabilityOutcome

    /** An agent turn actually ran (only reachable once W8.3 wires the HTTP capability). */
    data class AgentCompleted(
        val stepId: String,
        val persona: String?,
        val status: String,
        val facts: Map<String, Any?> = emptyMap(),
    ) : CapabilityOutcome

    /**
     * An agent turn failed explicitly: AgentOS unreachable or misconfigured, a
     * timeout, a killed case or a case error. The verdict is a failure, never a
     * silent success.
     */
    data class AgentFailed(
        val stepId: String,
        val persona: String?,
        val code: String,
        val message: String,
        val facts: Map<String, Any?> = emptyMap(),
    ) : CapabilityOutcome

    /**
     * The worker proved (through the authoritative result channel) that the step
     * is BLOCKED for missing research. The proof (summary / findings / artifacts /
     * claims) is preserved, the dependants are NOT launched and the step is NEVER
     * converted into a terminal `FAIL`: the step either returns to an upstream step
     * via `outcomeTransitions.needsResearch.return`, or waits in `needs_research`
     * for governed human resumption (`resume_research`).
     */
    data class AgentNeedsResearch(
        val stepId: String,
        val persona: String?,
        val attemptId: String?,
        val resultId: String?,
        val summary: String,
        val findings: List<Any?> = emptyList(),
        val artifacts: List<Any?> = emptyList(),
        val claims: Map<String, Any?> = emptyMap(),
    ) : CapabilityOutcome

    /**
     * The attempt was stopped by the user (Stop): the interruption the sequencer observed carries the
     * `USER_CANCELLED` reason. The step is sealed `cancelled`, never failed, and the attempt keeps its
     * `USER_CANCELLED` failure code.
     */
    data class AgentCancelled(
        val stepId: String,
        val persona: String?,
        val attemptId: String,
    ) : CapabilityOutcome

    /** A human checkpoint is required for this step; the projection/instance opens it. */
    data class HumanCheckpointRequired(
        val stepId: String,
        val role: String?,
    ) : CapabilityOutcome

    /**
     * The step waits for an external condition (CI checks still running, ...). NON-terminal: the step is parked in
     * `waiting_external` and polled again later; it is neither a success nor a failure.
     */
    data class ExternalPending(
        val stepId: String,
        /** `ci-checks` or `agent`. */
        val source: String,
        val reason: String,
        val summary: String,
        val retryAfterSeconds: Int? = null,
        val facts: Map<String, Any?> = emptyMap(),
        /**
         * Machine-readable wait category read by the cockpit: `ci_running`, `approval_required`, `github_computing`,
         * `github_unavailable`. Null when the wait has no category (the cockpit then shows the raw reason).
         */
        val category: String? = null,
    ) : CapabilityOutcome

    /**
     * The deterministic CI-check capability reached a verdict on the checks of the pull request head:
     * [passed] is the verdict, [failedChecks] carry bounded, redacted failure details when it is red.
     */
    data class CiChecksCompleted(
        val stepId: String,
        val passed: Boolean,
        val prNumber: Int,
        val prUrl: String,
        val headSha: String,
        val branch: String,
        val checks: List<Map<String, Any?>>,
        val failedChecks: List<Map<String, Any?>>,
        /**
         * Set (with `passed=false`) when the pull request has a confirmed merge conflict with its base branch:
         * repository, PR, branches and observed SHAs the architect needs to merge the base into the PR branch.
         */
        val conflict: Map<String, Any?>? = null,
        /** Observed `mergeable`, `mergeableState` and `reviewDecision`, when read; recorded as diagnosis. */
        val pullRequestState: Map<String, Any?> = emptyMap(),
    ) : CapabilityOutcome

    /**
     * An agent turn ended with an accepted `IN_PROGRESS` result: the external condition the step waits for is
     * still pending. Non-terminal for the step, never a failure; the attempt is closed as indeterminate.
     */
    data class AgentInProgress(
        val stepId: String,
        val persona: String?,
        val attemptId: String?,
        val resultId: String?,
        val summary: String,
        val retryAfterSeconds: Int? = null,
    ) : CapabilityOutcome
}
