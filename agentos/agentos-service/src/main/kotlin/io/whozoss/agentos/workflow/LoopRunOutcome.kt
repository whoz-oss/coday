package io.whozoss.agentos.workflow

import java.util.UUID

/** Why the SEARCH phase stopped fetching pages. */
enum class SearchStop {
    /** The search tool returned no further cursor: every result was fetched. */
    EXHAUSTED,

    /** [io.whozoss.agentos.config.LimitsConfigProperties.agentLoopMaxItems] entities were collected. */
    MAX_ITEMS,

    /** [io.whozoss.agentos.config.LimitsConfigProperties.agentLoopMaxPages] pages were fetched. */
    MAX_PAGES,

    /** The search tool returned a cursor already followed: it is going round in circles (does it support `next`?). */
    REPEATED_CURSOR,

    /** The run was interrupted between two pages. */
    INTERRUPTED,
}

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
     * @param overLimit    Entities ignored because [maxItems] was reached.
     * @param interrupted  True when a kill/interrupt stopped the run early.
     */
    data class Completed(
        val searchTool: String,
        val returned: Int,
        val pages: Int,
        val totalCount: Long?,
        val searchStop: SearchStop,
        val duplicates: Int,
        val startedCaseIds: List<UUID>,
        val unknownUser: Int,
        val noAgentAccess: Int,
        val failed: Int,
        val overLimit: Int,
        val maxItems: Int,
        val maxPages: Int,
        val targetAgent: String,
        val interrupted: Boolean,
    ) : LoopRunOutcome {
        val started: Int get() = startedCaseIds.size

        /** True when the search left a cursor unused, whatever the reason. */
        val hasMorePages: Boolean get() = searchStop != SearchStop.EXHAUSTED

        fun summary(): String =
            buildString {
                append("Started $started case(s) with '$targetAgent' out of $returned entity/entities ")
                append("returned by '$searchTool' over $pages page(s)")
                totalCount?.let { append(" (totalCount=$it)") }
                append('.')
                if (unknownUser > 0) append("\n- Skipped, no matching user: $unknownUser")
                if (noAgentAccess > 0) append("\n- Refused, user cannot access '$targetAgent': $noAgentAccess")
                if (failed > 0) append("\n- Failed to start: $failed")
                if (duplicates > 0) append("\n- Ignored, returned more than once by the search: $duplicates")
                if (overLimit > 0) append("\n- Not processed, over the limit of $maxItems per run: $overLimit")
                searchStopLine()?.let { append("\n- ").append(it) }
                if (interrupted && searchStop != SearchStop.INTERRUPTED) append("\n- Interrupted before all entities were processed.")
                if (startedCaseIds.isNotEmpty()) {
                    append("\n\nStarted cases (first 10):")
                    startedCaseIds.take(10).forEach { append("\n- $it") }
                    if (startedCaseIds.size > 10) append("\n- ... and ${startedCaseIds.size - 10} more")
                }
            }

        private fun searchStopLine(): String? =
            when (searchStop) {
                SearchStop.EXHAUSTED -> null
                SearchStop.MAX_ITEMS -> "More results exist: the search stopped at the limit of $maxItems entities per run."
                SearchStop.MAX_PAGES -> "More results exist: the search stopped at the limit of $maxPages page(s) per run."
                SearchStop.REPEATED_CURSOR ->
                    "The search stopped because '$searchTool' returned the same pagination cursor twice: " +
                        "check that it supports the '${SearchResult.NEXT_PARAM}' param. Results may be incomplete."
                SearchStop.INTERRUPTED -> "Interrupted during the search, before all pages were fetched."
            }
    }
}
