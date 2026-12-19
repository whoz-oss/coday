package io.whozoss.durable.factory

import java.time.Instant

/**
 * A read of Factory that failed, with what happened. [notFound]: Factory answered 404, which is ambiguous (the thing is gone, or the
 * workstream mapping of the namespace / the access of the caller is) and is therefore never taken for "gone" by the callers.
 */
class FactoryReadException(message: String, val notFound: Boolean = false) : IllegalStateException(message)

/** A bounded read: what was read, and whether Factory (or the bound) left some of it out. */
data class FactoryRead<T>(val items: List<T>, val truncated: Boolean = false)

/** A run-level human escalation. [openedAt] is Factory's own date (`activeEscalation.openedAt`), null when it does not parse. */
data class FactoryEscalation(val escalationId: String, val question: String, val openedAt: Instant?)

data class FactoryFragment(val fragmentId: String, val flowType: String, val status: String)

/** A parent Run: the aggregate that owns a chain of fragment workflows. */
data class FactoryRun(
    val runId: String,
    val runType: String,
    val title: String,
    val ticket: String?,
    val status: String,
    val escalation: FactoryEscalation?,
    val fragments: List<FactoryFragment>,
)

/**
 * A workstream of Factory's registry, as `GET /api/factory/workstreams` lists it: [namespaceId] is the AgentOS namespace it is mapped to (unique per
 * organization) and [status] its lifecycle (`active`, `paused`, `archived`); only an active one can be read through the workstream facade.
 */
data class FactoryWorkstream(val workstreamId: String, val name: String?, val status: String, val namespaceId: String?)

/** A workflow as the projection lists it. */
data class FactoryWorkflow(
    val workflowId: String,
    val workflowType: String?,
    val title: String?,
    val status: String,
)

/**
 * What Factory says about one workflow: [state] is `existing`, `removed`, `purged` or `absent`; [workflow] is only set when it exists.
 * Only `removed` / `purged` are definite: `absent` can also be a mapping or an access that changed, so it never closes anything.
 */
data class FactoryWorkflowRead(val state: String, val workflow: FactoryWorkflow?)

/** A durable attempt of a step. [waitingSince] is Factory's own date of the human wait (`waitingSince`). */
data class FactoryAttempt(
    val attemptId: String,
    val stepId: String,
    val attemptNumber: Int,
    val status: String,
    val failureCode: String?,
    val waitingSince: Instant?,
    // Timing, for the activity records (null when Factory does not give it).
    val agentName: String? = null,
    val startedAt: Instant? = null,
    val completedAt: Instant? = null,
    /** Closed RUNNING intervals only (Factory adds the open one only while it runs). */
    val activeDurationMs: Long? = null,
    /** Closed WAITING_HUMAN intervals only. */
    val waitingDurationMs: Long? = null,
    /** The AgentOS case the attempt's agent ran in (null when Factory does not give it). */
    val caseId: String? = null,
)

/**
 * The real cost of one workflow as Factory's `GET /api/factory/workflows/{id}/metrics` gives it under `realCost`. Every field may be null when
 * AgentOS could not be asked; [unknownCostCount] counts model calls without a price (the cost is then a lower bound).
 */
data class FactoryRunCost(
    val costUsd: Double?,
    val unknownCostCount: Long?,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cacheReadTokens: Long?,
)

/**
 * One open question a human has to answer. Factory gives no creation date for it: the date comes from the attempt of the same step
 * when there is one. [kind] is `agent-question` (a standard AgentOS question, [id] = its question event id) or `interaction` (a human
 * interaction, [id] = its interaction id).
 */
data class FactoryQuestion(val id: String, val kind: String, val stepId: String?, val attemptId: String?, val prompt: String?)

/** An active blocker of a workflow as Factory words it (`get_blockers`): a stable [code], the step and a human message. */
data class FactoryBlocker(val code: String, val stepId: String?, val message: String?)

/** One audited evidence fact of a workflow, reduced to what a diagnosis reads: its kind, step, outcome and a bounded rendering of its facts. */
data class FactoryEvidence(val kind: String, val stepId: String?, val outcome: String?, val facts: String?)

/**
 * The read-only surveillance surface of Factory, on the existing routes, with the configured Factory URL and credential only (no URL is
 * ever taken from a request, a run or a workflow). Every read is bounded; a failure throws [FactoryReadException], it is never an empty
 * success. Nothing here starts, retries, answers or cancels anything.
 */
interface FactorySupervision {
    /**
     * The parent Runs of the namespace. Factory has no pagination here and returns them all: at most [limit] are kept (the ones not
     * finished first) and [FactoryRead.truncated] says when others were left out.
     */
    fun listRuns(namespaceId: String, limit: Int): FactoryRead<FactoryRun>

    fun getRun(namespaceId: String, runId: String): FactoryRun

    /**
     * The workstreams of the organization of the configured Factory credential (`GET /api/factory/workstreams`: Factory lists the TENANT of the token,
     * it has no per-user view). Who may read which one is NOT known here: see [FactoryScopes], which is the only caller allowed to use it
     * to decide what a watch reads.
     */
    fun listWorkstreams(): FactoryRead<FactoryWorkstream>

    /** The workflows of the namespace, at most [limit] (Factory caps at 200, has no pagination, and says when it cut). */
    fun listWorkflows(namespaceId: String, limit: Int): FactoryRead<FactoryWorkflow>

    fun getWorkflow(namespaceId: String, workflowId: String): FactoryWorkflowRead

    fun attempts(namespaceId: String, workflowId: String): FactoryRead<FactoryAttempt>

    /** The open human interactions of a workflow (information only: they are answered in Factory). */
    fun openInteractions(namespaceId: String, workflowId: String): FactoryRead<FactoryQuestion>

    /** The AgentOS questions of a workflow that nobody answered yet. */
    fun agentQuestions(namespaceId: String, workflowId: String): FactoryRead<FactoryQuestion>

    /** The active blockers of a workflow (read by the failure analysis only). */
    fun blockers(namespaceId: String, workflowId: String): FactoryRead<FactoryBlocker>

    /** The audited evidence facts of a workflow (read by the failure analysis only; bounded, to be scrubbed by the caller). */
    fun evidence(namespaceId: String, workflowId: String): FactoryRead<FactoryEvidence>

    /** The real cost of one workflow (read only, for the activity records). The default refuses: a fake that never prices says so. */
    fun cost(namespaceId: String, workflowId: String): FactoryRunCost =
        throw FactoryReadException("The cost of a workflow cannot be read here")
}
