package io.whozoss.factory.workflow.domain

import java.time.Instant

/**
 * Domain + persistence models of the workflow aggregate (A6).
 *
 * Vocabulary mirrors the Node sources
 * (`factory/src/domain/workflow/` and
 * `factory/src/adapters/persistence/sql/sql-workflow-*`):
 * `schemaVersion` values, statuses, evidence and interaction shapes are kept
 * byte-for-byte where they cross the wire.
 */

const val WORKFLOW_DEFINITION_SCHEMA_VERSION = "1"
const val WORKFLOW_GOVERNANCE_MODE = "governed"

/** Responsibility identifies the executor, never the produced artifact. */
enum class ResponsibilityKind(val wire: String) {
    HUMAN("human"),
    AGENT("agent"),
    CODE("code"),
    ;

    companion object {
        fun fromWire(value: String?): ResponsibilityKind? = entries.firstOrNull { it.wire == value }
    }
}

/** The allowed lifecycle statuses of a step / projection / instance. */
object WorkflowStatuses {
    const val PENDING = "pending"
    const val READY = "ready"
    const val RUNNING = "running"
    const val WAITING_HUMAN = "waiting_human"
    const val BLOCKED = "blocked"
    const val COMPLETED = "completed"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"
    /** Inactive, never executed; not a successful capability result. */
    const val SKIPPED = "skipped"

    /**
     * A step whose authoritative result was `NEEDS_RESEARCH`. The step is BLOCKED (its dependants are not
     * launched) but the status is NOT terminal and NEVER sealed as [FAILED]. Factory spawns no undeclared agent:
     * the proof is preserved, then either the definition's `outcomeTransitions.needsResearch.return` replays an
     * upstream region, or the step waits for the governed human `resume_research`.
     */
    const val NEEDS_RESEARCH = "needs_research"

    /**
     * The step waits for an external condition (for example the CI checks of a pull request)
     * and is re-polled by Factory through a delayed outbox continuation. Non-terminal: never
     * sealed, never counted as a failure, and it does not hold a worker slot while it waits.
     */
    const val WAITING_EXTERNAL = "waiting_external"

    val ALL: Set<String> =
        setOf(
            PENDING, READY, RUNNING, WAITING_HUMAN, BLOCKED, COMPLETED, FAILED, CANCELLED, NEEDS_RESEARCH, SKIPPED,
            WAITING_EXTERNAL,
        )

    /** Node `WORKFLOW_TRANSITIONS` state machine. */
    val TRANSITIONS: Map<String, Set<String>> = mapOf(
        PENDING to setOf(READY),
        READY to setOf(RUNNING, BLOCKED, FAILED, CANCELLED),
        RUNNING to setOf(WAITING_HUMAN, BLOCKED, COMPLETED, FAILED, CANCELLED, NEEDS_RESEARCH, WAITING_EXTERNAL),
        WAITING_HUMAN to setOf(RUNNING, BLOCKED, FAILED, CANCELLED),
        WAITING_EXTERNAL to setOf(RUNNING, FAILED, CANCELLED),
        BLOCKED to setOf(READY, RUNNING, FAILED, CANCELLED),
        NEEDS_RESEARCH to setOf(READY, RUNNING, FAILED, CANCELLED),
        COMPLETED to emptySet(),
        FAILED to emptySet(),
        CANCELLED to emptySet(),
        SKIPPED to emptySet(),
    )

    /**
     * Terminal run statuses of a workflow instance (Phase 10): once a
     * governed instance reaches one of them it is SEALED — final and
     * immutable. Reopening is strictly forbidden ([TRANSITIONS] gives them an
     * empty outgoing set, and the service layer rejects any further mutation
     * with `WORKFLOW_SEALED`); resuming or re-running the requirement happens
     * via a NEW workflow linked to the sealed predecessor (see
     * `linkedWorkflowRelations` in `WorkflowInstance.kt`).
     *
     * One governed exception exists: a human-triggered retry of a FAILED agent step may reopen a run whose
     * status is `failed` (never `completed` or `cancelled`). It is a dedicated command (fenced on the instance
     * revision, idempotent, audited), not a transition: [TRANSITIONS] of `failed` stays empty.
     */
    val TERMINAL: Set<String> = setOf(COMPLETED, FAILED, CANCELLED)

    /** Whether a status is a valid wire status. */
    fun isKnown(value: String?): Boolean = value != null && value in ALL

    /** Whether [status] is a terminal (sealed) run status of a workflow instance. */
    fun isTerminal(status: String?): Boolean = status != null && status in TERMINAL
}

/**
 * Responsibility of a workflow step (`kind` + optional display `name`).
 *
 * [model] is an optional AgentOS model override, meaningful on `agent` steps only. It is serialized only when
 * declared, so a definition without it keeps its historical canonical hash.
 *
 * [delegation] says whether the agent of the step case may delegate to its sub-agents, meaningful on `agent` steps
 * only. It defaults to `false` (Factory follows the events of its own cases only, a delegated sub-case would be out
 * of its sight) and is serialized only when `true`, so `false` and absent are the same definition with the same
 * canonical hash.
 *
 * **Beta.** The activity of a delegated sub-case does not reach the SSE stream of the step case (AgentOS only counts
 * it in memory, `CaseRuntime.recordActivity`), so it does not renew the inactivity budget of the attempt: a delegation
 * that stays silent in the step case longer than that budget can be escalated and stopped. Lifting the beta needs that
 * activity to be observable by Factory.
 */
data class WorkflowStepResponsibility(
    val kind: ResponsibilityKind,
    val name: String? = null,
    val model: String? = null,
    val delegation: Boolean = false,
) {
    fun toJson(): Map<String, Any?> = buildMap {
        put("kind", kind.wire)
        if (name != null) put("name", name)
        if (model != null) put("model", model)
        if (delegation) put("delegation", true)
    }

    companion object {
        /** Reads trusted, already validated persisted data. */
        fun fromJson(raw: Map<*, *>?): WorkflowStepResponsibility? = raw?.let {
            WorkflowStepResponsibility(
                ResponsibilityKind.fromWire(it["kind"] as? String) ?: ResponsibilityKind.AGENT,
                it["name"] as? String,
                it["model"] as? String,
                it["delegation"] == true,
            )
        }
    }
}

/** One step of a workflow definition. */
data class WorkflowStepDefinition(
    val id: String,
    val name: String,
    val responsibility: WorkflowStepResponsibility,
    val dependsOn: List<String>,
    val contract: WorkflowStepContract? = null,
    val decision: WorkflowDecision? = null,
    /** Decision step whose branches converge here. Ordinary dependencies remain AND. */
    val join: String? = null,
    val outcomeTransitions: OutcomeTransitions? = null,
    /** Optional rules of the Approve / Reject buttons of a `human` step. Absent keeps the historical behaviour. */
    val checkpoint: CheckpointSettings? = null,
) {
    companion object {
        /** Rebuilds a step from an already validated projection. */
        fun fromProjection(raw: Map<*, *>): WorkflowStepDefinition? {
            val id = raw["id"] as? String ?: return null
            return WorkflowStepDefinition(
                id = id,
                name = raw["name"] as? String ?: id,
                responsibility = WorkflowStepResponsibility.fromJson(raw["responsibility"] as? Map<*, *>)
                    ?: WorkflowStepResponsibility(ResponsibilityKind.AGENT),
                dependsOn = (raw["dependsOn"] as? List<*>)?.filterIsInstance<String>().orEmpty(),
                contract = WorkflowStepContract.fromJson(raw),
                decision = WorkflowDecision.parse(raw["decision"]),
                join = raw["join"] as? String,
                outcomeTransitions = OutcomeTransitions.parse(raw["outcomeTransitions"]),
                checkpoint = CheckpointSettings.parse(raw["checkpoint"]),
            )
        }
    }
}

/** Whether a checkpoint button asks for a reviewer comment. */
enum class CheckpointComment(val wire: String) {
    NONE("none"),
    OPTIONAL("optional"),
    REQUIRED("required"),
    ;

    companion object {
        fun fromWire(value: Any?): CheckpointComment? = entries.firstOrNull { it.wire == value }
    }
}

/** Declared settings of one checkpoint button. A missing field takes its default when the gate opens. */
data class CheckpointButton(
    val label: String? = null,
    val comment: CheckpointComment? = null,
) {
    fun toJson(): Map<String, Any?> = buildMap {
        label?.let { put("label", it) }
        comment?.let { put("comment", it.wire) }
    }
}

/** A checkpoint button once its defaults are applied: what the gate really shows and enforces. */
data class ResolvedCheckpointAction(val id: String, val label: String, val comment: CheckpointComment) {
    fun toJson(): Map<String, Any?> = linkedMapOf("id" to id, "label" to label, "comment" to comment.wire)
}

/**
 * Optional `checkpoint` setting of a `human` step: the label and the comment rule of each button.
 * Only the declared parts are serialized, so a definition without it keeps its historical canonical hash.
 */
data class CheckpointSettings(
    val approve: CheckpointButton? = null,
    val reject: CheckpointButton? = null,
) {
    fun toJson(): Map<String, Any?> = buildMap {
        approve?.let { put("approve", it.toJson()) }
        reject?.let { put("reject", it.toJson()) }
    }

    /** The two buttons with their defaults applied, in display order (Approve, then Reject). */
    fun resolve(): List<ResolvedCheckpointAction> = resolveCheckpoint(this)

    companion object {
        const val APPROVE = "approve"
        const val REJECT = "reject"
        const val MAX_LABEL_LENGTH = 64
        const val DEFAULT_APPROVE_LABEL = "Approve"
        const val DEFAULT_REJECT_LABEL = "Reject"

        /** Strict parser shared by definition ingestion and trusted projection reconstruction. */
        fun parse(value: Any?): CheckpointSettings? {
            val raw = value as? Map<*, *> ?: return null
            if (raw.keys.any { it != APPROVE && it != REJECT }) return null
            fun button(key: String): Pair<Boolean, CheckpointButton?> {
                if (!raw.containsKey(key)) return true to null
                val item = raw[key] as? Map<*, *> ?: return false to null
                if (item.keys.any { it != "label" && it != "comment" }) return false to null
                val label = if (item.containsKey("label")) {
                    (item["label"] as? String)?.takeIf { it.isNotBlank() && it.length <= MAX_LABEL_LENGTH } ?: return false to null
                } else null
                val comment = if (item.containsKey("comment")) CheckpointComment.fromWire(item["comment"]) ?: return false to null else null
                return true to CheckpointButton(label, comment)
            }
            val (approveValid, approve) = button(APPROVE)
            val (rejectValid, reject) = button(REJECT)
            return if (approveValid && rejectValid) CheckpointSettings(approve, reject) else null
        }
    }
}

/** The two checkpoint buttons of [settings] (or of no settings at all) with their defaults applied. */
fun resolveCheckpoint(settings: CheckpointSettings?): List<ResolvedCheckpointAction> = listOf(
    ResolvedCheckpointAction(
        CheckpointSettings.APPROVE,
        settings?.approve?.label ?: CheckpointSettings.DEFAULT_APPROVE_LABEL,
        settings?.approve?.comment ?: CheckpointComment.OPTIONAL,
    ),
    ResolvedCheckpointAction(
        CheckpointSettings.REJECT,
        settings?.reject?.label ?: CheckpointSettings.DEFAULT_REJECT_LABEL,
        settings?.reject?.comment ?: CheckpointComment.OPTIONAL,
    ),
)

/** Ordered prose obligations, not machine-verified predicates or orchestration commands. */
data class WorkflowStepContract(
    val entry: List<String>,
    val mission: String,
    val exit: List<String>,
) {
    fun toJson(): Map<String, Any?> = linkedMapOf("entry" to entry, "mission" to mission, "exit" to exit)

    companion object {
        /** Reads already validated definitions/projections; absence denotes legacy behavior. */
        fun fromJson(step: Map<*, *>): WorkflowStepContract? {
            val mission = step["mission"] as? String ?: return null
            return WorkflowStepContract(
                (step["entry"] as? List<*>)?.filterIsInstance<String>().orEmpty(),
                mission,
                (step["exit"] as? List<*>)?.filterIsInstance<String>().orEmpty(),
            )
        }
    }
}

/** The resolved identity of a workflow definition used to hash a start command. */
data class WorkflowDefinitionInput(
    val workflowType: String,
    val version: String,
    val definitionHash: String,
    val steps: List<WorkflowStepDefinition>,
    /** Optional execution-plugin selection of the definition (Factory Forge). */
    val executionPolicy: WorkflowExecutionPolicy? = null,
) {
    /** The optional execution block as a normalized definition fragment. */
    val execution: Map<String, Any?>?
        get() = executionPolicy?.let { mapOf("plugin" to it.plugin) }
}

/**
 * Optional execution-plugin selection declared by a workflow definition
 * (`execution: { "plugin": "<id>" }`). The `plugin` id is the logical id exposed
 * by a `FactoryWorkflowExecutionPolicy` PF4J extension, resolved by the host at
 * start time before any external effect.
 */
data class WorkflowExecutionPolicy(val plugin: String) {
    /** The normalized definition/projection fragment (`{ "plugin": "<id>" }`). */
    fun toJson(): Map<String, Any?> = mapOf("plugin" to plugin)
}

/** Extracts the optional execution policy from a normalized definition map. */
fun executionPolicyOf(definition: Map<String, Any?>): WorkflowExecutionPolicy? {
    val execution = definition["execution"] as? Map<*, *> ?: return null
    val plugin = execution["plugin"] as? String ?: return null
    return WorkflowExecutionPolicy(plugin)
}

/**
 * Lifecycle status of a registered workflow definition. A definition is `ACTIVE` by default; deleting it archives it
 * (`DEPRECATED`): it stays readable by type/version for historical runs but can no longer start a new run.
 */
object WorkflowDefinitionStatuses {
    const val ACTIVE = "ACTIVE"
    const val DEPRECATED = "DEPRECATED"
}

/** A validated workflow definition aggregate as persisted. */
data class WorkflowDefinitionRecord(
    val workflowType: String,
    val version: String,
    val definitionHash: String,
    val definition: Map<String, Any?>,
    val schemaVersion: String = WORKFLOW_DEFINITION_SCHEMA_VERSION,
    /** Optional execution-plugin selection of the definition (Factory Forge). */
    val executionPolicy: WorkflowExecutionPolicy? = null,
    /** Lifecycle status; defaults to [WorkflowDefinitionStatuses.ACTIVE]. Not part of the definition hash. */
    val status: String = WorkflowDefinitionStatuses.ACTIVE,
    /** When the definition was archived, if it is. */
    val deprecatedAt: Instant? = null,
) {
    /** The optional execution block as a normalized definition fragment. */
    val execution: Map<String, Any?>?
        get() = executionPolicy?.let { mapOf("plugin" to it.plugin) }
}

/** Trusted attribution captured by Factory for the engineer's launch request. */
data class ControllerRequestInput(
    val text: String,
    val namespaceId: String,
    val observedAt: String,
    val actorId: String,
    val source: String,
) {
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "text" to text,
        "observedAt" to observedAt,
        "actorId" to actorId,
        "source" to source,
        "namespaceId" to namespaceId,
    )
}

/** `POST /workflows/{id}/start` command. */
data class WorkflowStartCommand(
    val workflowId: String,
    val workflowType: String,
    val title: String,
    val relations: Map<String, Any?>? = null,
    /** Optional Jira/issue ticket carried through the session (brief, branch naming, relations). */
    val ticket: String? = null,
    val controllerRequest: ControllerRequestInput? = null,
    /**
     * Amendment sequence this run's context is frozen against (Lot D schema
     * field). Carried through the start command for completeness; the amendment
     * resolution logic belongs to Lot E and is intentionally absent.
     */
    val expectedAmendmentSeq: Long? = null,
    /** Explicit registry selection. Both fields are required together; never resolve latest. */
    val definitionVersion: String? = null,
    val definitionHash: String? = null,
    /** Null denotes a workflow created before explicit title tracking. */
    val caseTitleExplicit: Boolean? = null,
    /**
     * Raw create-run parameters. `WorkflowService.start` validates them against the pinned definition and replaces
     * them by the normalized values WITHOUT `ticket` (carried by [ticket]) before hashing and persistence.
     * `null` = caller without declared-input validation (compatibility start, parent Run fragments).
     */
    val launchInputs: Map<String, Any?>? = null,
    /** `{ sourceWorkflowId, requestHash }` of a relaunch; null for every other start. */
    val relaunchOrigin: Map<String, Any?>? = null,
)

/** The trusted controlling runtime of a governed workflow. */
data class ControllerExecutionInput(
    val runtimeId: String,
    val kind: String,
    val agentId: String,
    val caseId: String? = null,
    val actorId: String? = null,
    val threadId: String? = null,
    val observedAt: String? = null,
    /** Namespace attribution of the trusted execution; never serialized into `controllerExecution`. */
    val namespaceId: String? = null,
) {
    fun toJson(): Map<String, Any?> = buildMap {
        put("runtimeId", runtimeId)
        put("kind", kind)
        put("agentId", agentId)
        if (caseId != null) put("caseId", caseId)
        if (actorId != null) put("actorId", actorId)
        if (threadId != null) put("threadId", threadId)
        if (observedAt != null) put("observedAt", observedAt)
    }
}

/** Execution attribution of a trusted Factory control-plane call. */
data class WorkflowExecution(
    val kind: String,
    val runtimeId: String,
    val agentId: String? = null,
    val actorId: String? = null,
    val caseId: String? = null,
    val threadId: String? = null,
    val namespaceId: String? = null,
)

/** The persisted governed instance + its projection. */
data class WorkflowInstanceRecord(
    val namespaceId: String,
    val workflowId: String,
    val revision: Int,
    val status: String,
    val creationCommandHash: String?,
    val instance: Map<String, Any?>,
    val projection: Map<String, Any?>,
    /**
     * Root case id of the durable case family of this execution run (Lot B).
     * Reserved atomically once, before any remote agent call, and shared by
     * every durable attempt of the run. `null` on legacy instances that predate
     * the case family — a legacy run is never converted (strict compatibility).
     */
    val rootCaseId: String? = null,
    /**
     * Authoritative plan-amendment counter of the run (Lot E). Distinct from
     * `expectedEnvironmentRevision`: it counts accepted plan-change amendments
     * and is incremented atomically on the workflow instance. A result
     * submission declaring `expected_amendment_seq` is compare-and-set against
     * this value; a stale submission is rejected. Defaults to `0` for
     * instances that never accepted an amendment.
     */
    val amendmentSeq: Long = 0L,
    /**
     * External identity (the `X-External-User-Id` AgentOS resolves) of the authenticated user who created
     * the run. Set exactly once, at creation, from the authenticated identity of the HTTP boundary — never
     * from a request body, and never from `controllerExecution.actorId` (which a legacy `/start` caller
     * supplies). Every later Factory → AgentOS call made on behalf of the run (pre-check, case creation,
     * turns, events) acts as this owner, whoever triggers the continuation (worker result, human reply,
     * outbox drain), so the permissions the run was authorised with stay stable.
     *
     * `null` on runs created before ownership was recorded: it is NEVER inferred or adopted for them.
     */
    val ownerExternalUserId: String? = null,
)

/**
 * The identity the run acts as on AgentOS: its recorded owner, else the authenticated actor of its
 * controller request (persisted at start by every run, including the ones created before
 * [WorkflowInstanceRecord.ownerExternalUserId] existed). `null` when neither was recorded.
 */
fun WorkflowInstanceRecord.runOwner(): String? =
    ownerExternalUserId?.takeIf { it.isNotBlank() }
        ?: ((instance["controllerRequest"] as? Map<*, *>)?.get("actorId") as? String)?.takeIf { it.isNotBlank() }

/** The declarative WorkflowProjection v1/v2 store row. */
data class WorkflowProjectionRecord(
    val namespaceId: String,
    val workflowId: String,
    val schemaVersion: String,
    val revision: Int,
    val projectionHash: String,
    val status: String,
    val projection: Map<String, Any?>,
    val instance: Map<String, Any?>?,
    val governanceMode: String?,
    val definitionVersion: String?,
    val definitionHash: String?,
    val relations: Map<String, Any?>?,
    val controllerExecution: Map<String, Any?>?,
    val lifecycleState: String,
    /**
     * Audit timestamp: when the projection node was first written to Neo4j.
     * Preserved across all subsequent updates by [Neo4jWorkflowRepository.publishProjection].
     * Null when the projection was loaded via a path that does not propagate it
     * (e.g. older code paths before this field was added to the domain).
     */
    val createdAt: Instant? = null,
    /**
     * Human-chosen run name (rename). Kept apart from [projection] so a sequencer re-publication never wipes it and
     * the governed instance revision is never touched; when set it overrides `projection.title` in snapshots.
     */
    val displayTitle: String? = null,
)

/** A validated `POST /transitions` / `POST /code-transitions` request. */
data class WorkflowTransitionRequest(
    val requestId: String,
    val workflowId: String,
    val stepId: String,
    val expectedRevision: Int,
    val requestedStatus: String,
    val evidenceIds: List<String>,
    val idempotencyKey: String? = null,
)

/** An append-only evidence item (`workflow_evidence`). */
data class WorkflowEvidenceItem(
    val evidenceId: String,
    val namespaceId: String,
    val workflowId: String,
    val stepId: String?,
    val kind: String,
    val outcome: String?,
    val source: Map<String, Any?>?,
    val facts: Map<String, Any?>,
    val idempotencyKey: String?,
    val createdAt: String?,
)

/** A human interaction awaiting a decision (`human_interactions`). */
data class HumanInteractionRecord(
    val interactionId: String,
    val namespaceId: String,
    val workflowId: String,
    val stepId: String,
    val interactionType: String,
    val status: String,
    val revision: Int,
    val payload: Map<String, Any?>,
)

/** An append-only human interaction lifecycle event (`human_interaction_events`). */
data class HumanInteractionEventRecord(
    val eventId: String,
    val interactionId: String,
    val eventType: String,
    val actorId: String,
    val payload: Map<String, Any?>,
)

/**
 * Per-step execution state of a workflow instance (`workflow_step_states`, V3).
 *
 * The status vocabulary is [WorkflowStatuses] and the sequencer (W8.3) is the
 * only writer of the DAG lifecycle: `pending -> ready -> running -> completed |
 * failed | blocked | waiting_human`. `revision` is the optimistic-locking counter
 * and `payload` the verbatim JSONB trace of the step (facts of the last attempt).
 */
data class WorkflowStepStateRecord(
    val namespaceId: String,
    val workflowId: String,
    val stepId: String,
    val revision: Int,
    val status: String,
    val payload: Map<String, Any?> = emptyMap(),
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

/** A workflow code transition row (`workflow_code_transitions`). */
data class WorkflowCodeTransitionRecord(
    val codeTransitionId: String,
    val stepId: String,
    val outcome: String,
    val exitCode: Int?,
    val payload: Map<String, Any?>,
    val createdAt: String?,
)

/** Timing aggregates of one workflow. */
data class WorkflowTimingMetrics(
    val workflowId: String,
    val namespaceId: String,
    val activeMs: Long,
    val waitingHumanMs: Long,
    val blockedMs: Long,
    val attempts: Int,
    val startedAt: String?,
    val firstCompletedAt: String?,
    val lastCompletedAt: String?,
    val complete: Boolean,
    val incompleteReasons: List<String>,
)

/** Retry counters of one workflow. */
data class WorkflowRetriesMetrics(
    val workflowId: String,
    val namespaceId: String,
    val retries: Int,
    val blockedSteps: List<String>,
    val openRetryInteractions: Int,
)

/** Aggregated operational metrics for a workflow (self or descendants). */
data class WorkflowAggregatedMetrics(
    val namespaceId: String,
    val workflowId: String,
    val scope: String,
    val observedAt: String,
    val timing: WorkflowTimingMetrics,
    val retries: WorkflowRetriesMetrics,
    val evidenceCount: Int,
    val interactionCount: Int,
)
