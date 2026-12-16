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

    private val REPEATED_UNDERSCORES = Regex("_{2,}")

    private val SEPARATORS = " \t\n\r"

    /** [agentName] made safe to put between brackets, or null when nothing is left. */
    fun sanitise(agentName: String?): String? {
        val kept = StringBuilder()
        var pendingSpace = false
        var markAllowed = false
        Normalizer.normalize(agentName.orEmpty(), Normalizer.Form.NFC).codePoints().forEach { cp ->
            when {
                Character.isWhitespace(cp) || Character.isSpaceChar(cp) -> {
                    pendingSpace = kept.isNotEmpty()
                    markAllowed = false
                }

                isMark(cp) -> if (markAllowed && !pendingSpace && !isInvisibleMark(cp)) kept.appendCodePoint(cp)

                Character.isLetter(cp) && cp !in INVISIBLE_LETTERS || Character.isDigit(cp) -> {
                    appendPendingSpace(kept, pendingSpace)
                    pendingSpace = false
                    kept.appendCodePoint(cp)
                    markAllowed = true
                }

                cp in SAFE_PUNCTUATION -> {
                    appendPendingSpace(kept, pendingSpace)
                    pendingSpace = false
                    kept.appendCodePoint(cp)
                    markAllowed = false
                }
                // Anything else is dropped without leaving a gap, and without breaking the mark of the letter before it.
            }
        }
        return bound(kept.toString().replace(REPEATED_UNDERSCORES, "_")).trim().takeIf { it.isNotEmpty() }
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

    private fun appendPendingSpace(
        kept: StringBuilder,
        pendingSpace: Boolean,
    ) {
        if (pendingSpace) kept.append(' ')
    }

    private fun isMark(cp: Int): Boolean =
        Character.getType(cp).let {
            it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() || it == Character.ENCLOSING_MARK.toInt()
        }

    /** Marks that draw nothing: variation selectors and the combining grapheme joiner. */
    private fun isInvisibleMark(cp: Int): Boolean =
        cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF || cp in 0x180B..0x180D || cp == 0x180F || cp == 0x034F

    /**
     * At most [MAX_NAME_LENGTH] code points. If the cut would fall between a letter and its marks, the whole cluster goes, so that
     * no mark is left without its base and none is split from it.
     */
    private fun bound(name: String): String {
        val count = name.codePointCount(0, name.length)
        return when {
            count <= MAX_NAME_LENGTH -> name
            else -> {
                val end = name.offsetByCodePoints(0, MAX_NAME_LENGTH)
                when {
                    !isMark(name.codePointAt(end)) -> name.substring(0, end)
                    else -> name.substring(0, startOfLastCluster(name, end))
                }
            }
        }
    }

    private fun startOfLastCluster(
        name: String,
        end: Int,
    ): Int {
        var start = end
        while (start > 0 && isMark(name.codePointBefore(start))) start -= Character.charCount(name.codePointBefore(start))
        if (start > 0) start -= Character.charCount(name.codePointBefore(start))
        return start
    }
}
