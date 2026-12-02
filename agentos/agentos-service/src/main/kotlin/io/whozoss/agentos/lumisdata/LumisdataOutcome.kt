package io.whozoss.agentos.lumisdata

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

/**
 * What a case ended up with, once its first turn handed back: the one thing posted to the bridge for the event.
 */
sealed interface Outcome {
    /** The agent answered: its final message, as written. */
    data class Answer(
        val markdown: String,
    ) : Outcome

    /** The agent waits for the user: a question, or a confirmation. Never answered through the bridge. */
    data class Question(
        val markdown: String,
    ) : Outcome

    /** The case ended in error, was killed, or ended without any message of the agent. */
    data object Failed : Outcome

    /** The run reached its cost threshold and waits for a human decision on the web. */
    data object CostLimit : Outcome

    /** The watch ended while the agent was still working. The case goes on, on the web. */
    data object StillRunning : Outcome
}

/**
 * Decides the [Outcome] of a case from its [status] and its [events]. Pure: no clock, no I/O, no coroutine.
 *
 * - A terminal status (ERROR, KILLED) is [Outcome.Failed].
 * - IDLE means the turn handed back: the events after the last user message are read, in this order:
 *   1. a [PendingConfirmationEvent] nobody resolved is a question, worded by the agent message that follows it;
 *   2. a [QuestionEvent] nobody answered, asked after the last agent message, is a question, its options listed;
 *   3. otherwise the last agent message that has text is the answer, its text parts only (never a tool call, a chunk or an event);
 *   4. and with no agent message at all, the case [Outcome.Failed]: the user is never left without a word.
 * - Any other status is still running: [Outcome.CostLimit] when [costPaused], [Outcome.StillRunning] otherwise.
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
            Outcome.Question(wording ?: LumisdataTexts.CONFIRMATION_FALLBACK)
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

/** The text parts of a message joined by a line break, or null when it has none: audio, images and comments are not sent. */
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
