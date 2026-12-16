package io.whozoss.agentos.chatbridge

import java.util.UUID

/**
 * The persistent identity of a chat conversation, and the id of the message it stores. Pure.
 *
 * **The key format is a persistent contract**: stored in `Case.externalThreadId` and compared whole, by equality. Its meaning must
 * never change once cases carry it: `chat-bridge:<CHANNEL>` or `chat-bridge:<CHANNEL>:<thread>`. `<CHANNEL>` is
 * `conversation.channel` when it matches [CHANNEL], else [UNKNOWN_CHANNEL]; an invalid thread is [Invalid], never merged into the
 * channel conversation.
 */
object ChatBridgeThreadKey {
    const val PREFIX = "chat-bridge"
    const val UNKNOWN_CHANNEL = "UNKNOWN"
    const val MAX_THREAD_LENGTH = 256

    private val CHANNEL = Regex("^[A-Za-z0-9_]{1,32}$")

    sealed interface Result

    /** [value] is the stored key, [channel] its channel part. */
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

    /** `chat-bridge:<CHANNEL>:`, the start of every key with a thread in [channel]. */
    fun channelPrefix(channel: String): String = "$PREFIX:$channel:"

    /**
     * The key of a top-level message that is its own conversation: the part of [messageId] after its last `/` as a thread of
     * [channel]; null when that part is no valid thread (the caller keeps the channel conversation).
     */
    fun ofMessage(
        channel: String,
        messageId: String?,
    ): Key? = messageId?.let { of(channel, it.substringAfterLast('/')) as? Key }

    private fun isValidThread(thread: String): Boolean =
        thread.isNotBlank() &&
            thread.length <= MAX_THREAD_LENGTH &&
            thread.none { it.isWhitespace() || it.isISOControl() || Character.isSpaceChar(it) }

    /** Underscored upper-case names read as words (`GOOGLE_CHAT` reads `Google Chat`); the unknown channel reads `Chat`. */
    fun displayName(channel: String): String =
        when (channel) {
            UNKNOWN_CHANNEL -> "Chat"
            else -> channel.split('_').filter { it.isNotEmpty() }.joinToString(" ") { it.lowercase().replaceFirstChar(Char::titlecase) }
        }

    /** The id of the message a bridge event is stored as: stable across restarts and scoped to the tenant, so a replay finds it again. */
    fun messageEventId(
        tenantId: String,
        eventId: String,
    ): UUID = UUID.nameUUIDFromBytes("$PREFIX:$tenantId:$eventId".toByteArray(Charsets.UTF_8))
}
