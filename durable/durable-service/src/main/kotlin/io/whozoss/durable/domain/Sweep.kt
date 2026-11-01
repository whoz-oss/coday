package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.time.Instant

enum class SweepStatus { RUNNING, COMPLETED, STALLED, FAILED }

/** Who started the sweep: the agent (scheduled prompt) must close it with complete_sweep, a manual run closes itself. */
enum class SweepTrigger { AGENT, MANUAL }

/** The checkpointed phases of a sweep, in order. */
enum class SweepPhase { RECONCILE, GATHER, GATE, DEDUPE, RANK, TRIAGE, PLAN, NOTIFY }

enum class PhaseStatus { PENDING, RUNNING, DONE, FAILED }

@JsonIgnoreProperties(ignoreUnknown = true)
data class PhaseState(
    val phase: SweepPhase,
    val status: PhaseStatus = PhaseStatus.PENDING,
    val startedAt: Instant? = null,
    val endedAt: Instant? = null,
    val note: String? = null,
)

/** What the agent must do for one incident during this sweep. */
enum class ActionKind { CREATE_TICKET, START_WORKFLOW }

@JsonIgnoreProperties(ignoreUnknown = true)
data class RequiredAction(
    val incidentId: String,
    val kind: ActionKind,
    /** Filled when the agent reports the action (ticket key, workflow id) or skips it. */
    val doneRef: String? = null,
    val skippedReason: String? = null,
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
    /** pi-durable style audit: what had to happen vs what did. */
    @get:JsonIgnore
    val audit: SweepAudit
        get() {
            val expected = buildList {
                add("run_log_sweep")
                actions.forEach { add("${it.kind.name.lowercase()}:${it.incidentId}") }
                if (trigger == SweepTrigger.AGENT) add("complete_sweep")
            }
            val done = buildList {
                if (phases.all { it.status == PhaseStatus.DONE }) add("run_log_sweep")
                actions.filter { it.settled }.forEach { add("${it.kind.name.lowercase()}:${it.incidentId}") }
                if (trigger == SweepTrigger.AGENT && status == SweepStatus.COMPLETED) add("complete_sweep")
            }
            return SweepAudit(expected = expected, done = done, missing = expected - done.toSet())
        }

    fun phase(phase: SweepPhase): PhaseState = phases.first { it.phase == phase }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class SweepAudit(val expected: List<String>, val done: List<String>, val missing: List<String>)
