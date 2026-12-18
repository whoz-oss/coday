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
     * @param caseLimit Null for a real run. For a test run (see [LoopTestRunService]), which starts real cases but only
     *   a few: the number of started cases at which it stops. It adds a line at the top of [summary], and a bullet when
     *   the limit left entities unprocessed.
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
        val caseLimit: Int? = null,
    ) : LoopRunOutcome {
        /** Cases started. */
        val started: Int get() = startedCaseIds.size

        /**
         * Entities a test run did not look at because it stopped at [caseLimit]. Every entity looked at is counted in
         * exactly one of started, [noAgentAccess], [failed] and [unknownOutcome]; [overLimit] ones were never candidates.
         */
        val notProcessedAfterCaseLimit: Int
            get() = if (caseLimit == null) 0 else (returned - overLimit - started - noAgentAccess - failed - unknownOutcome).coerceAtLeast(0)

        /** True when the search left a cursor unused, whatever the reason. */
        val hasMorePages: Boolean get() = searchStop.hasMorePages

        fun summary(): String =
            buildString {
                caseLimit?.let { append("Test run, limited to $it started case(s).\n") }
                append("Started $started case(s) with '$targetAgent' out of $returned entity/entities ")
                append("returned by '$searchTool' over $pages page(s)")
                totalCount?.let { append(" (totalCount=$it)") }
                append('.')
                if (noAgentAccess > 0) append("\n- Refused, user cannot access '$targetAgent': $noAgentAccess")
                if (failed > 0) append("\n- Failed to start: $failed")
                if (duplicates > 0) append("\n- Ignored, returned more than once by the search: $duplicates")
                if (unknownOutcome > 0) append("\n- Could not determine whether a case was started: $unknownOutcome")
                if (overLimit > 0) append("\n- Not processed, over the limit of $maxItems per run: $overLimit")
                if (notProcessedAfterCaseLimit > 0) {
                    append("\n- Test run stopped after $started started case(s); $notProcessedAfterCaseLimit entity/entities not processed.")
                }
                searchStop.summaryLine(this@Completed)?.let { append("\n- ").append(it) }
                if (interrupted && searchStop != SearchStop.INTERRUPTED) append("\n- Interrupted before all entities were processed.")
                if (startedCaseIds.isNotEmpty()) {
                    append("\n\nStarted cases (first 10):")
                    startedCaseIds.take(10).forEach { append("\n- $it") }
                    if (startedCaseIds.size > 10) append("\n- ... and ${startedCaseIds.size - 10} more")
                }
            }
    }
}
