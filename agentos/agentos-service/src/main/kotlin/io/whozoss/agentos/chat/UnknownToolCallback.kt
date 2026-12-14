package io.whozoss.agentos.chat

import mu.KLogging
import org.springframework.ai.chat.model.ToolContext
import org.springframework.ai.model.tool.DefaultToolCallingManager
import org.springframework.ai.model.tool.ToolCallingManager
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.definition.DefaultToolDefinition
import org.springframework.ai.tool.definition.ToolDefinition
import org.springframework.ai.tool.resolution.ToolCallbackResolver

/**
 * The tool calling manager behind both tool loops of AgentOS ([UsageTrackingChatModel] and the `ChatClient` advisor),
 * through [io.whozoss.agentos.agent.RoundAwareToolCallingManager]. Chat models themselves never execute tools.
 *
 * Spring AI looks a tool call up among the callbacks of the request, then asks its [ToolCallbackResolver]. When that
 * one finds nothing either, it throws, and the run ends without the model ever hearing of its mistake. Here the
 * resolver answers every name with an [UnknownToolCallback]: a call to a tool the request does not declare (a name
 * the model invented or adapted) gets a failed tool result, and the model can correct its call.
 *
 * Since Spring AI 2.0.1 the resolver is only consulted when [DefaultToolCallingManager.Builder.resolutionFallbackEnabled]
 * is on: it is, and stays safe, because this resolver never returns a real tool, only the failing [UnknownToolCallback].
 * Spring AI 2 also caps the calls of a turn (40 per tool, 150 in total) and throws past them; AgentOS bounds a run
 * itself (tool round limit, cost guard), so both caps are lifted, as they did not exist in Spring AI 1.
 */
internal fun agentToolCallingManager(): ToolCallingManager =
    DefaultToolCallingManager
        .builder()
        .toolCallbackResolver { toolName -> UnknownToolCallback(toolName) }
        .resolutionFallbackEnabled(true)
        .unlimitedCallsPerTool()
        .unlimitedTotalToolCalls()
        .build()

/**
 * Handles a call to a tool the request does not declare, in the agent that made the request: records the call and
 * returns what the model reads. The agent puts it in the tool context of its request, under
 * [UnknownToolCallback.HANDLER_KEY].
 */
internal fun interface UnknownToolHandler {
    fun call(
        toolName: String,
        toolInput: String,
        toolContext: ToolContext?,
    ): String
}

/**
 * What Spring AI runs for a call to [toolName], a tool the request does not declare. The [UnknownToolHandler] of the
 * request answers it; without one, the model reads [message].
 *
 * Like any failing tool, a model that keeps calling it is bounded by the tool round limit and the run cost guard of
 * [UsageTrackingChatModel] only: Spring AI's own tool loop (usage tracking off) has no bound.
 */
internal class UnknownToolCallback(
    private val toolName: String,
) : ToolCallback {
    /** Spring AI refuses a blank name, which the model may send: the tool response carries the name of the call. */
    override fun getToolDefinition(): ToolDefinition = DEFINITION

    override fun call(toolInput: String): String = call(toolInput, null)

    override fun call(
        toolInput: String,
        toolContext: ToolContext?,
    ): String =
        when (val handler = toolContext?.context?.get(HANDLER_KEY)) {
            is UnknownToolHandler -> {
                handler.call(toolName, toolInput, toolContext)
            }

            else -> {
                logger.warn { "The model called '${toolName.loggable()}', a tool the request does not declare" }
                message(toolName)
            }
        }

    companion object : KLogging() {
        /** Key of the [UnknownToolHandler] in the tool context of a request. */
        const val HANDLER_KEY = "agentos.unknownToolHandler"

        /** The name of the definition, and of the tool metrics of these calls: the model's name is unbounded. */
        const val UNKNOWN_TOOL_NAME = "unknownTool"

        private val DEFINITION =
            DefaultToolDefinition
                .builder()
                .name(UNKNOWN_TOOL_NAME)
                .description("A tool the request does not declare")
                .inputSchema("""{"type":"object","properties":{}}""")
                .build()

        /** The model wrote the name: a line break in it would forge a log line. */
        private fun String.loggable(): String = replace(Regex("\\p{Cntrl}"), "?").take(128)

        /** What the model reads, with the declared tools whose name is close to [toolName] when there are some. */
        fun message(
            toolName: String,
            closeNames: List<String> = emptyList(),
        ): String {
            val base = "Tool '$toolName' does not exist. Call only the tools declared in this request, with their exact name."
            return when {
                closeNames.isEmpty() -> base
                else -> "$base Declared tools with a close name: ${closeNames.joinToString(", ")}."
            }
        }
    }
}
