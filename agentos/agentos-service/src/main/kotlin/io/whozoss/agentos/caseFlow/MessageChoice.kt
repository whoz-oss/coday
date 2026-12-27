package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort

/**
 * The model and the reasoning effort a sender chose for the agent turn their message starts. A null field is no
 * choice: the turn then falls back, field by field, to the case default, then to the agent's own settings.
 *
 * It is stored on the user message ([io.whozoss.agentos.sdk.caseEvent.MessageEvent.chosenModelName] and
 * [io.whozoss.agentos.sdk.caseEvent.MessageEvent.chosenReasoningEffort]) and read back when the turn runs, so that
 * the choice of one participant never leaks into the turn of another.
 */
data class MessageChoice(
    /** An alias or an API model name, already trimmed and checked against the known models. */
    val modelName: String? = null,
    val reasoningEffort: ReasoningEffort? = null,
) {
    val isEmpty: Boolean get() = modelName == null && reasoningEffort == null

    companion object {
        val NONE = MessageChoice()
    }
}
