package io.whozoss.durable.github

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.domain.EvidenceSample
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.pipeline.Candidate
import io.whozoss.durable.pipeline.GatherPage
import io.whozoss.durable.pipeline.InspectResult
import io.whozoss.durable.pipeline.IssueTriagePolicy
import io.whozoss.durable.pipeline.Readiness
import io.whozoss.durable.pipeline.Scrubber
import io.whozoss.durable.pipeline.SourceAdapter
import io.whozoss.durable.store.IncidentRepository
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * The GitHub issues source: the issues a GitHub search (`repo:owner/name is:open label:bug`) matches, read through the AgentOS
 * `GITHUB_API` integration as the watch owner. One candidate per issue, identified by `github-issue:<owner>/<repo>#<number>` (never a
 * pull request: `is:issue` is always in the search and an item with a `pull_request` key is dropped anyway).
 *
 * What can be pasted: `https://github.com/<owner>/<repo>/issues?q=<search>`, a repository URL followed by a search
 * (`https://github.com/acme/app label:bug is:open`), `https://github.com/issues?q=repo:acme/app ...`, or the search itself. A search
 * must be scoped (`repo:`, `org:` or `user:`). Any other GitHub page, and any other host, is refused with the reason: an address is
 * only parsed, never fetched.
 *
 * The whole result is read at every sweep (at most `durable.github.max-issues`, 30 per page). The body and ALL the comments (the search
 * does not carry them; up to 4 pages of 30, else the read is flagged partial and no readiness is concluded) are read only for an issue
 * that is new or that GitHub says was updated since the last read, at most `durable.github.max-issue-details` per sweep; the others wait
 * for the next one (they are not emitted, nothing about them advances) and the source is then reported truncated. A truncated or
 * incomplete answer never marks an issue as gone. There is no cursor: a failed read fails the sweep and is read again.
 *
 * Nothing is ever written to GitHub (the integration is read-only), and nothing to Jira. Only the issues nobody is assigned to are read
 * (`no:assignee` is added unless the search already talks about assignees).
 */
@Component
class GithubIssuesAdapter(
    properties: DurableProperties,
    private val github: GithubClient,
    private val incidents: IncidentRepository,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) : SourceAdapter {
    private val props = properties.github
    private fun hosts() = settings.current().githubWebHosts.split(',', ';').map { it.trim().lowercase().removePrefix("www.") }.filter { it.isNotEmpty() }.toSet().ifEmpty { props.hosts }

    override val kind = SourceKind.GITHUB_ISSUES
    override val label = "GitHub issues"
    override val inspectHint =
        "GitHub issues: https://github.com/<owner>/<repo>/issues?q=is%3Aopen+label%3Abug, a repository URL followed by a search, or a GitHub search (repo:owner/name is:open label:bug)"
    override val examples = listOf(
        "https://github.com/acme/app/issues?q=is%3Aissue+is%3Aopen+label%3Abug",
        "https://github.com/acme/app label:bug is:open",
        "repo:acme/app is:issue is:open label:bug",
    )
    override val detectionPriority = GITHUB_PRIORITY

    override fun recognizes(input: String): Boolean {
        val text = input.trim()
        if (text.isEmpty()) return false
        return when (val parsed = GithubUrls.parse(text, hosts())) {
            null -> !GithubUrls.isActionsText(text) && GithubUrls.REPO_QUALIFIER.containsMatchIn(text) && ISSUE_TEXT.containsMatchIn(text)
            is GithubAddress.Actions, is GithubAddress.ForeignHost -> false
            // Every other page of a GitHub host is claimed too, so that inspect can say WHY it is not a list of issues.
            else -> true
        }
    }

    override fun inspect(namespaceId: String, owner: String?, url: String): InspectResult {
        val input = url.trim()
        require(input.isNotEmpty()) { "Paste a GitHub issues address or a GitHub search" }
        val query: String
        var link: String? = null
        when (val parsed = GithubUrls.parse(input, hosts())) {
            null -> {
                require(!GithubUrls.isActionsText(input)) {
                    "This is a GitHub Actions query: watch it with the kind GITHUB_ACTIONS (https://github.com/<owner>/<repo>/actions)"
                }
                query = input
            }
            is GithubAddress.IssuesOf -> {
                query = GithubUrls.join("repo:${parsed.owner}/${parsed.repo}", parsed.query ?: "is:open")
                link = input.takeIf { it.startsWith("http", ignoreCase = true) && '\n' !in it }
            }
            is GithubAddress.IssuesSearch -> {
                query = parsed.query
                link = input.takeIf { it.startsWith("http", ignoreCase = true) }
            }
            is GithubAddress.Repository -> throw IllegalArgumentException(
                "https://github.com/${parsed.owner}/${parsed.repo} does not say what to watch: paste .../${parsed.repo}/issues?q=<search> " +
                    "for issues (or the repository URL followed by a search, e.g. label:bug is:open), or .../${parsed.repo}/actions for builds",
            )
            is GithubAddress.Actions -> throw IllegalArgumentException(
                "This is a GitHub Actions address: watch it with the kind GITHUB_ACTIONS, not GITHUB_ISSUES",
            )
            is GithubAddress.Unsupported -> throw IllegalArgumentException("Unsupported GitHub address: ${parsed.reason}")
            is GithubAddress.ForeignHost -> throw IllegalArgumentException(foreignHost(parsed.host))
        }
        val effective = effectiveQuery(query)
        // A real read: a missing integration, grant or token, or an unreadable repository, fails HERE with what to do.
        val probe = github.searchIssues(namespaceId, owner, effective, 1, 1)
        val source = WatchSource(
            id = "gh-issues-" + Integer.toHexString(effective.lowercase().hashCode()),
            kind = kind,
            title = "Issues: ${effective.take(80)}",
            query = effective,
        )
        val title = "GitHub issues (${probe.total} match now)"
        return InspectResult(WatchOrigin(kind, input, title, link), listOf(source))
    }

    override fun validate(source: WatchSource) {
        effectiveQuery(source.query)
        require(source.config.isEmpty()) {
            "Unknown option(s) for GitHub issues: ${source.config.keys.joinToString()} (the search is the only setting)"
        }
    }

    override fun gather(watch: Watch, source: WatchSource, until: Instant): GatherPage {
        val query = effectiveQuery(source.query)
        val cap = props.maxIssues.coerceIn(1, MAX_ISSUES)
        val raw = ArrayList<JsonNode>()
        var total = 0
        var incomplete = false
        var page = 1
        while (raw.size < cap && (page - 1) * ISSUE_PAGE < SEARCH_RESULT_LIMIT) {
            val read = github.searchIssues(watch.namespaceId, watch.owner, query, ISSUE_PAGE, page)
            total = read.total
            incomplete = incomplete || read.incomplete
            raw += read.items
            if (read.items.size < ISSUE_PAGE) break
            page++
        }
        // Never a pull request; a repeated issue (the list moved between two pages) is kept once.
        val issues = LinkedHashMap<String, Issue>()
        for (item in raw) {
            if (item.has("pull_request")) continue
            val issue = issueOf(item)
            issues.putIfAbsent(issue.fingerprint, issue)
        }
        val selected = issues.values.take(cap)
        var truncated = incomplete || total > raw.size || issues.size > cap

        var details = 0
        val maxDetails = props.maxIssueDetails.coerceIn(1, MAX_ISSUES)
        // The first sweep of a baseline watch only records what is there: nothing is judged, so no body is read.
        val firstSweep = watch.rules.baselineEnabled && watch.lastSweepAt == null && incidents.findByWatch(watch.id).isEmpty()
        val knownByPrint = selected.associate { it.fingerprint to incidents.findByFingerprint(watch.id, it.fingerprint) }
        // An item whose text could only be read in part is read again until it can be read whole; it goes LAST, so that it never starves
        // a new or edited issue of the detail quota.
        val ordered = selected.sortedBy { knownByPrint[it.fingerprint]?.attributes?.get(Readiness.DETAIL_PARTIAL) == true }
        val warnings = mutableListOf<String>()
        val candidates = ArrayList<Candidate>()
        for (issue in ordered) {
            val known = knownByPrint[issue.fingerprint]
            val knownHash = known?.attributes?.get(Readiness.CONTENT_HASH) as? String
            val partialKnown = known?.attributes?.get(Readiness.DETAIL_PARTIAL) == true
            // Unchanged since the last read: GitHub's updated_at AND the number of comments are the ones stored. A baseline issue is
            // read once more (body, comments) because it leaves the baseline to be judged, see IssueTriagePolicy; an issue somebody is
            // assigned to is never judged (the search does not ask for assignees), so its text is not read. Known limit, GitHub's: editing
            // an EXISTING comment moves neither of the two, so such an edit is only seen when something else about the issue changes.
            val assignedElsewhere = issue.node.path("assignees").size() > 0 && !IssueTriagePolicy.assigneeAsked(source.query)
            val leavingBaseline = known?.status == IncidentStatus.BASELINE
            val unchanged = assignedElsewhere || (
                !partialKnown && !leavingBaseline && (
                    firstSweep || (
                        known != null && knownHash != null && issue.updatedAt != null && known.attributes[UPDATED_AT] == issue.updatedAt &&
                            (known.attributes["comments"] as? Number)?.toInt() == issue.node.path("comments").asInt(0)
                        )
                    )
                )
            if (!unchanged && details >= maxDetails) {
                // Over the quota of this sweep: NOT emitted, so nothing about it advances (no verdict, no hash, no status); it comes
                // back at the next sweep, and nothing is concluded from it.
                truncated = true
                continue
            }
            val detail = if (unchanged) null else readDetail(watch, issue).also { details++ }
            detail?.takeIf { it.partial }?.let { warnings += "${issue.key}: ${it.note} (readiness not concluded)" }
            candidates += candidateOf(issue, source, until, detail, knownHash)
        }
        // Only a complete read tells which known issues left the source (closed, relabelled, moved).
        return GatherPage(candidates, truncated, nextCursor = null, snapshot = !truncated, warnings = warnings)
    }

    override fun link(source: WatchSource, candidate: Candidate): String? =
        (candidate.attributes[URL] as? String)?.takeIf { HTTP.matches(it) }

    // ---------------------------------------------------------------------------------------------

    private class Issue(
        val repo: String,
        val number: Int,
        val node: JsonNode,
    ) {
        val key: String get() = "$repo#$number"
        val fingerprint: String get() = "github-issue:${repo.lowercase()}#$number"
        val updatedAt: String? get() = node.path("updated_at").textValue()
    }

    private class Detail(val body: String, val comments: List<Pair<String, String>>, val note: String?, val partial: Boolean)

    /** The identity of an item of the search, or a loud failure: an answer without them (keepPaths lost them) is never an empty success. */
    private fun issueOf(item: JsonNode): Issue {
        val number = item.path("number").takeIf { it.isIntegralNumber }?.asInt()
        val repo = repoOf(item)
        if (number == null || repo == null) {
            throw GithubApiException(
                GithubClient.UNREADABLE,
                "GitHub: an issue of the search answer has no number or repository: check keepPaths of searchIssues in the GITHUB_API integration " +
                    "(number, repository_url, html_url)",
            )
        }
        return Issue(repo, number, item)
    }

    private fun repoOf(item: JsonNode): String? {
        item.path("repository_url").textValue()?.let { REPO_API.matchEntire(it) }?.let { return "${it.groupValues[1]}/${it.groupValues[2]}" }
        item.path("html_url").textValue()?.let { HTML_ISSUE.find(it) }?.let { return "${it.groupValues[1]}/${it.groupValues[2]}" }
        return null
    }

    /**
     * The whole text of an issue a human can edit: the body, then ALL the comments, page by page (oldest first), at most [MAX_COMMENT_PAGES]
     * pages. What could not be read (a body or a page cut by `maxResponseChars`, comments beyond the pages read) makes the read PARTIAL:
     * it is said in the text itself (so in its hash) and in [Readiness.DETAIL_PARTIAL], and the policy then draws no verdict from it.
     * Any other failure fails the sweep: a partial text is never taken for the whole one by accident.
     */
    private fun readDetail(watch: Watch, issue: Issue): Detail {
        val (owner, name) = issue.repo.split('/', limit = 2)
        val notes = mutableListOf<String>()
        var partial = false
        val body = try {
            github.issue(watch.namespaceId, watch.owner, owner, name, issue.number).path("body").textValue().orEmpty()
        } catch (e: GithubApiException) {
            if (e.errorType != GithubClient.TRUNCATED) throw e
            partial = true
            notes += "the body is too long to be read"
            ""
        }
        val count = issue.node.path("comments").asInt(0)
        val comments = mutableListOf<Pair<String, String>>()
        if (count > 0) {
            var page = 1
            while (page <= MAX_COMMENT_PAGES) {
                val rows = try {
                    github.issueComments(watch.namespaceId, watch.owner, owner, name, issue.number, COMMENT_PAGE, page)
                } catch (e: GithubApiException) {
                    if (e.errorType != GithubClient.TRUNCATED) throw e
                    partial = true
                    notes += "comments page $page is too long to be read"
                    break
                }
                rows.mapTo(comments) { it.path("user").path("login").asText("?") to it.path("body").textValue().orEmpty() }
                if (rows.size < COMMENT_PAGE) break
                page++
            }
            if (count > MAX_COMMENT_PAGES * COMMENT_PAGE) {
                partial = true
                notes += "only the first ${MAX_COMMENT_PAGES * COMMENT_PAGE} of $count comments were read"
            }
        }
        return Detail(body, comments, notes.takeIf { it.isNotEmpty() }?.joinToString("; "), partial)
    }

    private fun candidateOf(issue: Issue, source: WatchSource, until: Instant, detail: Detail?, knownHash: String?): Candidate {
        val node = issue.node
        val title = node.path("title").asText("")
        val labels = node.path("labels").mapNotNull { it.path("name").textValue()?.takeIf { l -> l.isNotBlank() } }
        val created = instant(node.path("created_at").textValue()) ?: until
        val updated = maxOf(instant(node.path("updated_at").textValue()) ?: until, created)
        val raw = detail?.let { description(it) }
        val hash = raw?.let { Readiness.contentHash(title, it) } ?: knownHash ?: Readiness.contentHash(title, null)
        return Candidate(
            fingerprint = issue.fingerprint,
            sourceId = source.id,
            sourceKind = kind,
            title = "[${issue.key}] ${Scrubber.scrub(title)}".trim().take(TITLE_MAX),
            count = 1,
            firstSeen = created,
            lastSeen = updated,
            evidence = raw?.takeIf { it.isNotBlank() }?.let {
                listOf(EvidenceSample(timestamp = updated, service = null, status = node.path("state").textValue(), message = Scrubber.scrub(it).take(EVIDENCE_MAX)))
            }.orEmpty(),
            attributes = buildMap<String, Any?> {
                node.path("state").textValue()?.let { put("status", it) }
                node.path("state_reason").textValue()?.let { put("stateReason", it) }
                priorityOf(labels)?.let { put("priority", it) }
                if (labels.isNotEmpty()) put("labels", labels.map { Scrubber.scrub(it) })
                // Always set (null when nobody is assigned): the item keeps what the source says now, never a stale assignee.
                put("assignee", node.path("assignees").firstOrNull()?.path("login")?.textValue())
                node.path("user").path("login").textValue()?.let { put("author", it) }
                put("comments", node.path("comments").asInt(0))
                put("repo", issue.repo)
                node.path("html_url").textValue()?.let { put(URL, it) }
                issue.updatedAt?.let { put(UPDATED_AT, it) }
                detail?.note?.let { put("detailNote", it) }
                // Only when the text was read this time: an unchanged issue (text not read again) keeps what was stored.
                detail?.let { put(Readiness.DETAIL_PARTIAL, it.partial) }
                // What a human edits to complete an issue: title + body + ALL comments (see readDetail), fingerprinted from the whole text
                // (not the scrubbed, cut evidence). The readiness analysis is judged again when this changes, never on `updated_at`
                // alone: GitHub bumps it for a label, an assignee or a reaction too, which changes no word of the text and so no hash.
                put(Readiness.CONTENT_HASH, hash)
            },
            externalKey = issue.key,
        )
    }

    private fun description(detail: Detail): String = buildString {
        append(detail.body)
        detail.comments.forEach { (login, body) -> append("\n\n--- comment by $login ---\n").append(body) }
        detail.note?.let { append("\n\n($it)") }
    }

    private fun instant(text: String?): Instant? = text?.let { runCatching { Instant.parse(it) }.getOrNull() }

    private fun foreignHost(host: String) =
        "The host $host is not a GitHub address of this installation (allowed: ${hosts().sorted().joinToString()}): coday-durable only reads " +
            "GitHub through the AgentOS GITHUB_API integration and never fetches another host. A GitHub Enterprise Server host is added with " +
            "DURABLE_GITHUB_WEB_HOSTS."

    companion object {
        const val GITHUB_PRIORITY = 100
        const val UPDATED_AT = "githubUpdatedAt"
        const val URL = "url"
        private const val ISSUE_PAGE = 30
        private const val COMMENT_PAGE = 30
        private const val MAX_COMMENT_PAGES = 4
        private const val MAX_ISSUES = 300
        private const val SEARCH_RESULT_LIMIT = 1000
        private const val TITLE_MAX = 200
        private const val EVIDENCE_MAX = 4000
        private const val QUERY_MAX = 256
        private val HTTP = Regex("^https?://[^\\s<>|]+$", RegexOption.IGNORE_CASE)
        private val REPO_API = Regex("^https?://[^/]+(?:/api/v3)?/repos/([^/]+)/([^/]+)$", RegexOption.IGNORE_CASE)
        private val HTML_ISSUE = Regex("^https?://[^/]+/([^/]+)/([^/]+)/(?:issues|pull)/\\d+", RegexOption.IGNORE_CASE)
        private val ISSUE_TEXT = Regex(
            "(?:^|\\s)(?:is:(?:issue|open|closed)|state:(?:open|closed)|label:|author:|assignee:|milestone:|in:(?:title|body|comments))",
            RegexOption.IGNORE_CASE,
        )
        private val STATE = Regex("(?:^|\\s)(?:is:(?:open|closed)|state:(?:open|closed))\\b", RegexOption.IGNORE_CASE)

        /** The search already talks about assignees (`assignee:bob`, `-assignee:bob`, `no:assignee`, `-no:assignee`): it is left as it is. */
        private val ASSIGNEE = Regex("(?:^|\\s)-?(?:assignee:|no:assignee\\b)", RegexOption.IGNORE_CASE)
        private val PRIORITY_LABEL = Regex("^(?:priority[:/ _-].+|p[0-4]|critical|blocker|urgent|high|medium|low)$", RegexOption.IGNORE_CASE)

        /** The first label that says how urgent the issue is (`priority: high`, `P1`, `critical`...), or null. */
        fun priorityOf(labels: List<String>): String? = labels.firstOrNull { PRIORITY_LABEL.matches(it.trim()) }

        /**
         * The search actually run: the one pasted (checked: scoped, no pull request), `is:issue` always, `is:open` unless the search
         * says which state it wants (a closed issue is not work to do, as a Jira ticket that is Done), and `no:assignee` unless it already
         * talks about assignees (an issue somebody is on is not picked up).
         */
        fun effectiveQuery(raw: String): String {
            val checked = GithubUrls.issueQuery(raw)
            val stated = if (STATE.containsMatchIn(checked)) checked else "$checked is:open"
            val full = if (ASSIGNEE.containsMatchIn(stated)) stated else "$stated no:assignee"
            require(full.length <= QUERY_MAX) { "The GitHub search is too long (${full.length} characters, at most $QUERY_MAX): narrow it" }
            return full
        }
    }
}
