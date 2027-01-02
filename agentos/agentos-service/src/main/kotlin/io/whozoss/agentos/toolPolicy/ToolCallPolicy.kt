package io.whozoss.agentos.toolPolicy

import io.whozoss.agentos.sdk.tool.ConfirmationMode
import io.whozoss.agentos.sdk.tool.ToolEffect

/**
 * One impending tool call, as a policy sees it.
 *
 * @property confirmationMode what the tool itself asks for ([io.whozoss.agentos.sdk.tool.StandardTool.getConfirmationMode])
 * @property effect what the call does ([io.whozoss.agentos.sdk.tool.StandardTool.getEffect])
 */
data class ToolCall(
    val toolName: String,
    val confirmationMode: ConfirmationMode,
    val effect: ToolEffect,
)

/** Why a call needs the user's confirmation: what a runtime tells the model when it cannot ask. */
enum class ConfirmReason {
    /** The tool itself asks for it. */
    TOOL_REQUIRES,

    /** The call changes something and the turn has read content from outside the platform. */
    EXTERNAL_CONTENT,

    /** The call reaches someone or something outside the platform. */
    OUTBOUND,
}

/** What a [ToolCallPolicy] decides about one call. */
sealed interface ToolCallDecision {
    /** The call runs. */
    data object Allow : ToolCallDecision

    /**
     * The call runs only after the user agrees, asked as [mode] says: [ConfirmationMode.INFER] or
     * [ConfirmationMode.EVERY_TIME], never [ConfirmationMode.NONE].
     */
    data class Confirm(
        val mode: ConfirmationMode,
        val reason: ConfirmReason,
    ) : ToolCallDecision

    /** The call does not run, whatever the user says. [reason] is shown to the model, so it carries no secret. */
    data class Refuse(
        val reason: String,
    ) : ToolCallDecision
}

/**
 * The single place that decides whether a tool call runs, asks the user first, or is refused. Both execution modes
 * go through it, so a rule added here holds for every tool of every integration.
 *
 * An implementation is a pure function of its arguments: no I/O, no state, cheap, since it is asked on every call.
 * [ConfirmationPolicy] decides from what the tool declares and what the turn has read; later rules (a write freeze, a
 * read-only scheduled run, a cap on writes) are further implementations, or a combination of them, that also use
 * [ToolCallDecision.Refuse].
 */
interface ToolCallPolicy {
    fun decide(
        call: ToolCall,
        run: RunTaint,
    ): ToolCallDecision
}
