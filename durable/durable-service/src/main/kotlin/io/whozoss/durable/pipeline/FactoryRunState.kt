package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.WorkItem
import java.time.Duration
import java.time.Instant

/** One thing a human has to answer in Factory, as the source saw it. [since] is Factory's own date when it gives one, else null. */
data class FactoryWait(val id: String, val kind: String, val stepId: String?, val since: Instant?, val prompt: String?)

/**
 * What a watch of Factory executions (source FACTORY_RUNS, profile RUN) keeps in the `attributes` of an execution and how the item
 * derives its alerts from them. Pure: no I/O, the clock is a parameter. The planner and the executor of the RUN profile do the rest:
 * they send one Slack message per [RunState.EVENT] that [RunState.NOTIFIED] does not already hold.
 *
 * - failure: the event is `failed`, as soon as the source says the execution failed (a failed execution is sealed in Factory);
 * - waiting for a human: the source lists the questions that are open ([WAITS]). Each has an id that is stable for as long as the
 *   question is open (an AgentOS question id, an interaction id, an escalation id, or an attempt id + its waiting date). The wait that
 *   has lasted longest is the primary one; once it has lasted [DELAY] minutes the event is `wait:<id>`. The date is Factory's own
 *   (`activeEscalation.openedAt`, `attempt.waitingSince`) when it has one; else the time durable FIRST OBSERVED the wait, kept in
 *   [OBSERVED] and never reset by a later sweep (the message then says "at least");
 * - answered: the waits are gone, the event is empty and [OBSERVED] is cleared. A later question has another id: another event.
 */
object FactoryRunState {
    const val WAITS = "factoryWaits"
    const val DELAY = "waitDelayMinutes"
    const val OBSERVED = "waitObserved"
    const val TOLD = "waitTold"
    const val PRIMARY = "waitPrimary"
    const val WAIT_SINCE = "waitSince"
    const val WAIT_EXACT = "waitSinceExact"
    const val WAIT_MINUTES = "waitMinutes"
    const val WAIT_PROMPT = "waitPrompt"
    const val FAILURE_NOTE = "failureNote"
    const val KIND = "factoryKind"
    const val TYPE = "factoryType"
    const val FACTORY_ID = "factoryId"

    /** Attribute of an item of a watch of several workstreams: the name of the workstream the execution belongs to (absent on a single-namespace watch). */
    const val WORKSTREAM = "workstream"

    /**
     * Legacy marker: an execution recorded as baseline history by an earlier version (a Factory executions watch used to hide the failures it found at its
     * first sweep, `rules.baseline` being true by default and hidden). Nothing sets it any more; [triage] RELEASES such an item (see [RELEASED_NOTE]).
     */
    const val BASELINE = "baselineRun"

    /** History note of a FAILED execution that an earlier version had recorded as BASELINE and that is now treated like any new failure. */
    const val RELEASED_NOTE = "released from the baseline: failed"
    const val DEFAULT_DELAY_MINUTES = 10
    val ALLOWED_DELAYS = listOf(5, 10, 15)

    fun failedEvent() = "failed"

    fun waitEvent(id: String) = "wait:$id"

    fun delayOf(attributes: Map<String, Any?>): Int =
        ((attributes[DELAY] as? Number)?.toInt() ?: attributes[DELAY]?.toString()?.toIntOrNull() ?: DEFAULT_DELAY_MINUTES).coerceAtLeast(1)

    /** The state of an execution from the status Factory reports. Anything not final is still going. */
    fun stateOf(status: String?): RunState.Kind = when (status?.lowercase()) {
        "failed" -> RunState.Kind.FAILURE
        "completed" -> RunState.Kind.SUCCESS
        "cancelled", "removed", "skipped" -> RunState.Kind.OTHER
        else -> RunState.Kind.RUNNING
    }

    fun encode(waits: List<FactoryWait>): List<Map<String, Any?>> = waits.map {
        mapOf("id" to it.id, "kind" to it.kind, "stepId" to it.stepId, "since" to it.since?.toString(), "prompt" to it.prompt)
    }

    fun waitsOf(attributes: Map<String, Any?>): List<FactoryWait> =
        (attributes[WAITS] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().mapNotNull { m ->
            val id = m["id"]?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            FactoryWait(
                id = id,
                kind = m["kind"]?.toString().orEmpty(),
                stepId = m["stepId"]?.toString(),
                since = (m["since"] as? String)?.let { runCatching { Instant.parse(it) }.getOrNull() },
                prompt = m["prompt"]?.toString(),
            )
        }

    private fun observedOf(attributes: Map<String, Any?>?): Map<String, String> =
        (attributes?.get(OBSERVED) as? Map<*, *>).orEmpty().entries.associate { it.key.toString() to it.value.toString() }

    private fun toldOf(attributes: Map<String, Any?>?): Set<String> =
        (attributes?.get(TOLD) as? List<*>).orEmpty().map { it.toString() }.toSet()

    /** The outcome of one triage of a Factory execution, [existing] being what the item already holds. */
    fun triage(candidate: Candidate, existing: WorkItem?, now: Instant): TriageOutcome {
        val state = RunState.kindOf(candidate.attributes)
        // No baseline for Factory executions: a failure recorded as BASELINE by an earlier version is released here, once (its status becomes FAILED, the
        // planner then plans its alert or analysis from the empty `runNotified`, and the source never emits it again).
        val released = existing?.status == IncidentStatus.BASELINE && state == RunState.Kind.FAILURE
        val waits = if (state == RunState.Kind.RUNNING) waitsOf(candidate.attributes) else emptyList()
        // First observation of every wait still open, persisted: a later sweep never moves it. What is no longer open is dropped.
        val before = observedOf(existing?.attributes)
        val observed = waits.associate { it.id to (before[it.id] ?: now.toString()) }
        // The waits Slack was already told about, still open: the one told last sweep joins them. A wait that closed leaves the list,
        // so a later question (another id) is never taken for it.
        val lastTold = RunState.notifiedOf(existing?.attributes.orEmpty()).takeIf { it.startsWith("wait:") }?.removePrefix("wait:")
        val told = (toldOf(existing?.attributes) + listOfNotNull(lastTold)).filter { it in observed }.toSet()
        val dated = waits.map { wait ->
            val first = Instant.parse(observed.getValue(wait.id))
            Triple(wait, wait.since ?: first, wait.since != null)
        }.sortedWith(compareBy<Triple<FactoryWait, Instant, Boolean>>({ it.second }, { it.first.id }))
        val delay = delayOf(candidate.attributes)
        val due = dated.filter { !now.isBefore(it.second.plus(Duration.ofMinutes(delay.toLong()))) }
        // The wait to report: the oldest due one nobody was told about. Each question is its own event; none is repeated.
        val primary = due.firstOrNull { it.first.id !in told } ?: due.firstOrNull() ?: dated.firstOrNull()
        val reportable = due.firstOrNull { it.first.id !in told }
        val event = when {
            state == RunState.Kind.FAILURE -> failedEvent()
            reportable != null -> waitEvent(reportable.first.id)
            else -> ""
        }
        val waitedMinutes = primary?.let { Duration.between(it.second, now).toMinutes().coerceAtLeast(0) }
        val attributes = buildMap<String, Any?> {
            put(RunState.EVENT, event)
            put(OBSERVED, observed)
            put(TOLD, told.toList())
            put(PRIMARY, primary?.first?.id)
            put(WAIT_SINCE, primary?.second?.toString())
            put(WAIT_EXACT, primary?.third)
            put(WAIT_MINUTES, waitedMinutes)
            put(WAIT_PROMPT, primary?.first?.prompt)
            // Answered: nothing is open any more, so the "told" marker of the last wait is dropped. A later question has its own id (and a
            // status-only wait, whose id is the execution's, can be told again).
            if (state == RunState.Kind.RUNNING && waits.isEmpty() && RunState.notifiedOf(existing?.attributes.orEmpty()).startsWith("wait:")) {
                put(RunState.NOTIFIED, "")
            }
        }
        val target = when (state) {
            RunState.Kind.FAILURE -> IncidentStatus.FAILED
            RunState.Kind.SUCCESS -> IncidentStatus.RESOLVED
            RunState.Kind.OTHER -> IncidentStatus.DONE
            RunState.Kind.RUNNING -> if (waits.isEmpty()) IncidentStatus.DETECTED else IncidentStatus.BLOCKED
        }
        if (existing != null && existing.status == target) {
            return TriageOutcome(IncidentCategory.UNKNOWN, emptyList(), attributes = attributes)
        }
        val note = when (target) {
            IncidentStatus.BLOCKED -> "waiting for a human"
            IncidentStatus.DETECTED -> if (existing?.status == IncidentStatus.BLOCKED) "answered: no longer waiting" else "running"
            IncidentStatus.FAILED -> if (released) RELEASED_NOTE else "failed"
            IncidentStatus.RESOLVED -> "completed"
            else -> candidate.attributes[RunState.STATUS]?.toString() ?: "finished"
        }
        return TriageOutcome(IncidentCategory.UNKNOWN, emptyList(), target, note, attributes)
    }
}
