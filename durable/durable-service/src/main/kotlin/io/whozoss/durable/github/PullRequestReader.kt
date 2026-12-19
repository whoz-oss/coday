package io.whozoss.durable.github

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.Watch
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * What the activity records keep of a pull request (docs/activity-metrics-design.md § 4). [closedAt] is the merge date of a merged PR, else the
 * close date; null while it is open. Reviews and commits only count people: the PR author (the identity the agent opened it with) and bots
 * are left out, so [humanCommits] is "commits somebody else added to the agent's PR". [missing] names what could not be read.
 */
data class PullRequestFacts(
    val merged: Boolean,
    val closed: Boolean,
    val openedAt: Instant?,
    val closedAt: Instant?,
    val reviews: Int?,
    val changesRequested: Int?,
    val firstReviewAt: Instant?,
    val commits: Int?,
    val humanCommits: Int?,
    val additions: Int?,
    val deletions: Int?,
    val changedFiles: Int?,
    val missing: List<String> = emptyList(),
)

/** Reads the outcome of a pull request, for the activity records. Read only. */
interface PullRequestReader {
    /** The facts of the PR at [url], or null when [url] is not a pull request of a known GitHub host. Throws when GitHub cannot be read. */
    fun read(watch: Watch, url: String): PullRequestFacts?
}

/**
 * [PullRequestReader] over [GithubClient] (AgentOS `GITHUB_API`, as the watch owner, in the watch namespace): `getPullRequest`, then
 * `listPullRequestReviews` and `listPullRequestCommits` (first page of 100 each; a fuller list is flagged in [PullRequestFacts.missing]). The URL is
 * only parsed, against `durable.github.web-hosts`: nothing is fetched from it.
 */
@Component
class GithubPullRequestReader(properties: DurableProperties, private val github: GithubClient) : PullRequestReader {
    private val hosts = properties.github.webHosts.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

    override fun read(watch: Watch, url: String): PullRequestFacts? {
        val (owner, repo, number) = parse(url, hosts) ?: return null
        val pr = github.pullRequest(watch.namespaceId, watch.owner, owner, repo, number)
        val author = pr.path("user").path("login").textValue()
        val missing = mutableListOf<String>()
        val reviews = runCatching { github.pullRequestReviews(watch.namespaceId, watch.owner, owner, repo, number) }
            .onFailure { missing += "reviews" }.getOrNull()
        val commits = runCatching { github.pullRequestCommits(watch.namespaceId, watch.owner, owner, repo, number) }
            .onFailure { missing += "commits" }.getOrNull()
        if ((reviews?.size ?: 0) >= PAGE) missing += "reviews (more than $PAGE)"
        if ((commits?.size ?: 0) >= PAGE) missing += "commits (more than $PAGE)"

        val people = reviews?.filter { r ->
            val login = r.path("user").path("login").textValue()
            login != null && login != author && !isBot(login, r.path("user").path("type").textValue()) &&
                r.path("state").asText() in SUBMITTED
        }
        val unattributed = commits?.count { it.path("author").path("login").textValue() == null } ?: 0
        if (unattributed > 0) missing += "commit authors ($unattributed unattributed)"
        val merged = pr.path("merged").asBoolean(false) || !pr.path("merged_at").isMissingOrNull()
        val closed = pr.path("state").asText() == "closed"
        return PullRequestFacts(
            merged = merged,
            closed = closed,
            openedAt = instant(pr.path("created_at")),
            closedAt = if (merged) instant(pr.path("merged_at")) else if (closed) instant(pr.path("closed_at")) else null,
            reviews = people?.size,
            changesRequested = people?.count { it.path("state").asText() == "CHANGES_REQUESTED" },
            firstReviewAt = people?.mapNotNull { instant(it.path("submitted_at")) }?.minOrNull(),
            commits = pr.path("commits").takeIf { it.isNumber }?.asInt() ?: commits?.size,
            humanCommits = commits?.count { c ->
                val login = c.path("author").path("login").textValue()
                login != null && login != author && !isBot(login, c.path("author").path("type").textValue())
            },
            additions = pr.path("additions").takeIf { it.isNumber }?.asInt(),
            deletions = pr.path("deletions").takeIf { it.isNumber }?.asInt(),
            changedFiles = pr.path("changed_files").takeIf { it.isNumber }?.asInt(),
            missing = missing,
        )
    }

    companion object {
        private const val PAGE = 100
        private val SUBMITTED = setOf("APPROVED", "CHANGES_REQUESTED", "COMMENTED")
        private val PR_URL = Regex("^https?://([^/\\s]+)/([A-Za-z0-9_.-]{1,100})/([A-Za-z0-9_.-]{1,100})/pull/(\\d{1,9})(?:[/?#].*)?$", RegexOption.IGNORE_CASE)

        /** `(owner, repo, number)` of a pull request URL of one of [hosts], else null. */
        fun parse(url: String, hosts: Set<String>): Triple<String, String, Int>? {
            val m = PR_URL.matchEntire(url.trim()) ?: return null
            if (m.groupValues[1].lowercase() !in hosts) return null
            return Triple(m.groupValues[2], m.groupValues[3], m.groupValues[4].toInt())
        }

        fun isBot(login: String, type: String?): Boolean = type.equals("Bot", ignoreCase = true) || login.endsWith("[bot]")

        private fun JsonNode.isMissingOrNull() = isMissingNode || isNull

        private fun instant(node: JsonNode): Instant? = node.textValue()?.let { runCatching { Instant.parse(it) }.getOrNull() }
    }
}
