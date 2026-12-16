package io.whozoss.agentos.chatbridge

import io.whozoss.agentos.caseFlow.TurnGuard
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

/** What a case ended up with once its first turn handed back: the one thing posted for the event. */
sealed interface Outcome {
    /** What the agent answered; [agentName] is its author, null when unknown: see [AgentReplyPrefix]. */
    data class Answer(
        val markdown: String,
        val agentName: String? = null,
    ) : Outcome

    /**
     * The agent waits for the user; never answered through the bridge. [markdown] is null when the agent wrote no wording, and
     * [agentName] is the author of that wording (null without wording, or when unknown).
     */
    data class Question(
        val markdown: String?,
        val agentName: String? = null,
    ) : Outcome

    /** Error, killed, or ended without any message of the agent. */
    data object Failed : Outcome

    /**
     * Held at its cost threshold, waiting for a human decision on the web; noticed within a few seconds, not at once.
     * Known limits (details in `agentos/docs/chat-bridge.md`): a held run has no timeout and keeps its case RUNNING until
     * someone continues or stops it on the web, the bridge does not stop it; its confirmation cannot yet be forwarded to
     * the chat; while it is held, every message of the conversation gets the cost-limit text and adds nothing; a restart's
     * effect is unverified; a hold that starts in the last slice before the watch times out reads as [StillRunning].
     */
    data object CostLimit : Outcome

    /** The watch ended while the agent was still working; the case goes on, on the web. */
    data object StillRunning : Outcome

    /**
     * The agent waits for an authorization (OAuth). Its authorization URL carries the state and the PKCE challenge of the flow:
     * it is never part of an outcome, and never posted.
     */
    data object Authorization : Outcome

    /** A turn of the conversation never finished and nothing runs it (a hard stop): only the web can go on. */
    data object Stuck : Outcome

    /**
     * The conversation cannot take a message and a retry would be refused again (an ended case that cannot be reopened, one whose
     * turn failed again right after, or one the service refuses): only a new conversation can go on.
     */
    data object ConversationEnded : Outcome
}

/**
 * Decides the [Outcome] of the turn that started at [anchorEventId] from its [status] and [events]. Pure.
 *
 * ERROR and KILLED are [Outcome.Failed]. IDLE means the turn handed back, and the REPLY WINDOW decides: the events after the
 * anchor up to, excluding, the next user message or answer, so that a message a person posts on the web while the turn runs
 * changes nothing. In the window, in this order: an unresolved confirmation, then an unanswered question (both are
 * questions), then the last agent message with text, and with none the case is [Outcome.Failed]: the user is never left
 * without a word. Whether a confirmation is resolved or a question answered is read from the whole log. Any other status is
 * still running: [Outcome.CostLimit] if [costPaused], else [Outcome.StillRunning].
 */
internal fun decideOutcome(
    status: CaseStatus,
    events: List<CaseEvent>,
    anchorEventId: UUID,
    costPaused: Boolean = false,
): Outcome =
    when {
        status.isTerminal() -> Outcome.Failed
        status == CaseStatus.IDLE -> outcomeOfHandedBackTurn(events, replyWindow(events, anchorEventId))
        costPaused -> Outcome.CostLimit
        else -> Outcome.StillRunning
    }

/** The events after [anchorEventId], up to the next user message or answer; empty when the anchor is not in [events]. */
internal fun replyWindow(
    events: List<CaseEvent>,
    anchorEventId: UUID,
): List<CaseEvent> {
    val start = events.indexOfFirst { it.id == anchorEventId }
    val after = if (start < 0) emptyList() else events.drop(start + 1)
    val end = after.indexOfFirst { it is AnswerEvent || (it is MessageEvent && it.actor.role == ActorRole.USER) }
    return if (end < 0) after else after.take(end)
}

private fun outcomeOfHandedBackTurn(
    log: List<CaseEvent>,
    turn: List<CaseEvent>,
): Outcome {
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
            val wording = turn.drop(pendingAt + 1).firstOrNull { it.isAgentMessage() } as? MessageEvent
            val text = wording?.let(::textOf)
            Outcome.Question(text, wording?.actor?.displayName.takeIf { text != null })
        }

        question?.questionType == QuestionType.OAUTH_AUTHORIZE -> Outcome.Authorization

        question != null -> Outcome.Question(TurnGuard.render(question), question.agentName)

        else ->
            turn
                .filterIsInstance<MessageEvent>()
                .filter { it.actor.role == ActorRole.AGENT }
                .mapNotNull { message -> textOf(message)?.let { it to message.actor.displayName } }
                .lastOrNull()
                ?.let { (text, author) -> Outcome.Answer(text, author) }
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
