package io.whozoss.durable.judge

import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.JudgeVerdict
import io.whozoss.durable.pipeline.LogGroup

/** The judge's answer plus what it cost. */
data class Judged<T>(val value: T, val verdict: JudgeVerdict?)

/** Context for ledger attribution. */
data class JudgeScope(val sweepId: String?)

/**
 * Short, priced verdicts on pre-filtered groups. Only called after the deterministic rules; every
 * call is recorded in the [io.whozoss.durable.store.JudgeLedger].
 */
interface Judge {
    val enabled: Boolean

    /** Criticality score in [0, 1], or null when the judge is unavailable (rules decide alone). */
    fun criticality(group: LogGroup, scope: JudgeScope): Judged<Double?>

    fun sameIncident(a: LogGroup, b: String, scope: JudgeScope): Judged<Boolean>

    fun fixability(group: LogGroup, scope: JudgeScope): Judged<IncidentCategory>

    /** Releases per-sweep state (call budget) once the sweep is over. */
    fun forget(sweepId: String) {}
}
