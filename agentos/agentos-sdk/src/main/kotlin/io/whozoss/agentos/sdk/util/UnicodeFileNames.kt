package io.whozoss.agentos.sdk.util

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.text.Normalizer

/**
 * Raised by [UnicodeFileNames.findEquivalentEntry] when several entries of a directory are equivalent to the
 * requested name. The message carries the requested name only, never a server path.
 */
class AmbiguousFileNameException(
    val name: String,
) : IllegalArgumentException("Ambiguous path: several entries match '$name' once Unicode-normalized")

/**
 * Lookup of a file name that tolerates the Unicode variants of the same visible name.
 *
 * The same visible name can have several byte encodings: macOS uploads accented names decomposed (NFD, `e` followed
 * by U+0301) while an agent types them composed (NFC), and macOS screenshot names hold a narrow no-break space
 * (U+202F) that an agent types as a regular space. A filesystem that compares names byte for byte (ext4, overlayfs)
 * then reports the file as missing although it is listed.
 *
 * The name stored on disk is never changed, and a key is never used to build or rename a path: [comparisonKey] only
 * decides whether two names are the same, and [findEquivalentEntry] gives back the real on-disk name. Callers try the
 * exact name first and use this only after a miss.
 */
object UnicodeFileNames {
    private const val NARROW_NO_BREAK_SPACE = '\u202F'
    private const val NO_BREAK_SPACE = '\u00A0'

    /**
     * The form under which two names are the same: NFC, with U+202F and U+00A0 folded to a regular space.
     * Case is left as it is, so lookups stay case-sensitive. For comparison only.
     */
    fun comparisonKey(name: String): String =
        Normalizer
            .normalize(name, Normalizer.Form.NFC)
            .replace(NARROW_NO_BREAK_SPACE, ' ')
            .replace(NO_BREAK_SPACE, ' ')

    /**
     * The real name of the unique entry of [directory] whose [comparisonKey] equals the one of [name], or null when
     * there is none, when [directory] is not a readable directory, or when it cannot be listed. One level only,
     * links are not followed.
     *
     * @throws AmbiguousFileNameException when several entries are equivalent to [name].
     */
    fun findEquivalentEntry(
        directory: Path,
        name: String,
    ): String? {
        val key = comparisonKey(name)
        val matches =
            when {
                !Files.isDirectory(directory) -> emptyList()
                else ->
                    try {
                        Files.newDirectoryStream(directory).use { entries ->
                            entries.map { it.fileName.toString() }.filter { comparisonKey(it) == key }
                        }
                    } catch (e: IOException) {
                        emptyList()
                    }
            }
        return when (matches.size) {
            0 -> null
            1 -> matches.single()
            else -> throw AmbiguousFileNameException(name)
        }
    }
}
