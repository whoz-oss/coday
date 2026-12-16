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
     * @param noAgentAccess   Entities whose end user cannot access the target agent: either refused by the start
     *   because the agent is not deployed to them, or with no matching user at all (nobody with access to the agent).
     * @param overLimit    Entities ignored because [maxItems] was reached.
     * @param interrupted  True when a kill/interrupt stopped the run early.
     * @param searchFailure Why a page after the first failed, when [searchStop] is [SearchStop.PAGE_FAILED].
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
    ) : LoopRunOutcome {
        val started: Int get() = startedCaseIds.size

        /** True when the search left a cursor unused, whatever the reason. */
        val hasMorePages: Boolean get() = searchStop.hasMorePages

        fun summary(): String =
            buildString {
                append("Started $started case(s) with '$targetAgent' out of $returned entity/entities ")
                append("returned by '$searchTool' over $pages page(s)")
                totalCount?.let { append(" (totalCount=$it)") }
                append('.')
                if (noAgentAccess > 0) append("\n- Refused, user cannot access '$targetAgent': $noAgentAccess")
                if (failed > 0) append("\n- Failed to start: $failed")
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
            }
    }
}
