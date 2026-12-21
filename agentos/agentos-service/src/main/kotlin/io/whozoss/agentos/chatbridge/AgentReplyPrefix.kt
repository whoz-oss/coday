package io.whozoss.agentos.chatbridge

import java.text.Normalizer

/**
 * The `[AgentName] ` that opens a reply an agent wrote. Pure, the ONLY place a prefix is built; never applied to a text AgentOS
 * writes itself. The admin-set name is sanitised by a whitelist so that it cannot open a link, a mention, emphasis or a second
 * prefix; a missing or empty result gives NO prefix. Idempotent: a text already starting with the same `[name]` is returned as is.
 * Rules: `agentos/docs/chat-bridge.md`, "Agent name prefix".
 */
object AgentReplyPrefix {
    const val MAX_NAME_LENGTH = 64

    private val SAFE_PUNCTUATION = "-_.()&'+,!?#%=".map { it.code }.toSet()

    /** Letters that draw nothing: a name made of them would read as `[ㅤ]`. */
    private val INVISIBLE_LETTERS = setOf(0x115F, 0x1160, 0x3164, 0xFFA0)

    private val SPACES = Regex(" {2,}")

    private val UNDERSCORES = Regex("_{2,}")

    private val SEPARATORS = " \t\n\r"

    /** [agentName] made safe to put between brackets, or null when nothing is left. */
    fun sanitise(agentName: String?): String? {
        val kept = StringBuilder()
        var markAllowed = false
        Normalizer.normalize(agentName.orEmpty(), Normalizer.Form.NFC).codePoints().forEach { cp ->
            when {
                Character.isWhitespace(cp) || Character.isSpaceChar(cp) -> {
                    kept.append(' ')
                    markAllowed = false
                }

                cp in INVISIBLE_LETTERS -> Unit
                isMark(cp) -> if (markAllowed) kept.appendCodePoint(cp)
                Character.isLetter(cp) || isNumber(cp) -> {
                    kept.appendCodePoint(cp)
                    markAllowed = true
                }

                cp in SAFE_PUNCTUATION -> {
                    kept.appendCodePoint(cp)
                    markAllowed = false
                }
            }
        }
        val name = kept.toString().replace(SPACES, " ").replace(UNDERSCORES, "_").trim()
        return cut(name).trimEnd().takeIf { it.isNotEmpty() }
    }

    /** `[Name] ` followed by [text], or [text] as it is when the name is unknown, the text blank or already prefixed. */
    fun apply(
        agentName: String?,
        text: String,
    ): String {
        val name = sanitise(agentName)
        return when {
            name == null || text.isBlank() || isPrefixed(name, text) -> text
            else -> "[$name] $text"
        }
    }

    /** The text opens with `[name]` as a token of its own: followed by a separator, or by nothing. `[Astra]x` is not it. */
    private fun isPrefixed(
        name: String,
        text: String,
    ): Boolean {
        val prefix = "[$name]"
        return text.startsWith(prefix) && (text.length == prefix.length || text[prefix.length] in SEPARATORS)
    }

    private fun isNumber(cp: Int): Boolean =
        when (Character.getType(cp).toByte()) {
            Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
            else -> false
        }

    /** A mark is kept only right after a kept letter, number or mark: a leading one would combine with the `[` around the name. */
    private fun isMark(cp: Int): Boolean =
        when (Character.getType(cp).toByte()) {
            Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
            else -> false
        }

    /** At most [MAX_NAME_LENGTH] code points, never inside a surrogate pair; a mark may be parted from its base. */
    private fun cut(name: String): String =
        when {
            name.codePointCount(0, name.length) <= MAX_NAME_LENGTH -> name
            else -> name.substring(0, name.offsetByCodePoints(0, MAX_NAME_LENGTH))
        }
}
