package io.whozoss.agentos.caseDebugExport

import io.whozoss.agentos.caseEvent.promptText
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.CaseUpdatedEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEvent
import io.whozoss.agentos.sdk.caseEvent.IntentionGeneratedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageDeletedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseStartedEvent
import io.whozoss.agentos.sdk.caseEvent.TextChunkEvent
import io.whozoss.agentos.sdk.caseEvent.ThinkingEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.ToolSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import java.util.UUID

/**
 * Renders every stored event of one case as a Markdown timeline: the `timeline.md` of a case debug export.
 *
 * Unlike [io.whozoss.agentos.casePlugin.CaseTranscriptMarkdown], nothing is left out: tool calls with their raw
 * arguments, tool outputs with their success flag and duration, warnings, errors, agent runs with their model and
 * usage, sub-case starts and ends. A re-run message is shown where it was recorded, with the message it replaces:
 * the log is append-only and the timeline does not apply the effective-conversation rule, since a debugging reader
 * needs what was cut out too. The `when` is exhaustive over [CaseEvent] (no `else`), so that a new event type forces
 * a decision here.
 *
 * A text longer than [maxTextChars] is cut, with the number of characters left out: the full value is in the
 * `events.jsonl` of the same case, on the line of the event whose id heads the entry.
 *
 * Pure: no Spring, no clock.
 */
object CaseDebugTimeline {
    const val FILE_NAME = "timeline.md"

    /** Longest text (message, tool arguments, tool output) written in full, in characters. */
    const val DEFAULT_MAX_TEXT_CHARS = 8_000

    fun render(
        case: Case,
        events: List<CaseEvent>,
        maxTextChars: Int = DEFAULT_MAX_TEXT_CHARS,
    ): String =
        buildString {
            append(header(case, events.size))
            append("\n\n")
            if (events.isEmpty()) {
                append("_No stored events._\n")
            } else {
                val agentNames = agentNamesOf(events)
                events.forEach { event ->
                    append(entry(event, maxTextChars, agentNames))
                    append("\n\n")
                }
            }
        }.trimEnd() + "\n"

    private fun header(
        case: Case,
        eventCount: Int,
    ): String =
        listOf(
            "# Timeline of \"${case.title.replace(Regex("\\s+"), " ")}\"",
            "",
            "- Case: `${case.id}`",
            "- Parent case: ${case.parentCaseId?.let { "`$it`" } ?: "none (root case)"}",
            "- Namespace: `${case.namespaceId}`",
            "- Status: ${case.status}",
            "- Created: ${case.metadata.created}",
            "- Stored events: $eventCount",
            "",
            "> Every stored event of the case, in order. Entries are headed by the event id; the full record of an event,",
            "> including any text cut here, is on its line of `events.jsonl`.",
        ).joinToString("\n")

    /** Agent config id to agent name, from the events that carry both (tool calls only carry the id). */
    private fun agentNamesOf(events: List<CaseEvent>): Map<UUID, String> =
        events
            .mapNotNull {
                when (it) {
                    is AgentRunningEvent -> it.agentId to it.agentName
                    is AgentFinishedEvent -> it.agentId to it.agentName
                    else -> null
                }
            }.toMap()

    private fun entry(
        event: CaseEvent,
        maxTextChars: Int,
        agentNames: Map<UUID, String>,
    ): String {
        val (title, body) = describe(event, maxTextChars, agentNames)
        val heading = "### ${event.timestamp} · $title"
        val id = "`event ${event.id}`"
        return if (body.isNullOrBlank()) "$heading\n$id" else "$heading\n$id\n\n$body"
    }

    /** The title of the entry and its body (null when the title says it all). */
    private fun describe(
        event: CaseEvent,
        max: Int,
        agentNames: Map<UUID, String>,
    ): Pair<String, String?> =
        when (event) {
            is MessageEvent -> {
                val rerun = event.rerunOf?.let { " · re-run of `$it`" }.orEmpty()
                val model = event.llmModel?.let { " · model $it" }.orEmpty()
                val silent = if (event.startsAgentTurn) "" else " · no agent turn"
                "Message · ${event.actor.role} ${event.actor.displayName}$model$rerun$silent" to
                    text(messageText(event.content), max)
            }
            is ToolRequestEvent -> {
                val agent = event.agentId?.let { id -> " · agent " + (agentNames[id]?.let { "$it (`$id`)" } ?: "`$id`") }.orEmpty()
                val round = event.roundId?.let { " · round `$it`" }.orEmpty()
                val lines =
                    buildList {
                        add("- Call id: `${event.toolRequestId}`" + (event.providerCallId?.let { " (provider id `$it`)" }.orEmpty()))
                        event.roundText?.takeIf { it.isNotBlank() }?.let { add("- Model text before the calls:\n\n${quote(cut(it, max))}\n") }
                        add("- Arguments, as received from the model:\n\n${fence(cut(event.args ?: "", max), "json")}")
                    }
                "Tool call · ${event.toolName}$agent$round" to lines.joinToString("\n")
            }
            is ToolResponseEvent -> {
                val outcome = if (event.success) "ok" else "**FAILED**"
                val duration = event.durationMs?.let { " · ${it} ms" }.orEmpty()
                val lines =
                    buildList {
                        add("- Call id: `${event.toolRequestId}`")
                        event.toolMetadata.takeIf { it.isNotEmpty() }?.let { add("- Tool metadata: `$it`") }
                        if (event.images.isNotEmpty()) add("- Images: ${event.images.size} (in `events.jsonl`)")
                        if (event.structuredOutput != null) add("- Structured output: in `events.jsonl`")
                        add("- Output:\n\n${fence(cut(contentText(event.output), max), "")}")
                    }
                "Tool result · ${event.toolName} · $outcome$duration" to lines.joinToString("\n")
            }
            is WarnEvent -> "**Warning**" to text(event.message, max)
            is ErrorEvent -> {
                val code = listOfNotNull(event.errorCode, event.httpStatus?.let { "HTTP $it" }).joinToString(" · ")
                "**Error**${if (code.isEmpty()) "" else " · $code"}" to text(event.message, max)
            }
            is AgentSelectedEvent ->
                "Agent selected · ${event.agentName} (`${event.agentId}`)" to
                    event.questionId?.let { "Answers question `$it`." }
            is AgentRunningEvent ->
                "Agent running · ${event.agentName}${model(event.llmProvider, event.llmModel)}" to null
            is AgentFinishedEvent -> "Agent finished · ${event.agentName}${model(event.llmProvider, event.llmModel)}" to agentFinished(event)
            is QuestionEvent -> {
                val options = event.options?.takeIf { it.isNotEmpty() }?.joinToString(" | ")?.let { "\n\nOptions: $it" }.orEmpty()
                "Question · ${event.agentName} · ${event.questionType}" to text(cut(event.question, max) + options, Int.MAX_VALUE)
            }
            is AnswerEvent -> "Answer · ${event.actor.role} ${event.actor.displayName} · to question `${event.questionId}`" to text(event.answer, max)
            is PendingConfirmationEvent ->
                "Confirmation requested · ${event.toolName}" to
                    "- Call id: `${event.toolRequestId}`\n- Input:\n\n${fence(cut(event.inputJson, max), "json")}"
            is ConfirmationResolvedEvent ->
                "Confirmation ${if (event.confirmed) "accepted" else "refused"} · for `${event.pendingEventId}`" to
                    event.resultText.takeIf { it.isNotBlank() }?.let { text(it, max) }
            is SubCaseStartedEvent ->
                "Sub-case ${if (event.resumed) "resumed" else "started"} · ${event.agentName} · `${event.subCaseId}`" to
                    "- Delegation: `${event.delegationId}`, call id `${event.toolRequestId}`\n- Task:\n\n${quote(cut(event.task, max))}"
            is SubCaseFinishedEvent -> {
                val error = event.errorType?.let { " · $it" }.orEmpty()
                "Sub-case finished · ${event.agentName} · `${event.subCaseId}` · ${event.outcome}$error" to
                    "- Delegation: `${event.delegationId}`, call id `${event.toolRequestId}`"
            }
            is CaseStatusEvent -> "Status · ${event.status}" to null
            is IntentionGeneratedEvent ->
                "Intention${if (event.isFailedIntention) " (failed)" else ""} · ${event.toolName}" to text(event.intention, max)
            is ToolSelectedEvent -> "Tool selected · ${event.toolName}" to null

            // Transient events are never stored; they only reach a timeline built from a live stream.
            is TextChunkEvent -> "Text chunk (transient)" to text(event.chunk, max)
            is ThinkingEvent -> "Thinking (transient)" to null
            is CaseUpdatedEvent -> "Case updated (transient)" to event.title?.let { "New title: $it" }
            is MessageDeletedEvent -> "Message deleted (transient) · `${event.messageId}`" to "Removed events: ${event.deletedEventIds}"
        }

    private fun agentFinished(event: AgentFinishedEvent): String? =
        buildList {
            event.llmUsage?.let {
                val cost = it.estimatedCostUsd?.let { usd -> ", ~$usd USD" }.orEmpty()
                add(
                    "- Usage: ${it.inputTokens} in, ${it.outputTokens} out, ${it.cacheReadTokens} cache read, " +
                        "${it.cacheWriteTokens} cache write$cost",
                )
            }
            if (event.contextTokens != null || event.contextWindow != null) {
                val used = event.contextTokens?.let { "$it tokens" } ?: "unknown"
                val window = event.contextWindow?.let { "$it tokens" } ?: "unknown"
                add("- Context: $used used, window $window")
            }
            event.maxIterationsReached?.let { add("- **Stopped at the tool round limit ($it)**") }
        }.takeIf { it.isNotEmpty() }?.joinToString("\n")

    private fun model(
        provider: String?,
        model: String?,
    ): String =
        when {
            provider != null && model != null -> " · $provider/$model"
            model != null -> " · $model"
            else -> ""
        }

    private fun messageText(content: List<MessageContent>): String =
        content.joinToString("\n") {
            when (it) {
                is MessageContent.Text -> it.content
                is MessageContent.Image -> "[image ${it.mimeType}${it.width?.let { w -> " ${w}x${it.height}" }.orEmpty()}]"
                is MessageContent.Audio -> "[audio ${it.path}]"
                is MessageContent.Annotation -> it.promptText()
            }
        }

    private fun contentText(content: MessageContent): String = messageText(listOf(content))

    /** [text] when it fits in [max] characters, otherwise its start and how much was left out. */
    internal fun cut(
        text: String,
        max: Int,
    ): String =
        if (text.length <= max) {
            text
        } else {
            text.take(max) + "\n[… ${text.length - max} more characters, full text in events.jsonl]"
        }

    /**
     * Free text (a message, a warning) as the timeline shows it: cut to [max] characters and fenced, so that its own
     * Markdown (a heading, a code block left open by the cut) can never change the structure of the timeline.
     */
    private fun text(
        text: String,
        max: Int,
    ): String = fence(cut(text, max), "text")

    /** [text] in a code fence longer than any run of backticks it contains, so it can never close the fence early. */
    internal fun fence(
        text: String,
        language: String,
    ): String {
        val longestRun = Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0
        val ticks = "`".repeat(maxOf(3, longestRun + 1))
        return "$ticks$language\n$text\n$ticks"
    }

    private fun quote(text: String): String = text.lines().joinToString("\n") { "> $it".trimEnd() }
}
