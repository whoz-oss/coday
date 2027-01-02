package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.caseEvent.CONTEXT_RESET_METADATA_KEY
import io.whozoss.agentos.caseEvent.ContextResetKind
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult

/**
 * Tool that clears the LLM context of the current case: from the next step, the turns that precede the one in which
 * it was called are no longer sent to the model.
 *
 * The tool is stateless: it only returns a success result whose metadata marks it as a context reset
 * ([CONTEXT_RESET_METADATA_KEY] = [ContextResetKind.CLEAR]). The rule that cuts the history is applied where events
 * become LLM messages (see [io.whozoss.agentos.caseEvent.sinceContextReset]). The case log is never modified.
 *
 * @param configName The integration config name, used as tool-name prefix.
 */
class ClearContextTool(
    configName: String?,
) : StandardTool<Nothing> {
    override val name: String = buildToolName(configName)
    override val version: String = "1.0.0"

    /** Only the conversation's own context is reset; nothing outside the case changes. */
    override fun getEffect(argsJson: String?, context: ToolContext?): ToolEffect = ToolEffect.READ
    override val paramType: Class<Nothing>? = null

    override val description: String =
        "Clear the conversation context of the current case: the earlier turns are no longer sent to the AI, only " +
            "the current request (and what follows it) is kept. The history of the case stays visible to the users and " +
            "is not deleted. Use it when the earlier conversation is no longer relevant; to keep a summary of it, use " +
            "CompactContext instead. It takes effect from the next step, or from the next turn at the latest. The " +
            "agent cannot undo it."

    override val inputSchema: String = INPUT_SCHEMA

    override suspend fun execute(
        input: Nothing?,
        context: ToolContext,
    ): ToolExecutionResult =
        ToolExecutionResult.success(
            output = "Context cleared: the earlier turns of this case are no longer sent to the model. The current request is kept.",
            metadata = mapOf(CONTEXT_RESET_METADATA_KEY to ContextResetKind.CLEAR.name),
        )

    companion object {
        /** Name of the tool, bare or after the `__` that follows its integration config name. */
        const val TOOL_NAME = "ClearContext"

        fun buildToolName(configName: String?): String = configName?.let { "${it}__$TOOL_NAME" } ?: TOOL_NAME

        private const val INPUT_SCHEMA = """{"type":"object","properties":{},"additionalProperties":false}"""
    }
}
