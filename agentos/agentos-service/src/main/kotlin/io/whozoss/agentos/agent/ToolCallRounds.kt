package io.whozoss.agentos.agent

import io.whozoss.agentos.chat.ResponsesReasoning
import org.springframework.ai.chat.messages.AssistantMessage
import java.util.UUID
import org.springframework.ai.chat.model.ToolContext as SpringToolContext

/**
 * Tells, for each tool callback of one run, which model response requested the call, so that the
 * [io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent] records it and a later turn replays the conversation exactly
 * as the model saw it (see [AgentSimple.convertEventsToMessages]).
 *
 * Spring AI executes the calls of one response together, with one [SpringToolContext] for all of them, and that
 * context carries the response itself as the last message of [SpringToolContext.TOOL_CALL_HISTORY] when the prompt
 * declares a tool context. A new context is therefore a new response.
 *
 * A call is matched to its entry in the response by tool name and arguments, then by name alone, so a call Spring
 * AI skipped (an unknown tool) cannot shift the others. Without the response (no tool context), [roundOf] answers
 * null and the call is recorded as before.
 */
internal class ToolCallRounds {
    /** What [roundOf] records on a tool request. */
    data class Round(
        val id: String,
        /** The response's text before its tool calls, on the first call of the response only, null when empty. */
        val text: String?,
        /** The id the model gave the call, null when it could not be matched. */
        val providerCallId: String?,
        /** The response's reasoning to send back, on the first call of the response only, null when there is none. */
        val reasoning: String? = null,
    )

    private var context: SpringToolContext? = null
    private var roundId: String = ""
    private var calls: List<AssistantMessage.ToolCall> = emptyList()
    private val matched = mutableSetOf<Int>()

    @Synchronized
    fun roundOf(
        context: SpringToolContext?,
        toolName: String,
        toolInput: String,
    ): Round? {
        val response =
            (context?.context?.get(SpringToolContext.TOOL_CALL_HISTORY) as? List<*>)?.lastOrNull() as? AssistantMessage
                ?: return null
        val first = context !== this.context
        if (first) {
            this.context = context
            roundId = UUID.randomUUID().toString()
            calls = response.toolCalls
            matched.clear()
        }
        val unmatched = calls.indices.filter { it !in matched && calls[it].name() == toolName }
        val index = unmatched.firstOrNull { calls[it].arguments() == toolInput } ?: unmatched.firstOrNull()
        index?.let { matched += it }
        return Round(
            id = roundId,
            text = response.text?.takeIf { first && it.isNotEmpty() },
            providerCallId = index?.let { calls[it].id() }?.takeIf { it.isNotBlank() },
            reasoning = (response.metadata[ResponsesReasoning.METADATA_KEY] as? String)?.takeIf { first },
        )
    }

    companion object {
        /**
         * Key of the tool context [AgentSimple] declares on its prompts: Spring AI only hands a callback the response
         * that requested it when the prompt carries a non-empty tool context. The value is the agent name.
         */
        const val TOOL_CONTEXT_KEY = "agentos.agent"
    }
}
