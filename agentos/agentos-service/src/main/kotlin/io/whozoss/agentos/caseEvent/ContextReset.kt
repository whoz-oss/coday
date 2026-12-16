package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent

/** Key of `ToolExecutionResult.metadata` / [ToolResponseEvent.toolMetadata] that marks a context reset. */
const val CONTEXT_RESET_METADATA_KEY = "agentos.contextReset"

/** The kinds of context reset, value of [CONTEXT_RESET_METADATA_KEY]. */
enum class ContextResetKind {
    /** The earlier turns are dropped. */
    CLEAR,

    /** The earlier turns are dropped and replaced by a summary, carried by the output of the tool response. */
    COMPACT,
}

/**
 * The part of [this] (an effective conversation) that is sent to the LLM.
 *
 * A reset is a successful [ToolResponseEvent] whose `toolMetadata[CONTEXT_RESET_METADATA_KEY]` is the name of a
 * [ContextResetKind]. The last one wins. The result starts at the user [MessageEvent] that started the turn of that
 * reset (role USER and `startsAgentTurn`, the last one at or before the reset): earlier events are left out, the
 * turn of the reset (its request, the reset call and its output, which carries the summary of a COMPACT) and
 * everything after it are kept.
 *
 * Returns the receiver itself when there is no reset, or when no turn-starting user message precedes it (fail-safe:
 * nothing is cut).
 *
 * Applied only where events become LLM messages (`AgentSimple` and `AgentAdvancedContext`
 * `convertEventsToMessages`), never in `CaseRuntime.conversation()`: orchestration (agent selection, user of the
 * turn, questions, command queue) keeps the whole effective conversation. Applied after [effectiveConversation], so a
 * re-run or a rewind that removes the reset cancels it. The log itself is never modified.
 *
 * Trust: only a tool can produce such a marker, and a tool only affects the case it runs in, so a plugin that forged
 * the key could only shorten the context of its own case (same trust model as `ConfigPlanReader`).
 */
fun List<CaseEvent>.sinceContextReset(): List<CaseEvent> {
    val resetIndex = indexOfLast { it.isContextReset() }
    val turnStart = if (resetIndex >= 0) subList(0, resetIndex + 1).indexOfLast { it.startsTurn() } else -1
    return if (turnStart >= 0) subList(turnStart, size) else this
}

/** The index of the turn that follows the last context reset of [this]: 0 without a reset, the size without a next turn. */
fun List<CaseEvent>.turnAfterContextReset(): Int {
    val resetIndex = indexOfLast { it.isContextReset() }
    if (resetIndex < 0) return 0
    return (resetIndex until size).firstOrNull { this[it].startsTurn() } ?: size
}

private fun CaseEvent.isContextReset(): Boolean =
    this is ToolResponseEvent &&
        success &&
        toolMetadata[CONTEXT_RESET_METADATA_KEY]?.toString()?.let { value ->
            ContextResetKind.entries.any { it.name == value }
        } == true

private fun CaseEvent.startsTurn(): Boolean = this is MessageEvent && actor.role == ActorRole.USER && startsAgentTurn
