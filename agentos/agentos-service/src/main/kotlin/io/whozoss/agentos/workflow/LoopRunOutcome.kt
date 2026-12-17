package io.whozoss.agentos.workflow

import java.util.UUID

/** Result of a [LoopWorkflowRunnerService.run]. */
sealed interface LoopRunOutcome {
    /** The run could not proceed at all; [reason] is shown to the user. */
    data class Aborted(
        val reason: String,
    ) : LoopRunOutcome

    /**
     * The SEARCH phase succeeded and the ACT phase went through the entities.
     *
     * @param returned        Number of distinct entities collected across the search pages fetched.
     * @param pages           Number of search pages fetched.
     * @param searchStop      Why the search stopped fetching pages.
     * @param duplicates      Entities ignored because an earlier page (or the same page) already returned them.
     * @param startedCaseIds  Ids of the standalone cases started, for traceability.
     * @param noAgentAccess Entities whose end user cannot be served: the user does not exist or has no access to the
     *   target agent. An entity with no matching end user is counted here too, since nobody with access to the agent
     *   was found for it.
     * @param overLimit    Entities ignored because [maxItems] was reached.
     * @param interrupted  True when a kill/interrupt stopped the run early.
     * @param searchFailure Why a page after the first failed, when [searchStop] is [SearchStop.PAGE_FAILED].
     * @param simulatedStarts Null for a real run. For a test run, which starts nothing: one line per entity for which a
     *   case would be started, in place of [startedCaseIds] (see [LoopTestRunService]). It also changes the wording of
     *   [summary].
     */
    data class Completed(
        val searchTool: String,
        val returned: Int,
        val pages: Int,
        val totalCount: Long?,
        val searchStop: SearchStop,
        val duplicates: Int,
        val startedCaseIds: List<UUID>,
        val noAgentAccess: Int,
        val failed: Int,
        val overLimit: Int,
        val maxItems: Int,
        val maxPages: Int,
        val targetAgent: String,
        val interrupted: Boolean,
        val searchFailure: String? = null,
        val unknownOutcome: Int = 0,
        val simulatedStarts: List<String>? = null,
    ) : LoopRunOutcome {
        /** True for a test run, which starts nothing. */
        val isSimulation: Boolean get() = simulatedStarts != null

        /** Cases started, or, for a test run, cases that would be started. */
        val started: Int get() = simulatedStarts?.size ?: startedCaseIds.size

        /** True when the search left a cursor unused, whatever the reason. */
        val hasMorePages: Boolean get() = searchStop.hasMorePages

        fun summary(): String =
            buildString {
                append(if (isSimulation) "Would start" else "Started")
                append(" $started case(s) with '$targetAgent' out of $returned entity/entities ")
                append("returned by '$searchTool' over $pages page(s)")
                totalCount?.let { append(" (totalCount=$it)") }
                append('.')
                if (noAgentAccess > 0) append("\n- Refused, user cannot access '$targetAgent': $noAgentAccess")
                if (failed > 0) {
                    append(if (isSimulation) "\n- Refused for another reason, the start would fail: $failed" else "\n- Failed to start: $failed")
                }
                if (duplicates > 0) append("\n- Ignored, returned more than once by the search: $duplicates")
                if (unknownOutcome > 0) append("\n- Could not determine whether a case was started: $unknownOutcome")
                if (overLimit > 0) append("\n- Not processed, over the limit of $maxItems per run: $overLimit")
                searchStop.summaryLine(this@Completed)?.let { append("\n- ").append(it) }
                if (interrupted && searchStop != SearchStop.INTERRUPTED) append("\n- Interrupted before all entities were processed.")
                if (startedCaseIds.isNotEmpty()) {
                    append("\n\nStarted cases (first 10):")
                    startedCaseIds.take(10).forEach { append("\n- $it") }
                    if (startedCaseIds.size > 10) append("\n- ... and ${startedCaseIds.size - 10} more")
                }
                simulatedStarts?.let { wouldStart ->
                    if (wouldStart.isNotEmpty()) {
                        append("\n\nCases would be started for (first 10):")
                        wouldStart.take(10).forEach { append("\n- $it") }
                        if (wouldStart.size > 10) append("\n- ... and ${wouldStart.size - 10} more")
                    }
                    append("\n\nThis is a test run: nothing was started. ")
                    append("Failures at start time (for example a user context that cannot be resolved) cannot be predicted by a simulation.")
                }
            }
    }
}
