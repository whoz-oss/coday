package io.whozoss.agentos.exchange

import java.text.Normalizer

/**
 * Cleans a user-supplied upload name into a plain ASCII name the agent tools can always reach.
 *
 * Why it exists: macOS sends screenshot names such as `Capture d'écran 2026-12-11 à 14.47.48.png` with decomposed
 * accents (`e` followed by U+0301) and a narrow no-break space (U+202F). The agent writes the visible name with
 * composed accents and regular spaces, and every agent tool resolves names byte for byte, so the file listed in the
 * exchange could not be read, moved or removed. Cleaning the name at upload, the only entry point of a user-supplied
 * name, removes the mismatch at its source. The rename is visible on purpose (#2223).
 *
 * The result is never empty, `.` or `..`, holds no path separator and no character outside printable ASCII, and is at
 * most [MAX_NAME_LENGTH] characters long. A name that is already clean is returned unchanged.
 */
object ExchangeUploadNames {
    /** Same limit as one path segment in the exchange storage. */
    private const val MAX_NAME_LENGTH = 255

    private const val FALLBACK_BASE = "file"

    private val COMBINING_MARKS = Regex("\\p{M}+")
    private val FORBIDDEN_CHARACTERS = Regex("""[/\\:*?"<>|]""")
    private val SPACE_RUNS = Regex(" +")

    /** Letters that do not decompose under NFKD, and typographic punctuation, mapped to their ASCII spelling. */
    private val SUBSTITUTIONS: Map<Int, String> =
        buildMap {
            // œ Œ æ Æ ß ø Ø ł Ł đ Đ
            put(0x0153, "oe")
            put(0x0152, "OE")
            put(0x00E6, "ae")
            put(0x00C6, "AE")
            put(0x00DF, "ss")
            put(0x00F8, "o")
            put(0x00D8, "O")
            put(0x0142, "l")
            put(0x0141, "L")
            put(0x0111, "d")
            put(0x0110, "D")
            // single quotes and primes
            listOf(0x2018, 0x2019, 0x201B, 0x2032).forEach { put(it, "'") }
            // double quotes and double primes (a double quote is then forbidden in a name, so it ends as `_`)
            listOf(0x201C, 0x201D, 0x201E, 0x2033).forEach { put(it, "\"") }
            // hyphens, dashes, horizontal bar and minus sign
            (0x2010..0x2015).forEach { put(it, "-") }
            put(0x2212, "-")
        }

    /** The stored name for the uploaded [name]. */
    fun clean(name: String): String {
        val asciiOnly = toPrintableAscii(name)
        val spaced = asciiOnly.replace(SPACE_RUNS, " ").trim(' ')
        return fitLength(withUsableBase(spaced))
    }

    /** Steps 1 to 5: decompose, drop accents, map special characters, replace what is left outside printable ASCII. */
    private fun toPrintableAscii(name: String): String {
        val decomposed = Normalizer.normalize(name, Normalizer.Form.NFKD).replace(COMBINING_MARKS, "")
        val mapped =
            buildString {
                decomposed.codePoints().forEach { append(asciiFor(it)) }
            }
        return mapped.replace(FORBIDDEN_CHARACTERS, "_")
    }

    private fun asciiFor(codePoint: Int): String =
        when {
            SUBSTITUTIONS.containsKey(codePoint) -> SUBSTITUTIONS.getValue(codePoint)
            isSpace(codePoint) -> " "
            codePoint in 0x20..0x7E -> codePoint.toChar().toString()
            else -> "_"
        }

    /** Any Unicode space, line or paragraph separator (no-break and narrow spaces included), and the tab. */
    private fun isSpace(codePoint: Int): Boolean = Character.isSpaceChar(codePoint) || codePoint == '\t'.code

    /**
     * Step 7: the base name is replaced by `file` when it carries no information (empty, or only `_`, `.` and spaces),
     * keeping the extension. A dot-file such as `.env` has no extension, and a trailing dot is not an extension.
     */
    private fun withUsableBase(name: String): String {
        val extension = extensionOf(name)
        val base = name.removeSuffix(extension)
        return when {
            base.all { it == '_' || it == '.' || it == ' ' } -> FALLBACK_BASE + extension
            else -> name
        }
    }

    /** Step 8: cut the base, never the extension, so the name fits in [MAX_NAME_LENGTH] characters. */
    private fun fitLength(name: String): String {
        val extension = extensionOf(name)
        return when {
            name.length <= MAX_NAME_LENGTH -> name
            extension.length < MAX_NAME_LENGTH -> name.removeSuffix(extension).take(MAX_NAME_LENGTH - extension.length) + extension
            else -> name.take(MAX_NAME_LENGTH)
        }
    }

    /** The extension with its dot (`.png`), or empty when there is none (no dot, a leading dot only, a trailing dot). */
    private fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return when {
            dot > 0 && dot < name.length - 1 -> name.substring(dot)
            else -> ""
        }
    }
}
