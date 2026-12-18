package io.whozoss.factory.workflow.domain

import io.whozoss.factory.error.FactoryException

/**
 * Machine-readable error codes of the workflow aggregate.
 *
 * Vocabulary mirrors the Node workflow domain and the SQL adapters
 * (`workflow-projection-store.mjs`, `workflow-instance-repository.ts`,
 * `workflow-evidence-store.mjs`, `workflow-human-interaction-store.mjs`) so a
 * client keeps the exact same error semantics across the Node and Kotlin
 * control planes.
 */
object WorkflowErrorCodes {
    const val INVALID_REQUEST = "INVALID_REQUEST"
    const val INVALID_EXECUTION = "INVALID_EXECUTION"
    const val INVALID_NAMESPACE_ID = "INVALID_NAMESPACE_ID"
    const val INVALID_WORKFLOW_ID = "INVALID_WORKFLOW_ID"
    const val INVALID_START_REQUEST = "INVALID_START_REQUEST"
    /** A source run's recorded inputs do not satisfy its pinned definition. */
    const val RELAUNCH_INPUTS_INCOMPATIBLE = "RELAUNCH_INPUTS_INCOMPATIBLE"
    const val INVALID_PROJECTION = "INVALID_PROJECTION"
    const val INVALID_TRANSITION_REQUEST = "INVALID_TRANSITION_REQUEST"
    const val UNTRUSTED_REQUEST_ID = "UNTRUSTED_REQUEST_ID"
    const val UNTRUSTED_WORKFLOW_INPUT = "UNTRUSTED_WORKFLOW_INPUT"
    const val WORKFLOW_ID_MISMATCH = "WORKFLOW_ID_MISMATCH"
    const val WORKFLOW_NOT_FOUND = "WORKFLOW_NOT_FOUND"
    const val WORKFLOW_REMOVED = "WORKFLOW_REMOVED"
    const val WORKFLOW_PURGED = "WORKFLOW_PURGED"
    const val WORKFLOW_ALREADY_EXISTS = "WORKFLOW_ALREADY_EXISTS"
    const val WORKFLOW_IDENTITY_CONFLICT = "WORKFLOW_IDENTITY_CONFLICT"
    const val WORKFLOW_DEFINITION_NOT_FOUND = "WORKFLOW_DEFINITION_NOT_FOUND"
    const val WORKFLOW_DEFINITION_INVALID = "WORKFLOW_DEFINITION_INVALID"
    const val WORKFLOW_DEFINITION_AMBIGUOUS = "WORKFLOW_DEFINITION_AMBIGUOUS"
    const val WORKFLOW_DEFINITION_MISMATCH = "WORKFLOW_DEFINITION_MISMATCH"

    /**
     * 409 — the same `workflowType@version` exists in the registry and in a repository file with different content
     * (different canonical hash). Neither source wins: the identity cannot be launched until one side is fixed
     * (published versions are immutable, so the fix is a new version). Falls in the `else` branch of
     * [workflowStatusCode].
     */
    const val WORKFLOW_DEFINITION_CONFLICT = "WORKFLOW_DEFINITION_CONFLICT"

    /**
     * 409 — the workflow definition is archived (`DEPRECATED`): it cannot start a new run and an archived
     * `type@version` is never reactivated by a re-registration. Existing runs that pin it are unaffected.
     */
    const val WORKFLOW_DEFINITION_DEPRECATED = "WORKFLOW_DEFINITION_DEPRECATED"

    /**
     * Catalog `blockedReason` only, never thrown: a repository file whose `type@version` is archived in the registry
     * with a different content. Archived versions are kept forever and never reactivated, so the file cannot be
     * launched; the fix is to publish it under a new version. A launch attempt is refused with
     * [WORKFLOW_DEFINITION_CONFLICT].
     */
    const val WORKFLOW_DEFINITION_VERSION_ARCHIVED = "WORKFLOW_DEFINITION_VERSION_ARCHIVED"

    /**
     * 409 — archiving a definition is refused because at least one non-terminal run (pending, ready, running,
     * waiting, blocked or needs_research) pins it. Finished, failed, cancelled and destroyed runs never block.
     */
    const val WORKFLOW_DEFINITION_IN_USE_BY_ACTIVE_RUN = "WORKFLOW_DEFINITION_IN_USE_BY_ACTIVE_RUN"

    /**
     * 400 — the workflow definition declares an execution plugin
     * (`execution.plugin`) that is absent from the PF4J plugin manager or not
     * started. The run is refused before any persistence or external effect.
     */
    const val WORKFLOW_EXECUTION_PLUGIN_NOT_FOUND = "WORKFLOW_EXECUTION_PLUGIN_NOT_FOUND"
    const val WORKFLOW_NOT_GOVERNED = "WORKFLOW_NOT_GOVERNED"
    const val DECLARATIVE_WORKFLOW = "DECLARATIVE_WORKFLOW"
    const val GOVERNED_WORKFLOW_REQUIRES_TRANSITION = "GOVERNED_WORKFLOW_REQUIRES_TRANSITION"
    const val REVISION_CONFLICT = "REVISION_CONFLICT"

    /**
     * 409 — Phase 10 terminal governance: the overall run status of the
     * governed instance is terminal (`completed` / `failed` / `cancelled`),
     * so the workflow is SEALED. Reopening or mutating a sealed workflow is
     * strictly forbidden; resuming the requirement requires a NEW workflow
     * linked to the sealed predecessor.
     */
    const val WORKFLOW_SEALED = "WORKFLOW_SEALED"
    const val INVALID_LIFECYCLE_TRANSITION = "INVALID_LIFECYCLE_TRANSITION"
    const val WORKFLOW_STORAGE_FAILURE = "WORKFLOW_STORAGE_FAILURE"
    const val EVIDENCE_STORAGE_FAILURE = "EVIDENCE_STORAGE_FAILURE"
    const val HUMAN_INTERACTION_FAILURE = "HUMAN_INTERACTION_FAILURE"
    const val FACTORY_ONLY_EVIDENCE = "FACTORY_ONLY_EVIDENCE"
    const val UNKNOWN_STEP = "UNKNOWN_STEP"
    const val INVALID_EVIDENCE = "INVALID_EVIDENCE"
    const val IDEMPOTENCY_KEY_COLLISION = "IDEMPOTENCY_KEY_COLLISION"
    const val INTERACTION_NOT_FOUND = "INTERACTION_NOT_FOUND"
    const val INTERACTION_STALE = "INTERACTION_STALE"
    const val INTERACTION_SCOPE_MISMATCH = "INTERACTION_SCOPE_MISMATCH"
    const val INVALID_INTERACTION = "INVALID_INTERACTION"
    const val INVALID_REPLY = "INVALID_REPLY"

    /** 400 — the pressed checkpoint button requires a reviewer comment and none was given. */
    const val COMMENT_REQUIRED = "COMMENT_REQUIRED"

    /** 400 — the pressed checkpoint button does not accept a reviewer comment. */
    const val COMMENT_NOT_ALLOWED = "COMMENT_NOT_ALLOWED"
    const val INVALID_RETRY_REQUEST = "INVALID_RETRY_REQUEST"

    /** 409: recovery is left to a human. `details.reason` says why; nothing was written. */
    const val SUB_CASE_RECOVERY_REFUSED = "SUB_CASE_RECOVERY_REFUSED"
    const val ACTION_NOT_ALLOWED = "ACTION_NOT_ALLOWED"

    /** 409 — another step of the correction scope is still active, so the region cannot be replayed. */
    const val CORRECTION_SCOPE_ACTIVE = "CORRECTION_SCOPE_ACTIVE"

    /** 409 — an agent attempt of the correction scope is still active, so the region cannot be replayed. */
    const val CORRECTION_ATTEMPT_ACTIVE = "CORRECTION_ATTEMPT_ACTIVE"

    /** 409 — a step state changed concurrently while the correction region was replayed; nothing was written. */
    const val CORRECTION_STEP_CONFLICT = "CORRECTION_STEP_CONFLICT"

    /** 409 — the evidence of the correction decision collided with an existing item. */
    const val CORRECTION_DECISION_COLLISION = "CORRECTION_DECISION_COLLISION"

    /** 403 — AgentOS refused the Stop caller's kill: the caller may not stop this run. Nothing was changed. */
    const val STOP_NOT_AUTHORIZED = "STOP_NOT_AUTHORIZED"

    /** 503 — AgentOS could not be reached to authorize a non-owner's Stop. Nothing was changed. */
    const val STOP_RUNTIME_UNAVAILABLE = "STOP_RUNTIME_UNAVAILABLE"
    const val UNAUTHENTICATED_ACTOR = "UNAUTHENTICATED_ACTOR"
    const val TRUST_CONTEXT_UNAVAILABLE = "TRUST_CONTEXT_UNAVAILABLE"
    const val ROUTE_NOT_FOUND = "ROUTE_NOT_FOUND"
    const val UNSUPPORTED_STATE = "UNSUPPORTED_STATE"
    const val METRICS_DATA_INCOMPLETE = "METRICS_DATA_INCOMPLETE"

    /**
     * 409 — the run has no recorded owner identity (it predates run ownership), so Factory cannot act on
     * AgentOS on its behalf. The owner is never guessed: the run has to be created again.
     */
    const val RUN_OWNER_UNKNOWN = "RUN_OWNER_UNKNOWN"

    /** 409 — the agent pause is no longer the active one (resumed, replaced, attempt not waiting, or not verifiable). */
    const val AGENT_CONTINUATION_STALE = "AGENT_CONTINUATION_STALE"

    /** 409 — the pause cannot be continued from Factory (a tool confirmation or a question). */
    const val AGENT_CONTINUATION_NOT_ALLOWED = "AGENT_CONTINUATION_NOT_ALLOWED"

    /** 503 — AgentOS could not be reached to verify or post the continuation. Nothing was saved. */
    const val AGENT_CONTINUATION_UNAVAILABLE = "AGENT_CONTINUATION_UNAVAILABLE"
    const val HUMAN_WAITS_UNAVAILABLE = "HUMAN_WAITS_UNAVAILABLE"

    /** 409 — the step has no durable attempt (same status as the answer route). */
    const val AGENT_ATTEMPT_NOT_FOUND = "AGENT_ATTEMPT_NOT_FOUND"

    /** 401 — the continuation needs an authenticated actor. */
    const val AGENT_ACTOR_REQUIRED = "AGENT_ACTOR_REQUIRED"

    /** 400 — the continuation message is invalid (longer than 2000 characters). */
    const val INVALID_AGENT_CONTINUATION = "INVALID_AGENT_CONTINUATION"
}

/**
 * Workflow failure carrying a stable machine code.
 *
 * Extends [FactoryException] so the canonical
 * `{ "error": { code, message, details } }` envelope is rendered by the shared
 * `FactoryExceptionHandler`, exactly like the Node workflow control plane.
 */
class WorkflowException(
    errorCode: String,
    message: String = errorCode,
    statusCode: Int = 409,
    details: Any? = null,
    cause: Throwable? = null,
) : FactoryException(statusCode, errorCode, message, details, cause)

/** Maps a machine code to the HTTP status the Node control plane returns. */
fun workflowStatusCode(code: String): Int = when (code) {
    WorkflowErrorCodes.INVALID_REQUEST,
    WorkflowErrorCodes.INVALID_EXECUTION,
    WorkflowErrorCodes.INVALID_NAMESPACE_ID,
    WorkflowErrorCodes.INVALID_WORKFLOW_ID,
    WorkflowErrorCodes.INVALID_START_REQUEST,
    WorkflowErrorCodes.WORKFLOW_EXECUTION_PLUGIN_NOT_FOUND,
    WorkflowErrorCodes.INVALID_PROJECTION,
    WorkflowErrorCodes.INVALID_TRANSITION_REQUEST,
    WorkflowErrorCodes.UNTRUSTED_REQUEST_ID,
    WorkflowErrorCodes.UNTRUSTED_WORKFLOW_INPUT,
    WorkflowErrorCodes.WORKFLOW_ID_MISMATCH,
    WorkflowErrorCodes.INVALID_LIFECYCLE_TRANSITION,
    WorkflowErrorCodes.UNKNOWN_STEP,
    WorkflowErrorCodes.INVALID_EVIDENCE,
    WorkflowErrorCodes.INVALID_INTERACTION,
    WorkflowErrorCodes.INVALID_REPLY,
    WorkflowErrorCodes.COMMENT_REQUIRED,
    WorkflowErrorCodes.COMMENT_NOT_ALLOWED,
    WorkflowErrorCodes.INVALID_RETRY_REQUEST,
    WorkflowErrorCodes.ACTION_NOT_ALLOWED,
    WorkflowErrorCodes.WORKFLOW_DEFINITION_INVALID,
    WorkflowDefinitionErrorCodes.INVALID_DEFINITION,
    WorkflowDefinitionErrorCodes.INVALID_SCHEMA_VERSION,
    WorkflowDefinitionErrorCodes.INVALID_VALUE,
    WorkflowDefinitionErrorCodes.DUPLICATE_STEP_ID,
    WorkflowDefinitionErrorCodes.MISSING_DEPENDENCY,
    WorkflowDefinitionErrorCodes.SELF_DEPENDENCY,
    WorkflowDefinitionErrorCodes.DEPENDENCY_CYCLE,
    WorkflowDefinitionErrorCodes.INVALID_RESPONSIBILITY,
    WorkflowErrorCodes.UNSUPPORTED_STATE,
    WorkflowErrorCodes.INVALID_AGENT_CONTINUATION,
    -> 400
    WorkflowErrorCodes.TRUST_CONTEXT_UNAVAILABLE,
    WorkflowErrorCodes.UNAUTHENTICATED_ACTOR,
    WorkflowErrorCodes.AGENT_ACTOR_REQUIRED,
    -> 401
    WorkflowErrorCodes.FACTORY_ONLY_EVIDENCE,
    WorkflowErrorCodes.STOP_NOT_AUTHORIZED,
    -> 403
    WorkflowErrorCodes.WORKFLOW_NOT_FOUND,
    WorkflowErrorCodes.WORKFLOW_DEFINITION_NOT_FOUND,
    WorkflowErrorCodes.INTERACTION_NOT_FOUND,
    WorkflowErrorCodes.ROUTE_NOT_FOUND,
    -> 404
    WorkflowErrorCodes.WORKFLOW_REMOVED,
    WorkflowErrorCodes.WORKFLOW_PURGED,
    -> 410
    WorkflowErrorCodes.METRICS_DATA_INCOMPLETE -> 422
    WorkflowErrorCodes.STOP_RUNTIME_UNAVAILABLE,
    WorkflowErrorCodes.AGENT_CONTINUATION_UNAVAILABLE,
    WorkflowErrorCodes.HUMAN_WAITS_UNAVAILABLE,
    -> 503
    // Explicit: a sealed (terminal-run) workflow rejects any further mutation
    // as a conflict, like every other optimistic-locking / state-machine code.
    WorkflowErrorCodes.WORKFLOW_SEALED,
    WorkflowErrorCodes.AGENT_CONTINUATION_STALE,
    WorkflowErrorCodes.AGENT_CONTINUATION_NOT_ALLOWED,
    WorkflowErrorCodes.AGENT_ATTEMPT_NOT_FOUND,
    -> 409
    else -> 409
}

/** Builds a [WorkflowException] for a machine code, choosing the Node HTTP status. */
fun workflowException(code: String, message: String = code, details: Any? = null): WorkflowException =
    WorkflowException(code, message, workflowStatusCode(code), details)

/** The run predates run ownership: its owner is never guessed, the run has to be created again. */
fun runOwnerUnknown(workflowId: String): WorkflowException = workflowException(
    WorkflowErrorCodes.RUN_OWNER_UNKNOWN,
    "Workflow '$workflowId' has no recorded owner identity (it was created before run ownership existed), " +
        "so Factory cannot act on AgentOS on its behalf. Create the run again from an authenticated session.",
    mapOf("workflowId" to workflowId, "remedy" to "Create the run again from an authenticated session."),
)
