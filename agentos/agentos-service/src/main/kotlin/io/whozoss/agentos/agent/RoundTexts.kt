package io.whozoss.agentos.agent

/**
 * The texts the model wrote before its tool calls during one run, one per model response that wrote any.
 *
 * The text of a run streams as one: [AgentSimple] stores it whole as the agent's message, after the tool calls that
 * interrupted it. Run together, the last words of a response and the first of the next one are glued (`Let me look.Done.`)
 * and the message is hard to read. A tool call between two texts is therefore marked by [SEPARATOR] in the stream, unless
 * the text before it already ends on a line break. This class is the single place of that rule, shared by the stream
 * ([separatorBefore]) and by the replay of a past turn ([join], [withoutRepeatedStart]): the replay gives back to the
 * model, in the assistant message of each response, the text it wrote, and must leave out of the stored message what that
 * message repeats at its start.
 */
internal class RoundTexts {
    private val texts = mutableListOf<String>()

    /** Records the text of one model response. A response that wrote none is not a round of text. */
    fun add(text: String) {
        if (text.isNotEmpty()) texts += text
    }

    fun clear() = texts.clear()

    /**
     * [message] without the recorded texts it repeats at its start (and without the separator that follows them), which
     * is empty when it is made only of them. A message that does not start with them is returned whole.
     *
     * A message stored before the texts were separated repeats them glued together: it is recognised too.
     */
    fun withoutRepeatedStart(message: String): String {
        val separated = join(texts)
        val glued = texts.joinToString("")
        return when {
            texts.isEmpty() -> message
            message.startsWith(separated) -> message.removePrefix(separated).removePrefix(separatorBefore(separated))
            message.startsWith(glued) -> message.removePrefix(glued)
            else -> message
        }
    }

    companion object {
        /** Paragraph break between the texts of two model responses. */
        const val SEPARATOR = "\n\n"

        /** What goes between [streamed], the text so far, and the text of the next model response. */
        fun separatorBefore(streamed: CharSequence): String =
            when {
                streamed.isEmpty() || streamed.endsWith('\n') -> ""
                else -> SEPARATOR
            }

        /** The [texts] of successive model responses as the stream carries them. */
        fun join(texts: List<String>): String =
            buildString {
                texts.forEach {
                    append(separatorBefore(this))
                    append(it)
                }
            }
    }
}
