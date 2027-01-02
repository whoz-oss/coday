package io.whozoss.agentos.plugins.http.web

/**
 * Set of host names a fetch may reach, written as exact hosts (`docs.example.com`) or as a subdomain wildcard
 * (`*.example.com`, which matches every host below `example.com` but not `example.com` itself: list both to allow both).
 *
 * An empty list does not restrict anything ([ANY]). [NONE] is the opposite, the fail-closed value used when a platform
 * list cannot be read: it permits no host at all. Host names are compared case-insensitively, without a trailing dot and
 * without IPv6 brackets. Patterns are ASCII: an internationalised name is written in its punycode form.
 */
class DomainAllowlist private constructor(
    private val exact: Set<String>,
    private val suffixes: List<String>,
    private val denyAll: Boolean,
) {

    /** True when at least one host is excluded. */
    val isRestricting: Boolean get() = denyAll || exact.isNotEmpty() || suffixes.isNotEmpty()

    fun permits(host: String): Boolean {
        val name = normalize(host)
        return when {
            denyAll -> false
            !isRestricting -> true
            else -> name in exact || suffixes.any { name.endsWith(it) }
        }
    }

    companion object {
        val ANY = DomainAllowlist(emptySet(), emptyList(), denyAll = false)
        val NONE = DomainAllowlist(emptySet(), emptyList(), denyAll = true)

        private const val LABEL = "[a-z0-9]([a-z0-9-]*[a-z0-9])?"
        private val EXACT = Regex("^$LABEL(\\.$LABEL)*$")
        private val WILDCARD = Regex("^\\*\\.$LABEL(\\.$LABEL)+$")

        /** Builds the list from [patterns]; throws [IllegalArgumentException] on a pattern it cannot read. */
        fun of(patterns: List<String>): DomainAllowlist {
            val cleaned = patterns.map { it.trim().lowercase().trimEnd('.') }
            val exact = mutableSetOf<String>()
            val suffixes = mutableListOf<String>()
            cleaned.forEachIndexed { index, pattern ->
                when {
                    WILDCARD.matches(pattern) -> suffixes += pattern.removePrefix("*")
                    EXACT.matches(pattern) -> exact += pattern
                    else -> throw IllegalArgumentException(
                        "domain pattern #${index + 1} is neither a host name nor a '*.' wildcard of at least two labels",
                    )
                }
            }
            return if (exact.isEmpty() && suffixes.isEmpty()) ANY else DomainAllowlist(exact, suffixes, denyAll = false)
        }

        /** Splits a comma, semicolon or whitespace separated setting into its patterns. */
        fun split(raw: String): List<String> =
            raw.split(',', ';', ' ', '\n', '\t', '\r').map { it.trim() }.filter { it.isNotEmpty() }

        private fun normalize(host: String): String =
            host.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()
    }
}
