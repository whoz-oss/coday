package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.util.UUID

/** What a [awaitLaunch] watch saw of a case it was asked to follow through its first turn. */
internal sealed interface LaunchOutcome {
    /**
     * The first turn handed back: the case is IDLE or in a terminal status. [status] is null when the case is no longer
     * found, which only happens when there is no active runtime.
     */
    data class HandedBack(
        val status: CaseStatus?,
    ) : LaunchOutcome

    /** The case was still running when the watch ended: it goes on by itself, nobody follows it any more. */
    data object StillRunning : LaunchOutcome
}

/**
 * Waits for the case [caseId] to run its first turn, for at most [timeout], and reports what it saw.
 *
 * This is a **health check**, not a completion wait:
 * - no active runtime: the case already reached a terminal status, which is read from the persisted case;
 * - IDLE: the agent finished its turn;
 * - ERROR or KILLED: the case crashed at once;
 * - still RUNNING after [timeout]: the case is healthy but slow, the watch is released and the case goes on.
 *
 * Cancelling the caller interrupts the wait.
 *
 * ### StateFlow current-value guard
 *
 * [CaseRuntime.statusFlow] is a [kotlinx.coroutines.flow.StateFlow]. Calling `.first { predicate }` on a StateFlow
 * always evaluates the **current value** first: if it satisfies the predicate, it is returned immediately without
 * suspending.
 *
 * The status lifecycle in [CaseRuntime.run] is: `PENDING -> RUNNING -> IDLE/ERROR/KILLED`. `statusFlow` is
 * initialised to `PENDING` at construction. The only status that can cause a false early return is **IDLE**: if a very
 * fast turn completes before this function is called, `statusFlow.value` is already `IDLE`, and
 * `.first { it == IDLE || it.isTerminal() }` returns it immediately, which is the correct behaviour (the turn did
 * finish).
 */
internal suspend fun CaseService.awaitLaunch(
    caseId: UUID,
    timeout: Duration,
): LaunchOutcome {
    val runtime = findActiveRuntime(caseId) ?: return LaunchOutcome.HandedBack(findById(caseId)?.status)
    val currentStatus = runtime.statusFlow.value
    val observedStatus =
        when {
            currentStatus == CaseStatus.IDLE || currentStatus.isTerminal() -> {
                currentStatus
            }

            else -> {
                withTimeoutOrNull(timeout.toMillis()) {
                    runtime.statusFlow.first { it == CaseStatus.IDLE || it.isTerminal() }
                }
            }
        }
    return observedStatus?.let { LaunchOutcome.HandedBack(it) } ?: LaunchOutcome.StillRunning
}
