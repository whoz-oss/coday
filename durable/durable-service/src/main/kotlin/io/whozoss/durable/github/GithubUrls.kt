package io.whozoss.durable.github

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * What a pasted GitHub web address is. Addresses are only PARSED, never fetched: the data is read through the AgentOS
 * `GITHUB_API` integration, whose base URL is fixed by the administrator. An address of another host is [ForeignHost].
 */
internal sealed interface GithubAddress {
    /** `https://github.com/<owner>/<repo>/issues[?q=...]`, or a repository URL followed by a search text. */
    data class IssuesOf(val owner: String, val repo: String, val query: String?) : GithubAddress

    /** `https://github.com/issues?q=...` or `https://github.com/search?q=...&type=issues`. */
    data class IssuesSearch(val query: String) : GithubAddress

    /** `https://github.com/<owner>/<repo>/actions[/workflows/<file>][?query=branch%3Amain]`. */
    data class Actions(val owner: String, val repo: String, val workflow: String?, val query: String?) : GithubAddress

    /** `https://github.com/<owner>/<repo>`: says nothing about what to watch. */
    data class Repository(val owner: String, val repo: String) : GithubAddress

    /** A GitHub page that is neither an issues list nor an Actions page; [reason] says why and what to paste instead. */
    data class Unsupported(val reason: String) : GithubAddress

    /** A URL whose host is not one of `durable.github.web-hosts`. */
    data class ForeignHost(val host: String) : GithubAddress
}

internal object GithubUrls {
    private val URL = Regex("^https?://([^/?#\\s]+)([^?#\\s]*)(?:\\?([^#\\s]*))?(?:#\\S*)?$", RegexOption.IGNORE_CASE)
    private val URL_THEN_TEXT = Regex("^(https?://\\S+)\\s+(\\S.*)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val NAME = Regex("^[A-Za-z0-9_.-]{1,100}$")
    private val RESERVED = setOf(
        "orgs", "settings", "marketplace", "features", "topics", "collections", "sponsors", "apps", "users",
        "notifications", "explore", "login", "about", "enterprise", "organizations", "codespaces", "dashboard", "new",
    )

    /** A search scope: `repo:`, `org:` or `user:` (a negated `-repo:` is not a scope). */
    val SCOPE = Regex("(?:^|\\s)(?:repo|org|user):[A-Za-z0-9_./-]+", RegexOption.IGNORE_CASE)
    val REPO_QUALIFIER = Regex("(?:^|\\s)repo:([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)", RegexOption.IGNORE_CASE)
    private val PR_QUALIFIER = Regex("(?:^|\\s)(?:is|type):(?:pr|pull-request|merged|draft)\\b", RegexOption.IGNORE_CASE)
    private val ISSUE_QUALIFIER = Regex("(?:^|\\s)(?:is|type):issue\\b", RegexOption.IGNORE_CASE)
    private val ACTIONS_WORD = Regex("^actions\\b", RegexOption.IGNORE_CASE)
    private val WORKFLOW_TOKEN = Regex("(?:^|\\s)workflow:\\S+", RegexOption.IGNORE_CASE)

    /** A text that is not a URL but reads as a GitHub Actions query: `actions repo:o/r ...` or one with `workflow:`. */
    fun isActionsText(text: String): Boolean =
        (ACTIONS_WORD.containsMatchIn(text.trim()) || WORKFLOW_TOKEN.containsMatchIn(text)) && REPO_QUALIFIER.containsMatchIn(text)

    fun join(vararg parts: String?): String =
        parts.filterNotNull().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")

    /**
     * A GitHub search for issues, checked: scoped (an unscoped search covers all of GitHub), no pull request qualifier, and
     * `is:issue` added when absent (issues and pull requests share the search index).
     */
    fun issueQuery(raw: String): String {
        val q = raw.trim().replace(Regex("\\s+"), " ")
        require(q.isNotEmpty()) { "The GitHub search is empty" }
        require(!PR_QUALIFIER.containsMatchIn(q)) {
            "Pull requests are not watched: remove is:pr / type:pr from the search (GitHub issues only)"
        }
        require(SCOPE.containsMatchIn(q)) {
            "The GitHub search must be scoped to a repository or an account (repo:owner/name, org:name or user:name): " +
                "an unscoped search covers all of GitHub"
        }
        return if (ISSUE_QUALIFIER.containsMatchIn(q)) q else "$q is:issue"
    }

    /** Null when [input] is not a URL (nor a URL followed by text); never throws. */
    fun parse(input: String, hosts: Set<String>): GithubAddress? {
        val text = input.trim()
        URL_THEN_TEXT.matchEntire(text)?.let { m ->
            val rest = m.groupValues[2].trim()
            return when (val head = parse(m.groupValues[1], hosts)) {
                null -> null
                is GithubAddress.Repository -> GithubAddress.IssuesOf(head.owner, head.repo, rest)
                is GithubAddress.IssuesOf ->
                    if (head.query == null) {
                        GithubAddress.IssuesOf(head.owner, head.repo, rest)
                    } else {
                        GithubAddress.Unsupported("the address already carries a search (?q=...): paste it alone, or the repository URL followed by the search")
                    }
                is GithubAddress.ForeignHost, is GithubAddress.Unsupported -> head
                else -> GithubAddress.Unsupported(
                    "text after a URL is only understood after a repository URL (https://github.com/<owner>/<repo> <search>)",
                )
            }
        }
        val m = URL.matchEntire(text) ?: return null
        val host = m.groupValues[1].substringBefore(':').lowercase().removePrefix("www.")
        if (host !in hosts) return GithubAddress.ForeignHost(host)
        val params = runCatching { queryParams(m.groupValues[3]) }.getOrNull()
            ?: return GithubAddress.Unsupported("the address has a malformed query string")
        val segments = runCatching {
            m.groupValues[2].split('/').filter { it.isNotEmpty() }.map { URLDecoder.decode(it, StandardCharsets.UTF_8) }
        }.getOrNull() ?: return GithubAddress.Unsupported("the address has a malformed path")
        return classify(segments, params)
    }

    private fun classify(segments: List<String>, params: Map<String, String>): GithubAddress {
        if (segments.isEmpty()) return GithubAddress.Unsupported("the GitHub home page: paste an issues list or an Actions page")
        val first = segments[0]
        if (first == "issues" && segments.size == 1) {
            val q = params["q"]?.trim().orEmpty()
            return if (q.isEmpty()) {
                GithubAddress.Unsupported("https://github.com/issues needs a search (?q=repo:owner/name ...)")
            } else {
                GithubAddress.IssuesSearch(q)
            }
        }
        if (first == "search" && segments.size == 1) {
            val type = params["type"]?.lowercase()
            val q = params["q"]?.trim().orEmpty()
            return when {
                type != "issues" -> GithubAddress.Unsupported(
                    "a GitHub search of type '${type ?: "repositories"}' is not watched: only type=issues",
                )
                q.isEmpty() -> GithubAddress.Unsupported("the GitHub search has no query (?q=...)")
                else -> GithubAddress.IssuesSearch(q)
            }
        }
        if (first == "pulls") return GithubAddress.Unsupported("pull requests are not watched (issues and Actions runs only)")
        if (segments.size < 2 || first in RESERVED || !NAME.matches(first) || !NAME.matches(segments[1])) {
            return GithubAddress.Unsupported("not a repository address: paste https://github.com/<owner>/<repo>/issues?q=... or .../actions")
        }
        val owner = first
        val repo = segments[1].removeSuffix(".git")
        val rest = segments.drop(2)
        return when {
            rest.isEmpty() -> GithubAddress.Repository(owner, repo)
            rest[0] == "issues" && rest.size == 1 -> GithubAddress.IssuesOf(owner, repo, params["q"]?.trim()?.takeIf { it.isNotEmpty() })
            rest[0] == "issues" -> GithubAddress.Unsupported(
                "a single issue or an issue sub-page is not a list: paste .../issues?q=<search> to watch a set of issues",
            )
            rest[0] == "pull" || rest[0] == "pulls" -> GithubAddress.Unsupported("pull requests are not watched (issues and Actions runs only)")
            rest[0] == "actions" -> when {
                rest.size == 1 -> GithubAddress.Actions(owner, repo, null, params["query"])
                rest[1] == "workflows" && rest.size == 3 && NAME.matches(rest[2]) ->
                    GithubAddress.Actions(owner, repo, rest[2], params["query"])
                rest[1] == "runs" -> GithubAddress.Unsupported(
                    "a single workflow run is not a source: paste the URL of its workflow (.../actions/workflows/<file>.yml) or .../actions",
                )
                else -> GithubAddress.Unsupported("this Actions page is not a workflow or the runs list: paste .../actions or .../actions/workflows/<file>.yml")
            }
            else -> GithubAddress.Unsupported("the GitHub page '${rest[0]}' is neither an issues list nor an Actions page")
        }
    }

    private fun queryParams(raw: String?): Map<String, String> =
        raw.orEmpty().split('&').filter { it.isNotEmpty() }.associate { pair ->
            val i = pair.indexOf('=')
            val name = if (i < 0) pair else pair.substring(0, i)
            val value = if (i < 0) "" else pair.substring(i + 1)
            URLDecoder.decode(name, StandardCharsets.UTF_8) to URLDecoder.decode(value, StandardCharsets.UTF_8)
        }
}
