package io.whozoss.durable.pipeline

/**
 * What a watch of CI runs (GitHub Actions, profile RUN) keeps in the `attributes` of a run, written by the source at every read
 * and by [RunTriagePolicy], so that the whole state is on the item and the planner derives its actions from it:
 *
 * - [STATE]: [Kind] of the run now; [STATUS] / [CONCLUSION]: GitHub's own words; [ATTEMPT]: `run_attempt` (a rerun of the same
 *   run keeps its id and raises it);
 * - [EVENT]: the meaningful event the run is in (`<attempt>:<conclusion>`, empty when there is none to tell);
 * - [NOTIFIED]: the [EVENT] Slack was last told about (at most one message per event, whatever restarts happen).
 */
object RunState {
    const val STATE = "runState"
    const val STATUS = "runStatus"
    const val CONCLUSION = "conclusion"
    const val ATTEMPT = "runAttempt"
    const val EVENT = "runEvent"
    const val NOTIFIED = "runNotified"
    const val FAILED_JOBS = "failedJobs"
    const val DIAGNOSTIC_NOTE = "diagnosticNote"

    /** Source option: also tell Slack about a run that succeeded at its first attempt (a success after a rerun is always told). */
    const val NOTIFY_SUCCESS = "notifySuccess"

    /** GitHub conclusions that are a failure worth a message. `cancelled`, `skipped`, `neutral`, `stale`, `action_required` are not. */
    val FAILURE_CONCLUSIONS = setOf("failure", "timed_out", "startup_failure")

    enum class Kind { RUNNING, SUCCESS, FAILURE, OTHER }

    /** GitHub's `status` is `completed` once the run is over, whatever its `conclusion`; anything else is still going. */
    fun kindOf(status: String?, conclusion: String?): Kind = when {
        !status.equals("completed", ignoreCase = true) -> Kind.RUNNING
        conclusion?.lowercase() in FAILURE_CONCLUSIONS -> Kind.FAILURE
        conclusion.equals("success", ignoreCase = true) -> Kind.SUCCESS
        else -> Kind.OTHER
    }

    fun kindOf(attributes: Map<String, Any?>): Kind =
        runCatching { Kind.valueOf(attributes[STATE].toString()) }.getOrDefault(Kind.OTHER)

    fun attempt(attributes: Map<String, Any?>): Int =
        (attributes[ATTEMPT] as? Number)?.toInt() ?: attributes[ATTEMPT]?.toString()?.toIntOrNull() ?: 1

    fun eventOf(attributes: Map<String, Any?>): String = attributes[EVENT]?.toString().orEmpty()

    fun notifiedOf(attributes: Map<String, Any?>): String = attributes[NOTIFIED]?.toString().orEmpty()

    /** The event a finished run is in, or "" when there is nothing to tell (success at the first attempt, cancelled...). */
    fun event(state: Kind, attempt: Int, conclusion: String, notifySuccess: Boolean): String = when (state) {
        Kind.FAILURE -> "$attempt:$conclusion"
        Kind.SUCCESS -> if (attempt > 1 || notifySuccess) "$attempt:$conclusion" else ""
        else -> ""
    }
}
