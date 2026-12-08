package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.caseEvent.promptText
import io.whozoss.agentos.sdk.actor.ActorRole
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
import java.time.Instant

/**
 * Renders the conversation of a case as a Markdown document: the `transcript.md` that "Continue in..."
 * ([io.whozoss.agentos.caseFlow.CaseContinuationService]) leaves in the new case.
 *
 * It follows the same conversational rule as [CaseTranscriptFormatter] without technical events: messages,
 * questions, answers, warnings and errors. Tool calls and tool outputs are never part of it, since they may hold
 * data the reader of the new case, in another namespace, was not meant to get through the transcript. The `when` is
 * exhaustive over [CaseEvent] (no `else`), so that a new event type forces a decision here.
 *
 * Pure: no Spring, no clock. The events are given in the order to render, already reduced to the effective
 * conversation by the caller.
 */
object CaseTranscriptMarkdown {
    /**
     * What the transcript says about the files of the source case.
     *
     * It describes what was actually done: the transcript is rendered once the copy is over.
     */
    sealed interface TranscriptFiles {
        /** The caller did not ask for the files: the transcript says so, and that file references point to the source. */
        data object NotCopied : TranscriptFiles

        /** The files that were copied, in path order (an empty list: the source had none). */
        data class Copied(
            val files: List<CopiedFile>,
        ) : TranscriptFiles
    }

    /**
     * One file copied to the new case: its path in the source, and the path it is stored under in the new case.
     * They differ when the name was already taken by the transcript of the new case (see the service).
     */
    data class CopiedFile(
        val sourcePath: String,
        val storedPath: String,
    )

    /**
     * What the header says about the source case.
     *
     * @param link Reference to the source case (`agentos://case/<uuid>`, see [CaseReference]), which the UI renders as
     *   a link that opens the case.
     * @param guestIds Lower-case ids of the authors of the source that are guests of it; their name gets a suffix.
     * @param files What happened to the files of the source case.
     */
    data class TranscriptSource(
        val title: String,
        val namespaceName: String,
        val createdAt: Instant,
        val link: String,
        val generatedAt: Instant,
        val guestIds: Set<String> = emptySet(),
        val files: TranscriptFiles = TranscriptFiles.NotCopied,
    )

    const val FILE_NAME = "transcript.md"

    private const val NO_MESSAGES = "_No messages._"

    fun render(
        source: TranscriptSource,
        events: List<CaseEvent>,
    ): String {
        val blocks = events.mapNotNull { renderBlock(it, source.guestIds) }
        return buildString {
            append(header(source))
            append("\n\n")
            append(filesSection(source.files))
            append("\n\n")
            append(if (blocks.isEmpty()) NO_MESSAGES else blocks.joinToString("\n\n"))
            append('\n')
        }
    }

    private fun filesSection(files: TranscriptFiles): String =
        when (files) {
            is TranscriptFiles.NotCopied ->
                "> The files of the source case were not copied. " +
                    "References to files in this conversation point to the source case."
            is TranscriptFiles.Copied ->
                buildList {
                    add("## Files copied from the source case")
                    add("")
                    if (files.files.isEmpty()) {
                        add("_The source case had no files._")
                    } else {
                        files.files.forEach { add(fileBullet(it)) }
                    }
                }.joinToString("\n")
        }

    private fun fileBullet(file: CopiedFile): String =
        when (file.storedPath) {
            file.sourcePath -> "- `${file.sourcePath}`"
            else -> "- `${file.sourcePath}` (stored as `${file.storedPath}`)"
        }

    private fun header(source: TranscriptSource): String =
        listOf(
            "# Transcript of \"${source.title}\"",
            "",
            "- Source case: [${source.title}](${source.link})",
            "- Source namespace: ${source.namespaceName}",
            "- Source case created: ${source.createdAt}",
            "- Transcript generated: ${source.generatedAt}",
            "",
            "> Conversation text only. Tool calls and tool outputs are not included.",
        ).joinToString("\n")

    private fun renderBlock(
        event: CaseEvent,
        guestIds: Set<String>,
    ): String? =
        when (event) {
            is MessageEvent -> block(event, speaker(event.actor.displayName, event.actor.role, event.actor.id, guestIds), text(event.content))
            is QuestionEvent -> {
                val options = event.options?.takeIf { it.isNotEmpty() }?.joinToString(", ")?.let { "\nOptions: $it" }.orEmpty()
                block(event, "${event.agentName} (question)", event.question + options)
            }
            is AnswerEvent -> block(event, speaker(event.actor.displayName, event.actor.role, event.actor.id, guestIds), event.answer)
            is WarnEvent -> block(event, "Warning", event.message)
            is ErrorEvent -> block(event, "Error", event.message)

            // Not conversation: nothing of them reaches the transcript.
            is ToolRequestEvent,
            is ToolResponseEvent,
            is ToolSelectedEvent,
            is IntentionGeneratedEvent,
            is ThinkingEvent,
            is TextChunkEvent,
            is AgentSelectedEvent,
            is AgentRunningEvent,
            is AgentFinishedEvent,
            is CaseStatusEvent,
            is CaseUpdatedEvent,
            is MessageDeletedEvent,
            is PendingConfirmationEvent,
            is ConfirmationResolvedEvent,
            is SubCaseStartedEvent,
            is SubCaseFinishedEvent,
            -> null
        }

    private fun block(
        event: CaseEvent,
        speaker: String,
        body: String,
    ): String = "**$speaker** · ${event.timestamp}\n$body"

    /** The display name, flagged when the author is a guest of the source case (only a user can be one). */
    private fun speaker(
        displayName: String,
        role: ActorRole,
        actorId: String,
        guestIds: Set<String>,
    ): String = if (role == ActorRole.USER && actorId.lowercase() in guestIds) "$displayName (Guest)" else displayName

    private fun text(content: List<MessageContent>): String =
        content.joinToString("\n") {
            when (it) {
                is MessageContent.Text -> it.content
                is MessageContent.Image -> "[image]"
                is MessageContent.Audio -> "[audio]"
                // A comment on a passage reads as the agent reads it: the passage quoted, then the comment.
                is MessageContent.Annotation -> it.promptText()
            }
        }
}
