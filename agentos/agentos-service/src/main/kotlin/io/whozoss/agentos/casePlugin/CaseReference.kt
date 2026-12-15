package io.whozoss.agentos.casePlugin

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * The stable reference to a case shared by users and agents: `agentos://case/<uuid>`.
 *
 * It is written in lower case with the canonical form of the UUID ([of]). The user interface copies it and renders it
 * as a link, the tools print it and read it back ([parse]).
 *
 * Pure: no Spring, no logging, no exception. Null means "not a case reference".
 */
object CaseReference {
    private const val PREFIX = "agentos://case/"

    private val STRICT = Regex("^agentos://case/([0-9a-f-]{36})$", RegexOption.IGNORE_CASE)

    /** The reference to [caseId]. */
    fun of(caseId: UUID): String = "$PREFIX$caseId"

    /**
     * The case [text] designates, or null. Read in this order, once trimmed:
     * 1. the reference `agentos://case/<uuid>` (the scheme is case-insensitive, nothing may follow the UUID);
     * 2. a bare UUID;
     * 3. a link, absolute or relative, whose query string has a `case` parameter that is a UUID (the path does not
     *    matter: `/home?ns=...&case=...`, `/agentos/home?case=...`).
     */
    fun parse(text: String?): UUID? {
        val trimmed = text?.trim()?.takeIf { it.isNotEmpty() }
        return when (trimmed) {
            null -> null
            else ->
                STRICT.matchEntire(trimmed)?.groupValues?.get(1)?.let { canonicalUuid(it) }
                    ?: canonicalUuid(trimmed)
                    ?: fromQuery(trimmed)
        }
    }

    /** The UUID written by [value] when [value] is exactly its canonical form (UUID.fromString alone is lenient). */
    private fun canonicalUuid(value: String): UUID? =
        runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString().equals(value, ignoreCase = true) }

    /** The first `case=<uuid>` of the query string of [link], or null. */
    private fun fromQuery(link: String): UUID? {
        val query =
            link
                .substringAfter('?', missingDelimiterValue = "")
                .substringBefore('#')
        return query
            .split('&')
            .asSequence()
            .filter { it.startsWith("case=") }
            .mapNotNull { param ->
                runCatching { URLDecoder.decode(param.removePrefix("case="), StandardCharsets.UTF_8) }.getOrNull()
            }.mapNotNull { canonicalUuid(it.trim()) }
            .firstOrNull()
    }
}
