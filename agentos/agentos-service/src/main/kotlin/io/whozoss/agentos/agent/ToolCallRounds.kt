package io.whozoss.agentos.agent

import org.springframework.ai.chat.messages.AssistantMessage
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tells, for each tool callback of one run, which model response requested the call, so that the
 * [io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent] records it and a later turn replays the conversation exactly
 * as the model saw it (see [AgentSimple.convertEventsToMessages]).
 *
 * Spring AI executes the calls of one response together, in one `ToolCallingManager.executeToolCalls`, on the
 * calling thread. Spring AI 2 no longer hands that response to the callbacks (Spring AI 1.x put it in the tool
 * context under `TOOL_CALL_HISTORY`), so [RoundAwareToolCallingManager] exposes it for the duration of the
 * execution ([withResponse], read with [currentResponse]). A new response instance is therefore a new round.
 *
 * A call is matched to its entry in the response by tool name and arguments, then by name alone, so a call that is
 * not run cannot shift the others. A call to a tool the request does not declare is matched too, as an [UnknownTool].
 * Without the response (tools executed by a manager that does
 * not expose it), [roundOf] answers null and the call is recorded as before.
 *
 * It also counts the calls requested so far ([callRequested], [requestedCalls]). The stream of text reads the count on
 * each chunk: a count that grew since the previous chunk means that tools ran between the two texts, whatever the order
 * in which the stream and the tool events are consumed.
 */
internal class ToolCallRounds {
    /** What [roundOf] records on a tool request. */
    data class Round(
        val id: String,
        /** The response's text before its tool calls, on the first call of the response only, null when empty. */
        val text: String?,
        /** The id the model gave the call, null when it could not be matched. */
        val providerCallId: String?,
    )

    private var response: AssistantMessage? = null
    private var roundId: String = ""
    private var calls: List<AssistantMessage.ToolCall> = emptyList()
    private val matched = mutableSetOf<Int>()
    private val requested = AtomicInteger()

    /** Counts a tool call of this run, to be called as soon as it is requested. */
    fun callRequested() {
        requested.incrementAndGet()
    }

    /** How many tool calls this run has requested so far. */
    val requestedCalls: Int get() = requested.get()

    @Synchronized
    fun roundOf(
        response: AssistantMessage?,
        toolName: String,
        toolInput: String,
    ): Round? {
        if (response == null) return null
        val first = response !== this.response
        if (first) {
            this.response = response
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
        )
    }

    companion object {
        private val current = ThreadLocal<AssistantMessage?>()

        /** The model response whose tool calls are being executed on this thread, if any. */
        fun currentResponse(): AssistantMessage? = current.get()

        /** Runs [block] with [response] as the [currentResponse] of this thread, restoring the previous one after. */
        fun <T> withResponse(
            response: AssistantMessage?,
            block: () -> T,
        ): T {
            val previous = current.get()
            current.set(response)
            try {
                return block()
            } finally {
                if (previous == null) current.remove() else current.set(previous)
            }
        }

        /**
         * Key of the tool context [AgentSimple] declares on its prompts (the value is the agent name). Spring AI 1.x
         * only handed a callback the requesting response when the prompt carried a tool context; no longer needed
         * for that, it is kept so that the tools receive the same context as before.
         */
        const val TOOL_CONTEXT_KEY = "agentos.agent"
    }
}
