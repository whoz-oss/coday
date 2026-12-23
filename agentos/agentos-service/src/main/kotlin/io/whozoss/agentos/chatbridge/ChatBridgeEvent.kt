package io.whozoss.agentos.chatbridge

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude

/**
 * A chat event posted by the bridge, reduced to what AgentOS reads; unknown fields are ignored, and so are unknown
 * values of [EventType] and [InputType]: they read as null, like a missing field, because the bridge treats any
 * status other than 202/204 as an error and may add values later. Null is never a text message.
 *
 * The namespace comes from the signed `tenant.id`. No field for a callback URL or an agent: nothing in a request can
 * redirect an answer ([ChatBridgeProperties] holds the URL) or choose the agent (the namespace decides).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ChatBridgeEvent(
    /** What the answer is routed with. */
    val eventId: String? = null,
    /** Only `MESSAGE` starts a case. */
    @JsonFormat(with = [JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_AS_NULL])
    val type: EventType? = null,
    val identity: Identity? = null,
    val input: Input? = null,
    val tenant: Tenant? = null,
    val conversation: Conversation? = null,
) {
    /** The email is the only thing used to find the user. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Identity(
        val email: String? = null,
    )

    /** The customer's External ID typed in the bridge admin, absent when the installation is not linked to one. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Tenant(
        val id: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Conversation(
        val channel: String? = null,
        val conversationId: String? = null,
        val threadId: String? = null,
        val newThreadId: String? = null,
    ) {
        /** The only bridge-aware part of the key: a reply's `threadId` equals the `newThreadId` of the message it answers. */
        fun keyParts(): List<String?>? =
            present(conversationId)?.let { listOf(present(channel), it, present(threadId) ?: present(newThreadId)) }

        fun opensThread(): Boolean = present(newThreadId) != null

        private fun present(value: String?): String? = value?.takeUnless { it.isBlank() }
    }

    /** Only a `TEXT` input is answered. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Input(
        @JsonFormat(with = [JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_AS_NULL])
        val type: InputType? = null,
        val text: String? = null,
    )

    /** Anything but a text message is acknowledged and dropped. */
    fun isTextMessage(): Boolean {
        val text = input?.takeIf { it.type == InputType.TEXT }?.text
        return type == EventType.MESSAGE && !text.isNullOrBlank()
    }

    enum class EventType {
        MESSAGE,
        ACTION,
        WELCOME,
        FEEDBACK,
        DELIVERY,
    }

    enum class InputType {
        TEXT,
        ACTION,
    }
}

/** The answer posted back for one event: one part, `sequence` 0 and `last` true. [thread] is left out when null: the bridge rejects `"thread":null`. */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class AnswerCallback(
    val eventId: String,
    val sequence: Int = 0,
    val last: Boolean = true,
    val answers: List<Answer>,
    val thread: Boolean? = null,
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
