package io.whozoss.agentos.plugins.file

import java.text.Normalizer

/**
 * Unicode-equivalence helper for file names.
 *
 * macOS uploads names in NFD (`e` + U+0301) and may use a narrow no-break space (U+202F) where a keyboard
 * types a regular space, while an agent re-emits the same visible name in NFC with regular spaces.
 * This object is the single source of truth for what counts as the same name. Its result is a
 * comparison key only: it is never used to build a path or to rename anything.
 */
internal object UnicodeNames {
    /** NFC, with U+202F and U+00A0 folded to a regular space. Case is deliberately left untouched. */
    fun comparisonKey(name: String): String =
        Normalizer
            .normalize(name, Normalizer.Form.NFC)
            .replace('\u202F', ' ')
            .replace('\u00A0', ' ')

    /**
     * True when a byte-wise comparison of [text] may miss an equivalent name. A regular space counts,
     * because it is what a typed name uses where the stored name may hold U+202F or U+00A0.
     */
    fun isNormalizationSensitive(text: String): Boolean =
        text.contains(' ') ||
            comparisonKey(text) != text ||
            Normalizer.normalize(text, Normalizer.Form.NFD) != text
}
