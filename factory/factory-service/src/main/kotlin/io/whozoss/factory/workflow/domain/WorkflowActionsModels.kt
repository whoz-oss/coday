package io.whozoss.factory.workflow.domain

/**
 * Read model of the *governed* workflow actions and blockers.
 *
 * The `GET /api/factory/workflows/{workflowId}/actions` endpoint is the single
 * authority a client (e.g. the Cockpit) may use to decide what a workflow
 * permits right now: it never recomputes the state machine. Every action is
 * derived purely from existing state (projection steps, open human
 * interactions, durable agent attempts, the real-cost aggregate) and is only
 * emitted when the current state allows it. Each action carries the
 * [AllowedActionDto.expectedRevision] a subsequent command must fence on.
 *
 * No execution secret ever crosses this boundary: the DTOs below are a bounded
 * projection of stable identity + lifecycle fields only.
 */

/** Stable `type` values of an [AllowedActionDto]. */
object WorkflowActionTypes {
    const val REPLY = "reply"
    const val RETRY = "retry"
    const val RETRY_IN_SUB_CASE = "retry_in_sub_case"
    const val RESUME_RESEARCH = "resume_research"
    const val CANCEL_ATTEMPT = "cancel_attempt"
    const val CONTINUE_AGENT = "continue_agent"
    const val CONTINUE_COST = "continue_cost"
    const val STOP_COST = "stop_cost"
    const val CONTINUE_CORRECTION = "continue_correction"
    const val STOP_CORRECTION = "stop_correction"
    const val RECHECK_CI = "recheck_ci"
}

/** Stable `code` values of a [WorkflowBlockerDto]. */
object WorkflowBlockerCodes {
    const val WAITING_HUMAN_INTERACTION = "WAITING_HUMAN_INTERACTION"

    /**
     * A human decision on a checkpoint is recorded and its gate is closed, but the run has not applied it yet
     * (the step is still `waiting_human`). Read-only: it carries the [BlockerDecisionDto].
     */
    const val PROCESSING_HUMAN_DECISION = "PROCESSING_HUMAN_DECISION"
    const val STEP_BLOCKED = "STEP_BLOCKED"
    const val ATTEMPT_FAILED = "ATTEMPT_FAILED"
    const val REAL_COST_PAUSED = "REAL_COST_PAUSED"
    const val VERIFICATION_FAILED = "VERIFICATION_FAILED"
    const val UNKNOWN_RUNTIME = "UNKNOWN_RUNTIME"
    const val NEEDS_RESEARCH = "NEEDS_RESEARCH"

    /** A user Stop sealed the run, but AgentOS has not been proven to have killed the agents. */
    const val AGENT_KILL_UNCONFIRMED = "AGENT_KILL_UNCONFIRMED"

    /** The read-only workspace pre-check refused the run; `details` carries the pre-check code. */
    const val WORKSPACE_PRECHECK_FAILED = "WORKSPACE_PRECHECK_FAILED"
}

/**
 * One action the caller is authorized to execute from the current state.
 *
 * The target identity fields are nullable and only populated when applicable
 * to [type]:
 *  * `reply` -> [interactionId] (+ [stepId], [questionEventId] when projected),
 *  * `retry` -> [stepId],
 *  * `continue_correction` / `stop_correction` / `recheck_ci` -> [interactionId], [stepId] and instance revision,
 *  * `continue_agent` -> [stepId], [attemptId], [caseId], [pauseEventId], with the attempt revision,
 *  * `cancel_attempt` -> [attemptId] (+ [stepId], [caseId]),
 *  * `continue_cost` / `stop_cost` -> [caseId].
 *
 * [expectedRevision] is the revision the executing command must carry: the
 * interaction revision for `reply`, the attempt revision for `cancel_attempt`
 * and the current workflow revision for the workflow-fenced commands.
 */
data class AllowedActionDto(
    val type: String,
    val interactionId: String? = null,
    val stepId: String? = null,
    val attemptId: String? = null,
    val caseId: String? = null,
    val questionEventId: String? = null,
    val expectedRevision: Int,
    val label: String? = null,
    /**
     * Id of the agent pause a `continue_agent` action continues (the `AgentFinishedEvent` that hit the iteration
     * limit). The continuation command is fenced on it. Null for every other action type.
     */
    val pauseEventId: String? = null,
    /** `agent` or `code` for `retry` and `retry_in_sub_case`, null otherwise. */
    val stepKind: String? = null,
)

/**
 * One active blocker that prevents a workflow from progressing unattended.
 *
 * [code] is a stable machine code (see [WorkflowBlockerCodes]); [stepId] points
 * at the target step when the blocker is step-scoped.
 */
data class WorkflowBlockerDto(
    val code: String,
    val stepId: String? = null,
    val message: String,
    /** Optional machine detail of the blocker (e.g. the workspace pre-check code); null when not applicable. */
    val details: String? = null,
    /** The recorded human decision of a `PROCESSING_HUMAN_DECISION` blocker; null for every other blocker. */
    val decision: BlockerDecisionDto? = null,
)

/** A human checkpoint decision that is recorded and being applied. */
data class BlockerDecisionDto(
    /** `approve` or `reject`. */
    val actionId: String,
    val actorId: String? = null,
    /** ISO-8601 instant of the decision; null for a decision recorded before this field existed. */
    val decidedAt: String? = null,
    /** The step the work is sent back to, only for a reject whose step declares `fail.return`. */
    val targetStepId: String? = null,
)

/** Enveloped payload of the authoritative actions/blockers read. */
data class WorkflowActionsResponseDto(
    val allowedActions: List<AllowedActionDto>,
    val blockers: List<WorkflowBlockerDto>,
)

/**
 * Optional command body of the cost-control pass-through endpoints.
 *
 * Identity is NEVER read from it: the authenticated user and the persisted
 * workflow state are authoritative. `expectedThreshold` and
 * `expectedRevision` are optional command preconditions relayed verbatim;
 * `caseId` is only honoured when it is one of the workflow's persisted case
 * ids.
 */
data class WorkflowCostControlRequestDto(
    val expectedThreshold: Double? = null,
    val caseId: String? = null,
    val namespaceId: String? = null,
    val expectedRevision: Int? = null,
)
