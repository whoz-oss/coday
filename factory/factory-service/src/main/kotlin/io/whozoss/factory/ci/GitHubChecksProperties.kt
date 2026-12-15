package io.whozoss.factory.ci

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Configuration of the deterministic GitHub PR checks step (`github-pr-checks`), bound from `factory.ci.github.*`.
 *
 * It holds NO credential: the token a step sends to GitHub is the one of the GitHub key assigned to the run's
 * workstream (Factory Admin page), resolved at every poll by a [GitHubCredentialResolver]. There is no environment,
 * `gh` CLI or global fallback.
 */
@ConfigurationProperties(prefix = "factory.ci.github")
class GitHubChecksProperties(
    val apiBaseUrl: String = "https://api.github.com",
    /**
     * Optional `owner/repo`. Without [allowedRepositories] it is both the fallback when the worktree has no GitHub
     * `origin` remote and the only repository a step may query.
     */
    val repository: String = "",
    /**
     * `owner/repo` entries (case-insensitive) the token may be used for. When non-empty, a repository resolved from
     * the worktree `origin` that is not listed is refused (`CI_REPOSITORY_NOT_ALLOWED`). Empty keeps the
     * unrestricted behaviour unless [repository] is set.
     */
    val allowedRepositories: List<String> = emptyList(),
    val requestTimeoutMs: Long = 10_000L,
    /** Size of the log tail kept per failed job. */
    val logExcerptBytes: Int = 16_384,
    /** Maximum number of failed jobs whose log tail is fetched. */
    val maxFailedJobsWithLogs: Int = 5,
    /** At most this many bytes of one job log are read from the network (default 20 MiB). */
    val maxLogDownloadBytes: Long = 20L * 1024 * 1024,
    /** Total GitHub time one poll may spend fetching failure logs; once spent, remaining checks keep no log. */
    val pollBudgetMs: Long = 30_000L,
) {
    /** The repositories a step may query, or empty when unrestricted. */
    val effectiveAllowedRepositories: List<String>
        get() = when {
            allowedRepositories.isNotEmpty() -> allowedRepositories
            repository.isNotBlank() -> listOf(repository)
            else -> emptyList()
        }

    override fun toString(): String =
        "GitHubChecksProperties(apiBaseUrl=$apiBaseUrl, " +
            "repository=$repository, allowedRepositories=$allowedRepositories, requestTimeoutMs=$requestTimeoutMs, " +
            "logExcerptBytes=$logExcerptBytes, maxFailedJobsWithLogs=$maxFailedJobsWithLogs, " +
            "maxLogDownloadBytes=$maxLogDownloadBytes, pollBudgetMs=$pollBudgetMs)"

    companion object {
        private const val MASK_MIN_LENGTH = 16
        private const val MASK_EDGE = 4

        /**
         * A hint that identifies a token without revealing it: its first and last 4 characters when it is long enough
         * (real GitHub tokens are 40+ characters), otherwise `****`.
         */
        fun maskedHint(raw: String): String =
            if (raw.length >= MASK_MIN_LENGTH) "${raw.take(MASK_EDGE)}…${raw.takeLast(MASK_EDGE)}" else "****"
    }
}
