package io.whozoss.agentos.agent

import io.whozoss.agentos.chat.agentToolCallingManager
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import org.springframework.ai.model.tool.ToolCallingManager
import org.springframework.ai.model.tool.ToolExecutionResult

/**
 * Called in the tool loop once every call of a model response has run, with that response: the messages it returns
 * follow the tool results in the next request. An agent puts it in the tool context of its request, under [KEY].
 */
internal fun interface AfterToolRound {
    fun messagesToAdd(response: AssistantMessage): List<Message>

    companion object {
        const val KEY = "agentos.afterToolRound"
    }
}

/**
 * [ToolCallingManager] that exposes the model response whose tool calls it executes to the tool callbacks, through
 * [ToolCallRounds.currentResponse]. The delegate executes the calls synchronously on the calling thread, which is
 * what makes a thread-local reliable here.
 *
 * Every [org.springframework.ai.chat.client.ChatClient] an agent runs on must execute its tools through this manager,
 * otherwise the tool requests are recorded without their round. Its default delegate is [agentToolCallingManager], so a
 * call to an undeclared tool gets a failed result in Spring AI's own loop too. Both loops send the conversation it
 * returns, which is why [AfterToolRound] is served here.
 */
class RoundAwareToolCallingManager(
    private val delegate: ToolCallingManager = agentToolCallingManager(),
) : ToolCallingManager by delegate {
    override fun executeToolCalls(
        prompt: Prompt,
        chatResponse: ChatResponse,
    ): ToolExecutionResult {
        // The same generation DefaultToolCallingManager executes: the first one carrying tool calls.
        val response = chatResponse.results.firstOrNull { !it.output.toolCalls.isNullOrEmpty() }?.output
        val result = ToolCallRounds.withResponse(response) { delegate.executeToolCalls(prompt, chatResponse) }
        val afterToolRound = (prompt.options as? ToolCallingChatOptions)?.toolContext?.get(AfterToolRound.KEY) as? AfterToolRound
        val added = response?.let { afterToolRound?.messagesToAdd(it) }.orEmpty()
        return if (added.isEmpty()) {
            result
        } else {
            ToolExecutionResult.builder().conversationHistory(result.conversationHistory() + added).build()
        }
    }
}
