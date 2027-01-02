package io.whozoss.agentos.toolPolicy

import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import java.util.UUID

/**
 * Whether the current turn has read content from outside the platform: a tool with
 * [io.whozoss.agentos.sdk.tool.StandardTool.externalContent] succeeded since the user last spoke.
 *
 * Immutable, and never stored: a runtime rebuilds it from the events of the case with [rebuild] each time it needs
 * it, so it is the same after a restart and for an agent that takes over from another one in the same turn.
 *
 * The turn starts after the last message of a user that invokes an agent. A message sent while a confirmation is
 * still waiting for its answer does not start a turn: it answers that confirmation (or asks again), and the content
 * that was read is still in the conversation. A question answered by the user does not start one either.
 */
class RunTaint private constructor(
    /** The first tool whose output tainted the turn, or null when it is clean. */
    val source: String?,
) {
    val tainted: Boolean get() = source != null

    /** This taint after [toolName], a tool with external content, succeeded. */
    fun after(toolName: String): RunTaint = if (tainted) this else RunTaint(toolName)

    companion object {
        val CLEAN = RunTaint(null)

        /**
         * Key of [ToolResponseEvent.toolMetadata] that marks a response as content from outside the platform. The
         * runtimes set it when the tool declares [io.whozoss.agentos.sdk.tool.StandardTool.externalContent], so the
         * event log alone tells what the turn has read, for any agent and after a restart.
         */
        const val EXTERNAL_CONTENT_METADATA_KEY = "agentos.externalContent"

        /** [metadata] of a tool result, marked as external content when [externalContent] is true. */
        fun markedMetadata(
            metadata: Map<String, Any?>,
            externalContent: Boolean,
        ): Map<String, Any?> = if (externalContent) metadata + (EXTERNAL_CONTENT_METADATA_KEY to true) else metadata

        /**
         * The taint of the turn that [events] end in: the first successful response of the turn marked with
         * [EXTERNAL_CONTENT_METADATA_KEY], or of a tool that [isExternalContent] says returns external content (for
         * events recorded without the mark).
         */
        fun rebuild(
            events: List<CaseEvent>,
            isExternalContent: (toolName: String) -> Boolean = { false },
        ): RunTaint =
            events
                .drop(turnStart(events))
                .filterIsInstance<ToolResponseEvent>()
                .firstOrNull {
                    it.success && (it.toolMetadata[EXTERNAL_CONTENT_METADATA_KEY] == true || isExternalContent(it.toolName))
                }?.let { RunTaint(it.toolName) }
                ?: CLEAN

        /** Index of the first event of the current turn. */
        private fun turnStart(events: List<CaseEvent>): Int {
            val unresolved = mutableSetOf<UUID>()
            var start = -1
            events.forEachIndexed { index, event ->
                when {
                    event is PendingConfirmationEvent -> unresolved += event.metadata.id
                    event is ConfirmationResolvedEvent -> unresolved -= event.pendingEventId
                    event.invokesAgent() && unresolved.isEmpty() -> start = index
                }
            }
            return start + 1
        }

        private fun CaseEvent.invokesAgent(): Boolean = this is MessageEvent && actor.role == ActorRole.USER && startsAgentTurn
    }
}
