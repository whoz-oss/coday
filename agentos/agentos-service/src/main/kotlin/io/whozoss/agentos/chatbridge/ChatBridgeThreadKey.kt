package io.whozoss.agentos.chatbridge

import java.util.UUID

/**
 * The persistent identity of a chat conversation, and the id of the message it stores. Pure.
 *
 * **The key format is a persistent contract**: it is stored in `Case.externalThreadId` and compared whole, by equality,
 * never as a prefix. Its meaning must never change once cases carry it.
 * - no thread: `chat-bridge:<CHANNEL>`
 * - with a thread: `chat-bridge:<CHANNEL>:<thread>`
 *
 * `<CHANNEL>` is `conversation.channel` only when it matches [CHANNEL] (letters, digits, underscore: no `:`), else the
 * literal [UNKNOWN_CHANNEL]. The thread is opaque but must be non-blank, at most [MAX_THREAD_LENGTH] characters, without
 * control character or whitespace; an invalid one is [Invalid], never merged into the channel conversation.
 */
object ChatBridgeThreadKey {
    const val PREFIX = "chat-bridge"
    const val UNKNOWN_CHANNEL = "UNKNOWN"
    const val MAX_THREAD_LENGTH = 256

    private val CHANNEL = Regex("^[A-Za-z0-9_]{1,32}$")

    sealed interface Result

    /** [value] is the stored key; [channel] the channel part of it; [hasThread] whether it names a thread. */
    data class Key(
        val value: String,
        val channel: String,
        val hasThread: Boolean,
    ) : Result

    data object Invalid : Result

    fun of(
        channel: String?,
        threadId: String?,
    ): Result {
        val channelPart = channel?.takeIf { CHANNEL.matches(it) } ?: UNKNOWN_CHANNEL
        return when {
            threadId == null -> Key("$PREFIX:$channelPart", channelPart, hasThread = false)
            isValidThread(threadId) -> Key("$PREFIX:$channelPart:$threadId", channelPart, hasThread = true)
            else -> Invalid
        }
    }

    /** A Slack message timestamp: ten digits, a dot, six digits. */
    private val SLACK_TS = Regex("^\\d{10}\\.\\d{6}$")

    /** The part of a Slack `input.messageId` (`<conversationId>/<ts>`) after its LAST `/`, when it is a well-formed timestamp. */
    fun slackTimestamp(messageId: String?): String? =
        messageId?.substringAfterLast('/')?.takeIf { SLACK_TS.matches(it) }

    /**
     * The key of a top-level Slack message that is its own conversation: `chat-bridge:SLACK:<ts>`. It has the shape of a thread key
     * (so the title stays the default and the usual naming applies) and is compared whole like any other key. Null when
     * [messageId] has no well-formed timestamp: the caller falls back to the channel conversation.
     */
    fun slackMessage(messageId: String?): Key? =
        slackTimestamp(messageId)?.let { Key("$PREFIX:SLACK:$it", "SLACK", hasThread = true) }

    /** The prefix every `chat-bridge:SLACK:<ts>` key starts with: what the candidates of a reply under a bot message are looked up by. */
    const val SLACK_MESSAGE_KEY_PREFIX = "$PREFIX:SLACK:"

    /** The exact shape of `chat-bridge:SLACK:<ts>`, as a regular expression fully matched (Java and Cypher syntax alike). */
    const val SLACK_MESSAGE_KEY_PATTERN = "chat-bridge:SLACK:\\d{10}\\.\\d{6}"

    private fun isValidThread(thread: String): Boolean =
        thread.isNotBlank() &&
            thread.length <= MAX_THREAD_LENGTH &&
            thread.none { it.isWhitespace() || it.isISOControl() || Character.isSpaceChar(it) }

    /** `GOOGLE_CHAT` reads `Google Chat`, `SLACK` reads `Slack`; the unknown channel reads `Chat`. */
    fun displayName(channel: String): String =
        when (channel) {
            UNKNOWN_CHANNEL -> "Chat"
            else -> channel.split('_').filter { it.isNotEmpty() }.joinToString(" ") { it.lowercase().replaceFirstChar(Char::titlecase) }
        }

    /**
     * The id of the user message (or answer) a bridge event is stored as, stable across restarts and scoped to the tenant:
     * a replayed event finds its own message again.
     */
    fun messageEventId(
        tenantId: String,
        eventId: String,
    ): UUID = UUID.nameUUIDFromBytes("$PREFIX:$tenantId:$eventId".toByteArray(Charsets.UTF_8))
}
