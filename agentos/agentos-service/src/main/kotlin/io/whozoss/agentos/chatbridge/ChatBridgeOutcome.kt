package io.whozoss.agentos.chatbridge

import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import java.util.UUID

/** What a turn ended with: the one thing posted for the event. */
sealed interface Outcome {
    data class Answer(
        val markdown: String,
        val agentName: String? = null,
    ) : Outcome

    /** The agent waits for the user. [markdown] is null when the agent wrote no wording. */
    data class Question(
        val markdown: String?,
        val agentName: String? = null,
    ) : Outcome

    data object Authorization : Outcome

    /** Error, killed, or ended without any message of the agent. */
    data object Failed : Outcome

    /**
     * Held at its cost threshold, waiting for a human decision on the web; noticed within a few seconds, not at once.
     * Known limits (details in `agentos/docs/chat-bridge.md`): a held run has no timeout and keeps its case RUNNING until
     * someone continues or stops it on the web, the bridge does not stop it; its confirmation cannot yet be forwarded to
     * the chat; a restart's effect is unverified; a hold that starts in the last slice before the watch times out reads
     * as [StillRunning].
     */
    data object CostLimit : Outcome

    /** The watch ended while the agent was still working; the case goes on, on the web. */
    data object StillRunning : Outcome

    data object Busy : Outcome

    data object CannotContinue : Outcome
}

internal sealed interface PendingInput {
    data object Open : PendingInput

    data class AnswerTo(
        val question: QuestionEvent,
    ) : PendingInput

    data class Blocked(
        val question: Outcome.Question,
    ) : PendingInput
}

/**
 * Decides the [Outcome] of a case from its [status] and [events]. Pure.
 *
 * ERROR and KILLED are [Outcome.Failed]. IDLE means the turn handed back, and the events after the last user message
 * or answer decide, in this order: an unresolved confirmation, then an unanswered question (both are questions, an OAuth
 * one is [Outcome.Authorization]), then the last agent message with text, and with none the case is [Outcome.Failed]:
 * the user is never left without a word. Any other status is still running: [Outcome.CostLimit] if [costPaused], else
 * [Outcome.StillRunning].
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
    val turn = turnOf(events)
    val question = unansweredQuestions(events, turn).lastOrNull()

    return confirmationQuestion(events, turn)
        ?: question?.let { if (it.questionType == QuestionType.OAUTH_AUTHORIZE) Outcome.Authorization else it.asOutcome() }
        ?: turn
            .filter { it.isAgentMessage() }
            .mapNotNull { event -> textOf(event)?.let { Outcome.Answer(it, authorOf(event)) } }
            .lastOrNull()
        ?: Outcome.Failed
}

/**
 * What a new message of [userId] meets in [events], the log of its conversation's case. Pure.
 *
 * A confirmation unresolved anywhere in the log, a choice question unanswered since the user's last turn, and a
 * free-text question addressed to someone else block. A free-text question for this user or nobody is answered by the
 * message. A stale question, and an OAuth one (its flow ends with the run), never block.
 */
internal fun classifyPendingInput(
    events: List<CaseEvent>,
    userId: UUID,
): PendingInput {
    val turn = turnOf(events)
    val confirmation = confirmationQuestion(events, events)
    val question = unansweredQuestions(events, turn).lastOrNull { it.questionType != QuestionType.OAUTH_AUTHORIZE }
    return when {
        confirmation != null -> PendingInput.Blocked(confirmation)
        question == null -> PendingInput.Open
        question.questionType == QuestionType.FREE_TEXT && (question.userId == null || question.userId == userId) ->
            PendingInput.AnswerTo(question)
        else -> PendingInput.Blocked(question.asOutcome())
    }
}

private fun turnOf(events: List<CaseEvent>): List<CaseEvent> =
    events.drop(
        events.indexOfLast { (it is MessageEvent && it.actor.role == ActorRole.USER) || (it is AnswerEvent && it.actor.role == ActorRole.USER) } + 1,
    )

private fun unansweredQuestions(
    log: List<CaseEvent>,
    turn: List<CaseEvent>,
): List<QuestionEvent> {
    val answered = log.filterIsInstance<AnswerEvent>().map { it.questionId }.toSet()
    val lastAgentMessage = turn.indexOfLast { it.isAgentMessage() }
    return turn.withIndex().filter { (index, event) -> event is QuestionEvent && event.id !in answered && index > lastAgentMessage }.map { it.value as QuestionEvent }
}

private fun confirmationQuestion(
    log: List<CaseEvent>,
    scope: List<CaseEvent>,
): Outcome.Question? {
    val resolved = log.filterIsInstance<ConfirmationResolvedEvent>().map { it.pendingEventId }.toSet()
    val pendingAt = scope.indexOfLast { it is PendingConfirmationEvent && it.id !in resolved }
    if (pendingAt < 0) return null
    val wording = scope.drop(pendingAt + 1).firstOrNull { it.isAgentMessage() }
    return Outcome.Question(wording?.let(::textOf), wording?.let(::authorOf))
}

private fun QuestionEvent.asOutcome() = Outcome.Question(renderQuestion(this), agentName)

private fun authorOf(event: CaseEvent): String? = (event as? MessageEvent)?.actor?.displayName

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
