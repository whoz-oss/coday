package io.whozoss.agentos.agent.advanced

import io.whozoss.agentos.agent.AgentAdvancedContext
import io.whozoss.agentos.agent.stripConversationTags
import io.whozoss.agentos.caseFlow.userDisplayName
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.IntentionGeneratedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.TextChunkEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.tool.StandardTool
import java.util.UUID
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.reactive.asFlow
import mu.KLogging
import org.springframework.ai.chat.prompt.Prompt

/**
 * Writes the answer to the user once the turn ends: streams it as [TextChunkEvent]s, then emits
 * the full [MessageEvent]. Skipped when the run has been stopped.
 */
internal class FinalResponseStep(
    private val agentName: String,
    private val context: AgentAdvancedContext,
    private val guidelines: UserFacingGuidelines,
) : AgentStep {
    override val name = "final-response"

    override suspend fun onTurnEnd(run: AgentRun) {
        if (!run.shouldContinue()) return
        generateFinalResponse(
            tools = run.tools,
            accumulatedEvents = run.history,
            lastIntention = run.lastIntention,
            namespaceId = run.namespaceId,
            caseId = run.caseId,
            shouldContinue = run.shouldContinue,
            emitEvent = run::emit,
            agentMessage = run::agentMessage,
        )
    }

    private suspend fun generateFinalResponse(
        tools: List<StandardTool<*>>,
        accumulatedEvents: List<CaseEvent>,
        lastIntention: IntentionGeneratedEvent?,
        namespaceId: UUID,
        caseId: UUID,
        shouldContinue: () -> Boolean,
        emitEvent: suspend (CaseEvent) -> Unit,
        agentMessage: (String) -> MessageEvent,
    ) {
        val userFullName =
            accumulatedEvents
                .filterIsInstance<MessageEvent>()
                .lastOrNull()
                ?.sessionContext
                ?.userDisplayName()

        val alreadyGreeted = accumulatedEvents.count { it is MessageEvent } > 2

        // Build the final prompt in clear, composable sections
        val prompt =
            buildString {
                appendLine("Available agents and tools:")
                val toolsDescription = tools.joinToString("\n") { "- ${it.name}: ${it.description}" }
                appendLine(toolsDescription)
                lastIntention?.let {
                    if (it.isFailedIntention) {
                        appendLine("Your analysis:")
                        appendLine()
                        appendLine("The system encountered an internal error and was unable to determine the next action to perform.")
                        appendLine("Part or all of the requested operation was not performed.")
                        appendLine()
                        appendLine("I must inform the user that something went wrong, and suggest they try again or contact the support.")
                    } else {
                        appendLine("Your have decided to answer the user because: ${it.intention}")
                    }
                    appendLine()
                }

                appendLine("Based on the above conversation and your analysis, provide your response to the user.")

                guidelines.buildUserFacingGuidelines(accumulatedEvents)?.let {
                    appendLine()
                    appendLine(it)
                }

                appendLine()
                appendLine(
                    "- Base your response solely on the content of this conversation history. If information is missing, say so explicitly.",
                )
                appendLine()
                appendLine("**Entity Links:**")
                appendLine(
                    "Entities (objects, records, people, documents, or any other domain item) may appear in the conversation " +
                        "history or in tool responses as Markdown links, e.g. `[Label](#type=id)`.",
                )
                appendLine("- They are rendered as CLICKABLE links: the user clicks them to open the entity.")
                appendLine(
                    "- When mentioning an important entity in your response, prefer a Markdown link over plain text whenever " +
                        "its link target is known, reusing exactly the link format in which it appeared.",
                )
                appendLine(
                    "- Use a readable label (name, title). A technical ID may appear in the link target, never in the visible label.",
                )
                appendLine("- Never invent or guess a link target: if none is known, use the plain readable name instead.")
                appendLine()
                if (alreadyGreeted) {
                    appendLine(
                        "- The conversation is already in progress. Do not greet the user again, continue naturally from the last exchange.",
                    )
                }
                userFullName?.let {
                    
                    appendLine("Now, continue your conversation with $it.")
                } ?: appendLine("Now, continue your conversation with the user.")
            }

        val messages = context.buildMessages(accumulatedEvents, prompt)

        logger.debug { "[$agentName] generateFinalResponse — sending ${messages.size} messages" }
        logger.trace { "[$agentName] generateFinalResponse intentionContext:\n$prompt" }

        val contentBuilder = StringBuilder()
        var lastFinishReason: String? = null
        context.chatClient
            .prompt(Prompt(messages))
            .stream()
            .chatResponse()
            .asFlow()
            .takeWhile { shouldContinue() }
            .collect { response ->
                val chunk =
                    response.result.output.text
                        ?.takeIf { it.isNotEmpty() }
                if (chunk != null) {
                    contentBuilder.append(chunk)
                    emitEvent(TextChunkEvent(namespaceId = namespaceId, caseId = caseId, chunk = chunk))
                }
                response.result.metadata.finishReason
                    ?.takeIf { it.isNotBlank() }
                    ?.let { lastFinishReason = it }
            }
        if (isTruncated(lastFinishReason)) {
            val msg =
                "LLM response was truncated (finish_reason=$lastFinishReason). " +
                    "The configured maxCompletionTokens limit may be too low. " +
                    "Consider increasing the model's maxCompletionTokens configuration."
            logger.warn { "[$agentName] $msg" }
            emitEvent(WarnEvent(namespaceId = namespaceId, caseId = caseId, message = msg))
        }
        val content = contentBuilder.toString().stripConversationTags()
        if (content.isNotEmpty()) {
            val msg = agentMessage(content)
            emitEvent(msg)
        }
    }

    companion object : KLogging() {
        /**
         * Returns true when the finish reason indicates the LLM was cut off by a token limit,
         * rather than finishing naturally.
         */
        fun isTruncated(finishReason: String?): Boolean {
            if (finishReason == null) return false
            return finishReason.equals("length", ignoreCase = true) ||
                finishReason.equals("max_tokens", ignoreCase = true)
        }
    }
}
