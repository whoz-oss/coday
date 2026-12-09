package io.whozoss.agentos.agent

import io.whozoss.agentos.chat.agentToolCallingManager
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingManager
import org.springframework.ai.model.tool.ToolExecutionResult

/**
 * [ToolCallingManager] that exposes the model response whose tool calls it executes to the tool callbacks, through
 * [ToolCallRounds.currentResponse]. The delegate executes the calls synchronously on the calling thread, which is
 * what makes a thread-local reliable here.
 *
 * Every [org.springframework.ai.chat.client.ChatClient] an agent runs on must execute its tools through this manager,
 * otherwise the tool requests are recorded without their round. Its default delegate is [agentToolCallingManager], so a
 * call to an undeclared tool gets a failed result in Spring AI's own loop too.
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
        return ToolCallRounds.withResponse(response) { delegate.executeToolCalls(prompt, chatResponse) }
    }
}
