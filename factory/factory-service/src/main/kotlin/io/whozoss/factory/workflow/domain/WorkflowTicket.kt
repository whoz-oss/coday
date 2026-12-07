package io.whozoss.factory.workflow.domain

/**
 * Shared ticket identifier validation and branch-component normalization for
 * both Jira-style keys (`ABC-123`) and GitHub issue references (`#123`, `123`, `owner/repo#123`).
 */
object WorkflowTicket {

    /**
     * Pattern matching a Jira project key (`ABC-123`) or a GitHub issue reference
     * (`#123`, `123`, `owner/repo#123`), up to 64 characters.
     */
    const val PATTERN_STRING =
        "^(?:(?:#|[A-Za-z0-9][A-Za-z0-9._-]{0,38}/[A-Za-z0-9._-]{1,48}#)?[1-9][0-9]{0,11}|[A-Z][A-Z0-9]{1,15}-[1-9][0-9]{0,11})$"

    val PATTERN = Regex(PATTERN_STRING)

    /**
     * Broader workstream start pattern preserving backwards compatibility with
     * alphanumeric ticket slugs used by existing workstream callers while also
     * accepting `#123` and `owner/repo#123` GitHub issue references.
     */
    val WORKSTREAM_START_PATTERN = Regex("^(?:#[1-9][0-9]{0,11}|[A-Za-z0-9][A-Za-z0-9._:/#-]{0,63})$")

    private val GITHUB_ISSUE_SUFFIX = Regex(
        "^(?:#|[A-Za-z0-9][A-Za-z0-9._-]{0,38}/[A-Za-z0-9._-]{1,48}#)([1-9][0-9]{0,11})$",
    )

    fun isTrustedTicket(value: String?): Boolean = value != null && PATTERN.matches(value)

    private val GITHUB_ISSUE_URL = Regex(
        "^https?://(?:www\\.)?github\\.com/([A-Za-z0-9][A-Za-z0-9._-]{0,38})/([A-Za-z0-9._-]{1,48})/(?:issues|pull)/([1-9][0-9]{0,11})/?(?:[?#].*)?$",
        RegexOption.IGNORE_CASE,
    )

    private val JIRA_KEY_IN_TEXT = Regex("(?<![A-Za-z0-9._-])[A-Z][A-Z0-9]{1,15}-[1-9][0-9]{0,11}(?![A-Za-z0-9])")

    /**
     * Normalized, display-only reference of a ticket / issue input, used as a case title prefix.
     *
     * - a Jira key (`ABC-123`) and `#123` / `owner/repo#123` are returned as is, a bare `123` becomes `#123`;
     * - a GitHub issue or pull request URL becomes `owner/repo#123`;
     * - otherwise a Jira key found in the text (this covers Jira browse URLs) is returned;
     * - any other non-empty value is kept as typed (trimmed, whitespace collapsed, cut to [DISPLAY_REFERENCE_MAX]
     *   characters with a trailing `…` when cut), so a typed ticket is never dropped from a title;
     * - a blank value yields `null`.
     *
     * It never influences identity or branch naming (see [branchName]).
     */
    fun displayReference(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            value == null -> null
            PATTERN.matches(value) -> if (value.all { it.isDigit() }) "#$value" else value
            else -> GITHUB_ISSUE_URL.find(value)?.destructured?.let { (owner, repo, number) -> "$owner/$repo#$number" }
                ?: JIRA_KEY_IN_TEXT.find(value)?.value
                ?: rawReference(value)
        }
    }

    /** Maximum length of a free-text reference kept in a title before the ellipsis. */
    const val DISPLAY_REFERENCE_MAX = 64

    private val WHITESPACE = Regex("\\s+")

    private fun rawReference(value: String): String {
        val collapsed = value.replace(WHITESPACE, " ")
        return if (collapsed.length > DISPLAY_REFERENCE_MAX) collapsed.take(DISPLAY_REFERENCE_MAX).trimEnd() + "…" else collapsed
    }

    /**
     * Computes the authoritative Factory branch name (`work/forge/<sanitized-component>`)
     * from a trusted ticket or the fallback [workflowId].
     */
    fun branchName(trustedTicket: String?, fallbackTicket: String? = null, workflowId: String): String {
        val rawComponent = trustedTicket?.takeIf(::isTrustedTicket)
            ?: fallbackTicket?.takeIf(::isTrustedTicket)
            ?: workflowId
        val normalized = GITHUB_ISSUE_SUFFIX.find(rawComponent)?.groupValues?.get(1) ?: rawComponent
        val sanitized = normalized.replace(Regex("[^A-Za-z0-9._-]"), "-").trim('-', '.').take(100)
        return "work/forge/$sanitized"
    }
}
