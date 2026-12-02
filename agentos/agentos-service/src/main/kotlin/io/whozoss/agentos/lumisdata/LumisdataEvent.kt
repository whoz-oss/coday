package io.whozoss.agentos.lumisdata

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude

/**
 * A chat event posted by the Lumisdata bridge, reduced to what AgentOS reads: every other field of the contract is
 * ignored, and an unknown one never fails the parsing.
 *
 * Deliberately has no field for a callback URL, a namespace or an agent: they come from [LumisdataProperties] only, so
 * nothing a request says can redirect an answer or choose where a case is created.
 *
 * `conversation.conversationId` is not read either: the bridge keeps the conversation and routes our answer with the
 * [eventId].
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class LumisdataEvent(
    /** Identifies the event, and is what the answer is routed with. */
    val eventId: String? = null,
    /** `MESSAGE`, `ACTION`, `WELCOME`, `FEEDBACK` or `DELIVERY`. Only `MESSAGE` starts a case. */
    val type: String? = null,
    val identity: Identity? = null,
    val input: Input? = null,
) {
    /** Who wrote. The email is the only thing used to find the user. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Identity(
        val email: String? = null,
    )

    /** What was written. Only a `TEXT` input is answered. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Input(
        val type: String? = null,
        val text: String? = null,
    )

    /** Whether this event is a text message that deserves an answer: anything else is acknowledged and dropped. */
    fun isTextMessage(): Boolean {
        val text = input?.takeIf { it.type == INPUT_TYPE_TEXT }?.text
        return type == TYPE_MESSAGE && !text.isNullOrBlank()
    }

    companion object {
        const val TYPE_MESSAGE = "MESSAGE"
        const val INPUT_TYPE_TEXT = "TEXT"
    }
}

/** The answer posted back to the bridge for one event. A single part is enough: `sequence` 0 and `last` true. */
data class AnswerCallback(
    val eventId: String,
    val sequence: Int = 0,
    val last: Boolean = true,
    val answers: List<Answer>,
) {
    /** [answerId] is the id of the case when there is one: a refusal sent before any case exists carries none. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    data class Answer(
        val answerId: String? = null,
        val markdown: String,
    )
}

/**
 * A bridge-supplied identifier made safe to put in a log line: bounded, and reduced to characters that cannot forge
 * another line. Never log anything else of a request.
 */
internal fun loggableId(value: String?): String = value.orEmpty().take(MAX_LOGGED_ID_LENGTH).filter { it.isLetterOrDigit() || it in "-_:." }

private const val MAX_LOGGED_ID_LENGTH = 64
