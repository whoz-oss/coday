package io.whozoss.agentos.agent

import io.whozoss.agentos.chat.UnknownToolCallback
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import mu.KLogging

/**
 * The tool [AgentSimple] runs for a call to [name], a tool its request does not declare (see [UnknownToolCallback]).
 * It goes through the agent's usual callback, so the call is recorded and replayed like any other, and it fails with
 * a message naming the declared tools whose name is close, at most [MAX_CLOSE_NAMES].
 */
internal class UnknownTool(
    override val name: String,
    private val declaredNames: Collection<String>,
) : StandardTool<Nothing> {
    override val description = "A tool the request does not declare"
    override val inputSchema = """{"type":"object","properties":{}}"""
    override val version = "1"

    /** It only fails: a call to an undeclared tool must answer "does not exist", never ask for a confirmation. */
    override fun getEffect(argsJson: String?, context: ToolContext?): ToolEffect = ToolEffect.READ
    override val paramType: Class<Nothing>? = null

    override suspend fun execute(
        input: Nothing?,
        context: ToolContext,
    ): ToolExecutionResult {
        logger.warn { "[AgentSimple] the model called '$name', a tool the request does not declare" }
        return ToolExecutionResult.error(UnknownToolCallback.message(name, closeNames()), errorType = ERROR_TYPE)
    }

    /** The declared names equal to [name] but for case, or with the same tool after the integration prefix. */
    internal fun closeNames(): List<String> {
        val tool = name.substringAfterLast("__")
        return declaredNames
            .filter { it.equals(name, ignoreCase = true) || it.substringAfterLast("__").equals(tool, ignoreCase = true) }
            .take(MAX_CLOSE_NAMES)
    }

    companion object : KLogging() {
        const val MAX_CLOSE_NAMES = 3

        /** [ToolExecutionResult.errorType] of the failed call. */
        const val ERROR_TYPE = "UnknownTool"
    }
}
