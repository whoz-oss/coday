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
     * @param returned        Number of entities collected across the search pages fetched.
     * @param pages           Number of search pages fetched.
     * @param hasMorePages    True when the search left a cursor unused: stopped by [maxItems], [maxPages],
     *                        an interruption or a repeated cursor.
     * @param startedCaseIds  Ids of the standalone cases started, for traceability.
     * @param overLimit    Entities ignored because [maxItems] was reached.
     * @param interrupted  True when a kill/interrupt stopped the ACT phase early.
     */
    data class Completed(
        val searchTool: String,
        val returned: Int,
        val pages: Int,
        val totalCount: Long?,
        val hasMorePages: Boolean,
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

        fun summary(): String =
            buildString {
                append("Started $started case(s) with '$targetAgent' out of $returned entity/entities ")
                append("returned by '$searchTool' over $pages page(s)")
                totalCount?.let { append(" (totalCount=$it)") }
                append('.')
                if (unknownUser > 0) append("\n- Skipped, no matching user: $unknownUser")
                if (noAgentAccess > 0) append("\n- Refused, user cannot access '$targetAgent': $noAgentAccess")
                if (failed > 0) append("\n- Failed to start: $failed")
                if (overLimit > 0) append("\n- Not processed, over the limit of $maxItems per run: $overLimit")
                if (hasMorePages) {
                    append("\n- More results exist beyond what was fetched (limits: maxItems=$maxItems, maxPages=$maxPages).")
                }
                if (interrupted) append("\n- Interrupted before all entities were processed.")
                if (startedCaseIds.isNotEmpty()) {
                    append("\n\nStarted cases (first 10):")
                    startedCaseIds.take(10).forEach { append("\n- $it") }
                    if (startedCaseIds.size > 10) append("\n- ... and ${startedCaseIds.size - 10} more")
                }
            }
    }
}
