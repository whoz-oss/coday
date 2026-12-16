package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import java.util.UUID

/**
 * What a chat bridge message may do to a case, from its WHOLE log. Pure. [Blocked]: an unresolved confirmation, an unanswered
 * choice or OAuth question, or a free-text question addressed to ANOTHER user (settled on the web only). [AnswerTo]: the latest
 * unanswered free-text question for [userId] or nobody. Otherwise [Open]: a new turn.
 */
object TurnGuard {
    sealed interface Verdict

    data object Open : Verdict

    /** The message answers [question]. */
    data class AnswerTo(
        val question: QuestionEvent,
    ) : Verdict

    /** Nothing may be added. [text] is what to show the user (null when none), [agentName] its author (null when unknown). */
    data class Blocked(
        val reason: Reason,
        val text: String?,
        val agentName: String? = null,
    ) : Verdict

    enum class Reason { CONFIRMATION, CHOICE, OAUTH, OTHER_USER }

    fun check(
        events: List<CaseEvent>,
        userId: UUID?,
    ): Verdict {
        val resolved = events.filterIsInstance<ConfirmationResolvedEvent>().map { it.pendingEventId }.toSet()
        val answered = events.filterIsInstance<AnswerEvent>().map { it.questionId }.toSet()
        val pending = events.withIndex().firstOrNull { (_, e) -> e is PendingConfirmationEvent && e.id !in resolved }
        val unanswered = events.filterIsInstance<QuestionEvent>().filter { it.id !in answered }
        val choice = unanswered.firstOrNull { it.questionType != QuestionType.FREE_TEXT }
        val freeText = unanswered.filter { it.questionType == QuestionType.FREE_TEXT }
        val ofOther = freeText.firstOrNull { it.userId != null && it.userId != userId }

        return when {
            pending != null -> wordingAfter(events, pending.index).let { Blocked(Reason.CONFIRMATION, it?.first, it?.second) }
            choice?.questionType == QuestionType.OAUTH_AUTHORIZE -> Blocked(Reason.OAUTH, null)
            choice != null -> Blocked(Reason.CHOICE, render(choice), choice.agentName)
            ofOther != null -> Blocked(Reason.OTHER_USER, render(ofOther), ofOther.agentName)
            freeText.isNotEmpty() -> AnswerTo(freeText.last())
            else -> Open
        }
    }

    /** The question, then its options as a list. */
    fun render(question: QuestionEvent): String {
        val options = question.options.orEmpty().filter { it.isNotBlank() }
        return when {
            options.isEmpty() -> question.question.trim()
            else -> question.question.trim() + "\n\n" + options.joinToString("\n") { "- $it" }
        }
    }

    /** The text the agent wrote after a confirmation was requested, in that turn, with its author; null when none. */
    private fun wordingAfter(
        events: List<CaseEvent>,
        pendingIndex: Int,
    ): Pair<String, String>? {
        val message =
            events
                .drop(pendingIndex + 1)
                .takeWhile { !(it is MessageEvent && it.actor.role == ActorRole.USER) }
                .firstOrNull { it is MessageEvent && it.actor.role == ActorRole.AGENT } as? MessageEvent
        val text =
            message
                ?.content
                ?.filterIsInstance<MessageContent.Text>()
                ?.joinToString("\n") { it.content }
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        return text?.let { it to message.actor.displayName }
    }
}
