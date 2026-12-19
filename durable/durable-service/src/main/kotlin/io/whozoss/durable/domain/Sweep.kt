package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.time.Instant

enum class SweepStatus { RUNNING, COMPLETED, STALLED, FAILED }

/** Who started the sweep: the scheduled AgentOS run (AGENT, an AgentLoop calling run_log_sweep, no LLM) or a manual run (MANUAL, cockpit / steering). Both close themselves. */
enum class SweepTrigger { AGENT, MANUAL }

/** The checkpointed phases of a sweep, in order. */
enum class SweepPhase { RECONCILE, GATHER, GATE, DEDUPE, RANK, TRIAGE, PLAN, ACT, NOTIFY }

enum class PhaseStatus { PENDING, RUNNING, DONE, FAILED }

@JsonIgnoreProperties(ignoreUnknown = true)
data class PhaseState(
    val phase: SweepPhase,
    val status: PhaseStatus = PhaseStatus.PENDING,
    val startedAt: Instant? = null,
    val endedAt: Instant? = null,
    val note: String? = null,
)

/** What coday-durable must do for one incident during this sweep (always done in code, no LLM). */
enum class ActionKind {
    CREATE_TICKET,
    START_WORKFLOW,

    /**
     * Moves the Jira ticket of the item to [RequiredAction.target] (a transition name or a target status name).
     * Always performed in code (never handed to the agent), see the Jira source.
     */
    TRANSITION_TICKET,

    /**
     * Comments the Jira ticket of the item: today, what an incomplete ticket still lacks (readiness). At most once per
     * (item, content hash). Always performed in code.
     */
    COMMENT_TICKET,
    REQUEST_RETRY,

    /** Tells Slack about the item (readiness verdict), at most once per (item, content hash). Always performed in code. */
    NOTIFY,

    /**
     * Advances the failure analysis of a failed Factory execution by as many steps as can be done now (architect agent, Jira ticket, Slack summary),
     * see `FailureDiagnosisService`. Only for a watch that explicitly enabled it. Planned again, from the item's state, until the summary was sent.
     */
    DIAGNOSE_FAILURE,

    /** A triaged Slack feedback message handed to the architect (or, lot 3b, the Factory), then answered in its thread. Performed in code. */
    ROUTE_FEEDBACK,
    ;

    /**
     * Done in code and not worth a Slack message of its own once settled (a ticket move, a comment, a Slack message, an analysis step).
     * CREATE_TICKET and START_WORKFLOW are also done in code now, but their settling is announced by the sweep's "completed" message.
     */
    val performedInCode: Boolean get() = this == TRANSITION_TICKET || this == COMMENT_TICKET || this == NOTIFY || this == DIAGNOSE_FAILURE || this == ROUTE_FEEDBACK
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class RequiredAction(
    val incidentId: String,
    val kind: ActionKind,
    /** TRANSITION_TICKET: the transition or status name to reach. */
    val target: String? = null,
    /** Filled when the action is done (ticket key, workflow id) or skipped. */
    val doneRef: String? = null,
    val skippedReason: String? = null,
    /** Last failure of a direct attempt; the action stays unsettled and is planned again next sweep. */
    val error: String? = null,
) {
    @get:JsonIgnore
    val settled: Boolean get() = doneRef != null || skippedReason != null
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class SweepCounts(
    val events: Int = 0,
    val groups: Int = 0,
    val gated: Int = 0,
    val duplicates: Int = 0,
    val newIncidents: Int = 0,
    val critical: Int = 0,
    val truncatedSources: Int = 0,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class SweepCost(
    val judgeCalls: Int = 0,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val judgeUsd: Double = 0.0,
) {
    operator fun plus(other: SweepCost) = SweepCost(
        judgeCalls = judgeCalls + other.judgeCalls,
        tokensIn = tokensIn + other.tokensIn,
        tokensOut = tokensOut + other.tokensOut,
        judgeUsd = judgeUsd + other.judgeUsd,
    )
}

/**
 * One sweep of a watch for one slot. `(watchId, slot)` is unique: a slot is swept once
 * ("already swept this slot"), which makes the at-least-once ScheduledPrompt delivery harmless.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class Sweep(
    val id: String,
    val watchId: String,
    /** `yyyyMMdd'T'HHmm` of the slot start (UTC). */
    val slot: String,
    val trigger: SweepTrigger = SweepTrigger.AGENT,
    val status: SweepStatus = SweepStatus.RUNNING,
    val phases: List<PhaseState> = SweepPhase.entries.map { PhaseState(it) },
    val counts: SweepCounts = SweepCounts(),
    val windowFrom: Instant? = null,
    val windowTo: Instant? = null,
    /** Incidents touched by this sweep (new, updated or reopened). */
    val incidentIds: List<String> = emptyList(),
    val actions: List<RequiredAction> = emptyList(),
    val cost: SweepCost = SweepCost(),
    val summary: String? = null,
    val error: String? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
    val endedAt: Instant? = null,
) {
    /** What had to happen vs what did (a sweep stored by an earlier version may carry a `complete_sweep` step: it is no longer expected). */
    @get:JsonIgnore
    val audit: SweepAudit
        get() {
            val expected = buildList {
                add("run_log_sweep")
                actions.forEach { add("${it.kind.name.lowercase()}:${it.incidentId}") }
            }
            val done = buildList {
                if (phases.all { it.status == PhaseStatus.DONE }) add("run_log_sweep")
                actions.filter { it.settled }.forEach { add("${it.kind.name.lowercase()}:${it.incidentId}") }
            }
            return SweepAudit(expected = expected, done = done, missing = expected - done.toSet())
        }

    /** A sweep stored before a phase existed reads it as pending. */
    fun phase(phase: SweepPhase): PhaseState = phases.firstOrNull { it.phase == phase } ?: PhaseState(phase)
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class SweepAudit(val expected: List<String>, val done: List<String>, val missing: List<String>)
