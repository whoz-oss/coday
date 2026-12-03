package io.whozoss.agentos.chatbridge

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude

/**
 * A chat event posted by the bridge, reduced to what AgentOS reads; unknown fields are ignored.
 *
 * No field for a callback URL, a namespace or an agent: they come from [ChatBridgeProperties] only, so nothing in a
 * request can redirect an answer or choose where a case is created.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ChatBridgeEvent(
    /** What the answer is routed with. */
    val eventId: String? = null,
    /** `MESSAGE`, `ACTION`, `WELCOME`, `FEEDBACK` or `DELIVERY`. Only `MESSAGE` starts a case. */
    val type: String? = null,
    val identity: Identity? = null,
    val input: Input? = null,
) {
    /** The email is the only thing used to find the user. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Identity(
        val email: String? = null,
    )

    /** Only a `TEXT` input is answered. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Input(
        val type: String? = null,
        val text: String? = null,
    )

    /** Anything but a text message is acknowledged and dropped. */
    fun isTextMessage(): Boolean {
        val text = input?.takeIf { it.type == INPUT_TYPE_TEXT }?.text
        return type == TYPE_MESSAGE && !text.isNullOrBlank()
    }

    companion object {
        const val TYPE_MESSAGE = "MESSAGE"
        const val INPUT_TYPE_TEXT = "TEXT"
    }
}

/** The answer posted back for one event: one part, `sequence` 0 and `last` true. */
data class AnswerCallback(
    val eventId: String,
    val sequence: Int = 0,
    val last: Boolean = true,
    val answers: List<Answer>,
) {
    /** [answerId] is the case id; a refusal sent before any case exists has none. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    data class Answer(
        val answerId: String? = null,
        val markdown: String,
    )
}

/** A bridge-supplied id made safe for a log line: bounded and reduced to characters that cannot forge another line. */
internal fun loggableId(value: String?): String = value.orEmpty().take(MAX_LOGGED_ID_LENGTH).filter { it.isLetterOrDigit() || it in "-_:." }

private const val MAX_LOGGED_ID_LENGTH = 64
