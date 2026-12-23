package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.sdk.caseEvent.CaseEvent

/**
 * Out-of-band reaction invoked once a case turn completes and the case truly settles in IDLE
 * (never on a transient stop-and-restart or when `postProcess = false`).
 *
 * Implementations run after status persistence; any slow work (e.g. LLM calls for naming,
 * summary, or room observation) must be launched asynchronously and never block the caller.
 *
 * [liveView] is read-only: a hook that must emit an event resolves its emitter itself.
 */
fun interface TurnSettledHook {
    fun onTurnSettled(
        case: Case,
        effectiveEvents: List<CaseEvent>,
        liveView: CaseLiveView,
    )
}
