package io.whozoss.agentos.casePlugin

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.caseEvent.CONTEXT_RESET_METADATA_KEY
import io.whozoss.agentos.caseEvent.ContextResetKind
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult

/**
 * Tool that compacts the LLM context of the current case: from the next step, the turns that precede the one in which
 * it was called are no longer sent to the model, and the summary written by the calling agent stands in for them.
 *
 * The tool is stateless: the agent already holds the whole context, so it is the best summarizer and no extra LLM
 * call is needed. The tool validates the summary and returns it in its output, which stays in the history and is
 * therefore what the model sees afterwards. The result is marked as a context reset ([CONTEXT_RESET_METADATA_KEY] =
 * [ContextResetKind.COMPACT]); the rule that cuts the history is applied where events become LLM messages (see
 * [io.whozoss.agentos.caseEvent.sinceContextReset]). The case log is never modified.
 *
 * @param configName The integration config name, used as tool-name prefix.
 */
class CompactContextTool(
    configName: String?,
) : StandardTool<CompactContextTool.Input> {
    /** @param summary Summary of the earlier conversation, required, at most [MAX_SUMMARY_CHARS] characters. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Input(
        val summary: String? = null,
    )

    override val name: String = buildToolName(configName)
    override val version: String = "1.0.0"

    /** Only the conversation's own context is replaced by a summary; nothing outside the case changes. */
    override fun getEffect(argsJson: String?, context: ToolContext?): ToolEffect = ToolEffect.READ
    override val paramType: Class<Input> = Input::class.java

    override val description: String =
        "Compact the conversation context of the current case: the earlier turns are no longer sent to the AI and " +
            "are replaced by the summary you give, only the current request (and what follows it) is kept. The " +
            "history of the case stays visible to the users and is not deleted. Write a summary that is enough on " +
            "its own to go on without the earlier turns. It takes effect from the next step, or from the next turn " +
            "at the latest. The agent cannot undo it."

    override val inputSchema: String = INPUT_SCHEMA

    override suspend fun execute(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult {
        val summary = input?.summary?.trim()
        return when {
            summary.isNullOrEmpty() ->
                ToolExecutionResult.error("summary is required and must not be blank.", errorType = "MISSING_INPUT")

            summary.length > MAX_SUMMARY_CHARS ->
                ToolExecutionResult.error(
                    "The summary is ${summary.length} characters long, the maximum is $MAX_SUMMARY_CHARS: shorten it.",
                    errorType = "INVALID_INPUT",
                )

            else ->
                ToolExecutionResult.success(
                    output = "Context compacted. Summary of the earlier conversation:\n$summary",
                    metadata = mapOf(CONTEXT_RESET_METADATA_KEY to ContextResetKind.COMPACT.name),
                )
        }
    }

    companion object {
        /** Name of the tool, bare or after the `__` that follows its integration config name. */
        const val TOOL_NAME = "CompactContext"

        /** Maximum length of the summary, in characters. A longer one is refused, never truncated. */
        const val MAX_SUMMARY_CHARS = 20_000

        fun buildToolName(configName: String?): String = configName?.let { "${it}__$TOOL_NAME" } ?: TOOL_NAME

        private val INPUT_SCHEMA =
            """
            {
              "type": "object",
              "properties": {
                "summary": {
                  "type": "string",
                  "minLength": 1,
                  "maxLength": $MAX_SUMMARY_CHARS,
                  "description": "Self-sufficient summary of everything still needed from the earlier conversation: the goal, the decisions taken, the facts and identifiers gathered, the files produced and what remains to do. Write it in the language of the conversation."
                }
              },
              "required": ["summary"],
              "additionalProperties": false
            }
            """.trimIndent()
    }
}
