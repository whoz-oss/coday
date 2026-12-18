package io.whozoss.agentos.chatbridge

import io.whozoss.agentos.caseEvent.effectiveConversation
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus

/** What a case ended up with once its first turn handed back: the one thing posted for the event. */
sealed interface Outcome {
    data class Answer(
        val markdown: String,
    ) : Outcome

    /** The agent waits for the user; never answered through the bridge. [markdown] is null when the agent wrote no wording. */
    data class Question(
        val markdown: String?,
    ) : Outcome

    /** Error, killed, or ended without any message of the agent. */
    data object Failed : Outcome

    /**
     * Held at its cost threshold, waiting for a human decision on the web; noticed within a few seconds, not at once.
     * Known limits (details in `agentos/docs/chat-bridge.md`): a held run has no timeout and keeps its case RUNNING until
     * someone continues or stops it on the web, the bridge does not stop it; its confirmation cannot yet be forwarded to
     * the chat; a new message starts a new case with the same threshold; a restart's effect is unverified; a hold that
     * starts in the last slice before the watch times out reads as [StillRunning].
     */
    data object CostLimit : Outcome

    /** The watch ended while the agent was still working; the case goes on, on the web. */
    data object StillRunning : Outcome
}

/**
 * Decides the [Outcome] of a case from its [status] and [events]. Pure.
 *
 * ERROR and KILLED are [Outcome.Failed]. IDLE means the turn handed back, and the events after the last user message
 * decide, in this order: an unresolved confirmation, then an unanswered question (both are questions), then the last
 * agent message with text, and with none the case is [Outcome.Failed]: the user is never left without a word. Any other
 * status is still running: [Outcome.CostLimit] if [costPaused], else [Outcome.StillRunning].
 */
internal fun decideOutcome(
    status: CaseStatus,
    events: List<CaseEvent>,
    costPaused: Boolean = false,
): Outcome =
    when {
        status.isTerminal() -> Outcome.Failed
        status == CaseStatus.IDLE -> outcomeOfHandedBackTurn(events)
        costPaused -> Outcome.CostLimit
        else -> Outcome.StillRunning
    }

private fun outcomeOfHandedBackTurn(events: List<CaseEvent>): Outcome {
    val log = events.effectiveConversation()
    val lastUserMessage = log.indexOfLast { it is MessageEvent && it.actor.role == ActorRole.USER && it.startsAgentTurn }
    val turn = log.drop(lastUserMessage + 1)

    val resolvedConfirmations = log.filterIsInstance<ConfirmationResolvedEvent>().map { it.pendingEventId }.toSet()
    val answeredQuestions = log.filterIsInstance<AnswerEvent>().map { it.questionId }.toSet()
    val lastAgentMessage = turn.indexOfLast { it.isAgentMessage() }

    val pendingAt = turn.indexOfLast { it is PendingConfirmationEvent && it.id !in resolvedConfirmations }
    val question =
        turn
            .withIndex()
            .lastOrNull { (index, event) -> event is QuestionEvent && event.id !in answeredQuestions && index > lastAgentMessage }
            ?.value as? QuestionEvent

    return when {
        pendingAt >= 0 -> {
            val wording = turn.drop(pendingAt + 1).firstOrNull { it.isAgentMessage() }?.let(::textOf)
            Outcome.Question(wording)
        }

        question != null -> Outcome.Question(renderQuestion(question))

        else ->
            turn
                .filter { it.isAgentMessage() }
                .mapNotNull(::textOf)
                .lastOrNull()
                ?.let { Outcome.Answer(it) }
                ?: Outcome.Failed
    }
}

private fun CaseEvent.isAgentMessage(): Boolean = this is MessageEvent && actor.role == ActorRole.AGENT

/** The text parts of a message, or null when it has none: audio, images and comments are not sent. */
private fun textOf(event: CaseEvent): String? =
    (event as? MessageEvent)
        ?.content
        ?.filterIsInstance<MessageContent.Text>()
        ?.joinToString("\n") { it.content }
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

private fun renderQuestion(question: QuestionEvent): String {
    val options = question.options.orEmpty().filter { it.isNotBlank() }
    return when {
        options.isEmpty() -> question.question.trim()
        else -> question.question.trim() + "\n\n" + options.joinToString("\n") { "- $it" }
    }
}
