package io.whozoss.durable.jira

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.domain.EvidenceSample
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.pipeline.Candidate
import io.whozoss.durable.pipeline.GatherPage
import io.whozoss.durable.pipeline.InspectResult
import io.whozoss.durable.pipeline.Readiness
import io.whozoss.durable.pipeline.Scrubber
import io.whozoss.durable.pipeline.SourceAdapter
import io.whozoss.durable.pipeline.SourceOption
import io.whozoss.durable.tracker.JiraApi
import io.whozoss.durable.tracker.JiraIssue
import io.whozoss.durable.tracker.JiraJson
import io.whozoss.durable.tracker.JiraResult
import org.springframework.stereotype.Component
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Instant

/**
 * The Jira source: the tickets of a JQL, read through [JiraApi] (AgentOS app tool calls, with the watch owner's
 * connection). One candidate per ticket (fingerprint = `jira:<key>`); there is no
 * cursor: the whole filter is read at every sweep, bounded by `durable.jira.max-results`.
 *
 * What can be pasted: a JQL, the URL of a filter (`.../issues/?filter=<id>` or `...?jql=<encoded>`), or the URL
 * of a board (`.../projects/WZ/boards/574?filter=assignee = ...`, the `filter` being a JQL clause scoped to the project of the path;
 * without any filter: the whole project), or the URL of a dashboard, which needs a tool that reads its gadgets (`durable.jira.dashboard-tool`, none by default: the
 * Atlassian MCP server is not known to have one) and is refused with a clear message otherwise.
 */
@Component
class JiraAdapter(
    properties: DurableProperties,
    private val api: JiraApi,
    /** Only for the dashboard tool (`durable.jira.dashboard-tool`, blank by default), whatever the Jira mode. */
    private val tools: AppTools,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) : SourceAdapter {
    private val jira = properties.jira
    private val json = JiraJson()

    override val kind = SourceKind.JIRA
    override val label = "Jira tickets"
    override val inspectHint = "Jira filter URL (…/issues/?filter=<id>), board URL, dashboard URL, or a JQL"
    override val options = listOf(SourceOption(ONLY_MINE, "Only tickets assigned to me", "boolean", false))
    override val examples = listOf(
        "https://acme.atlassian.net/issues/?filter=10042",
        "https://acme.atlassian.net/issues/?jql=project%20%3D%20PROJ",
        "project = PROJ AND type = Bug",
    )

    /**
     * A URL of an Atlassian / Jira host, or whose path or query is a Jira one (see [JIRA_PATH], filter / jql
     * parameters); a text that is not a URL when it reads as a JQL clause (see [JQL_CLAUSE]).
     */
    override fun recognizes(input: String): Boolean {
        val text = input.trim()
        if (text.isEmpty()) return false
        if (!HTTP_URL.containsMatchIn(text)) return JQL_CLAUSE.containsMatchIn(text)
        val parts = URL_PARTS.matchEntire(text) ?: return false
        val host = parts.groupValues[1].substringBefore(':').lowercase()
        // Never throws: a malformed %-escape in the query only means no parameter is read.
        val params = runCatching { queryParams(parts.groupValues[3]) }.getOrDefault(emptyMap())
        return JIRA_HOSTS.any { host == it || host.endsWith(".$it") } ||
            JIRA_PATH.containsMatchIn(parts.groupValues[2].lowercase()) ||
            "filter" in params || "jql" in params
    }

    override fun inspect(namespaceId: String, owner: String?, url: String): InspectResult {
        val input = url.trim()
        require(input.isNotEmpty()) { "Paste the URL of a Jira filter, or a JQL" }
        if (!HTTP_URL.containsMatchIn(input)) {
            // Not a URL: a JQL, as written.
            val watchSource = newSource(jqlId(input), "JQL: ${input.take(80)}", input, site = null)
            return InspectResult(WatchOrigin(kind, input, "Jira JQL", null), listOf(watchSource))
        }

        val parts = URL_PARTS.matchEntire(input) ?: throw IllegalArgumentException("Not a valid Jira URL: $input")
        val host = parts.groupValues[1]
        val path = parts.groupValues[2]
        val params = queryParams(parts.groupValues[3])
        // On a board URL (`.../projects/WZ/boards/574?filter=assignee = ...`) `filter` is a JQL clause, not a saved filter id.
        val filterParam = params["filter"]?.trim()?.takeIf { it.isNotEmpty() }
        val filter = filterParam?.takeIf { FILTER_ID.matches(it) }
            ?: FILTER_PATH.find(path)?.groupValues?.get(1)
        val boardProject = BOARD_PATH.find(path)?.groupValues?.get(1)
        val rawJql = params["jql"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: filterParam?.takeIf { !FILTER_ID.matches(it) && JQL_CLAUSE.containsMatchIn(it) }
        // A board shows one project: a JQL that does not name a project is scoped to it; no JQL at all is the whole project.
        val jql = boardProject?.let { scopedToProject(rawJql, it) } ?: rawJql
        val dashboard = DASHBOARD_PATH.find(path)?.groupValues?.get(1)
            ?: params["selectPageId"]?.takeIf { FILTER_ID.matches(it) }

        return when {
            // A saved filter wins over the JQL shown next to it: it stays in step with the filter.
            filter != null -> InspectResult(
                WatchOrigin(kind, input, "Jira filter $filter", input),
                listOf(newSource("filter-$filter", "Filter $filter", "filter = $filter", host)),
            )
            jql != null -> InspectResult(
                WatchOrigin(kind, input, "Jira JQL", input),
                listOf(newSource(jqlId(jql), "JQL: ${jql.take(80)}", jql, host)),
            )
            dashboard != null -> fromDashboard(namespaceId, owner, input, dashboard, host)
            else -> throw IllegalArgumentException(
                "This Jira URL carries no filter nor JQL: paste the URL of a filter (…/issues/?filter=<id>), of a project board, or a JQL",
            )
        }
    }

    private fun fromDashboard(namespaceId: String, owner: String?, input: String, id: String, host: String): InspectResult {
        if (jira.dashboardTool.isBlank()) {
            throw IllegalArgumentException(
                "A Jira dashboard cannot be read: the Atlassian integration has no tool for its gadgets. " +
                    "Paste the URL of one of its filters (…/issues/?filter=<id>) or its JQL instead.",
            )
        }
        val result = tools.call(
            namespaceId, owner, jira.dashboardTool,
            mapOf("dashboardId" to id),
        )
        require(result.success) {
            "Reading the Jira dashboard $id failed${result.errorType?.let { " ($it)" } ?: ""}: ${result.errorMessage?.take(300) ?: "no detail"}"
        }
        val filters = json.trees(result).firstNotNullOfOrNull { filtersOf(it).takeIf { found -> found.isNotEmpty() } }.orEmpty()
        require(filters.isNotEmpty()) {
            "No filter found in the Jira dashboard $id: paste the URL of one of its filters (…/issues/?filter=<id>) or its JQL"
        }
        val sources = filters.map { (query, title) ->
            val filterId = FILTER_QUERY.matchEntire(query)?.groupValues?.get(1)
            newSource(filterId?.let { "filter-$it" } ?: jqlId(query), title, query, host)
        }
        return InspectResult(WatchOrigin(kind, input, "Jira dashboard $id", input), sources)
    }

    override fun gather(watch: Watch, source: WatchSource, until: Instant): GatherPage {
        val limit = settings.current().jiraMaxResults.coerceIn(1, MAX_RESULTS)
        val parsed = when (val result = api.search(watch.namespaceId, watch.owner, effectiveJql(source), limit)) {
            is JiraResult.Ok -> result.value
            is JiraResult.Failure -> throw IllegalStateException(result.describe("search"))
        }
        val truncated = parsed.more || parsed.issues.size >= limit
        val candidates = parsed.issues.take(limit).map { candidateOf(it, source, until) }
        // Only an answer we understood, and complete, tells which known tickets left the source.
        return GatherPage(candidates, truncated, nextCursor = null, snapshot = parsed.recognised && !truncated)
    }

    override fun link(source: WatchSource, candidate: Candidate): String? {
        val key = candidate.externalKey ?: return null
        return "${siteBase(source) ?: return null}/browse/$key"
    }

    /**
     * The public site of the tickets: `durable.jira.site-url`, else the site of the pasted URL.
     */
    private fun siteBase(source: WatchSource): String? {
        settings.current().jiraSiteUrl.trim().trimEnd('/').takeIf { it.isNotEmpty() }?.let { return if (HTTP_URL.containsMatchIn(it)) it else "https://$it" }
        val host = (source.config["site"] as? String)
            ?.takeIf { it.contains('.') && it.none(Char::isWhitespace) } ?: return null
        return "https://$host"
    }

    private fun candidateOf(issue: JiraIssue, source: WatchSource, until: Instant): Candidate {
        val created = issue.created ?: until
        val updated = maxOf(issue.updated ?: until, created)
        val summary = Scrubber.scrub(issue.summary)
        return Candidate(
            fingerprint = "jira:${issue.key}",
            sourceId = source.id,
            sourceKind = SourceKind.JIRA,
            title = "[${issue.key}] $summary".trim().take(200),
            count = 1,
            firstSeen = created,
            lastSeen = updated,
            evidence = issue.description?.let {
                listOf(
                    EvidenceSample(
                        timestamp = updated, service = null, status = issue.status,
                        message = Scrubber.scrub(it).take(EVIDENCE_MAX),
                    ),
                )
            }.orEmpty(),
            attributes = buildMap<String, Any?> {
                issue.status?.let { put("status", it) }
                issue.priority?.let { put("priority", it) }
                issue.assignee?.let { put("assignee", it) }
                issue.issueType?.let { put("issueType", it) }
                if (issue.components.isNotEmpty()) put("components", issue.components.map { Scrubber.scrub(it) })
                if (issue.labels.isNotEmpty()) put("labels", issue.labels.map { Scrubber.scrub(it) })
                // What a human edits to complete a ticket, fingerprinted from the whole text (not the scrubbed, cut evidence):
                // the readiness analysis is judged again when this changes, never on Jira's `updated` (our comment moves it).
                put(Readiness.CONTENT_HASH, Readiness.contentHash(issue.summary, issue.description))
            },
            externalKey = issue.key,
        )
    }

    private fun newSource(id: String, title: String, query: String, site: String?) = WatchSource(
        id = id,
        kind = kind,
        title = title,
        query = query,
        config = buildMap<String, Any?> {
            put(ONLY_MINE, false)
            site?.let { put("site", it) }
        },
    )

    /** The filters or JQLs found anywhere in a dashboard answer: query → title. */
    private fun filtersOf(node: JsonNode, into: MutableMap<String, String> = linkedMapOf()): Map<String, String> {
        if (node.isObject) {
            val title = listOf("name", "title").firstNotNullOfOrNull { node.get(it)?.textValue()?.takeIf { t -> t.isNotBlank() } }
            val jql = node.get("jql")?.textValue()?.trim()?.takeIf { it.isNotEmpty() }
            val filterId = listOf("filterId", "filter_id").firstNotNullOfOrNull { name ->
                node.get(name)?.takeIf { it.isTextual || it.isIntegralNumber }?.asText()
            }?.takeIf { FILTER_ID.matches(it) }
            if (jql != null) {
                into.putIfAbsent(jql, title ?: "JQL")
                return into
            }
            if (filterId != null) {
                into.putIfAbsent("filter = $filterId", title ?: "Filter $filterId")
                return into
            }
        }
        node.elements().asSequence().forEach { filtersOf(it, into) }
        return into
    }

    companion object {
        const val ONLY_MINE = "onlyMine"
        private const val MAX_RESULTS = 100
        private const val EVIDENCE_MAX = 4000
        private val HTTP_URL = Regex("^https?://", RegexOption.IGNORE_CASE)
        private val URL_PARTS = Regex("^https?://([^/?#]+)([^?#]*)(?:\\?([^#]*))?(?:#.*)?$", RegexOption.IGNORE_CASE)
        private val JIRA_HOSTS = listOf("atlassian.net", "jira.com")

        /** Path segments of Jira URLs: `/jira/`, `/browse/`, `/issues/`, `/filters`, `/dashboards`. */
        private val JIRA_PATH = Regex("/(?:jira|browse|issues)(?:/|$)|/filters?(?:/|$)|/dashboards?(?:/|$)")

        /**
         * A JQL clause in a text that is not a URL: a JQL field (project, filter, assignee, status, issuetype, type,
         * labels, sprint, priority, reporter, component, fixVersion), as a whole word, followed by an operator
         * (`=`, `!=`, `~`, `in`, `not in`, `is`, `was`), case-insensitive.
         */
        private val JQL_CLAUSE = Regex(
            "\\b(?:project|filter|assignee|status|issuetype|type|labels|sprint|priority|reporter|component|fixVersion)" +
                "\\s*(?:!=|=|~)|" +
                "\\b(?:project|filter|assignee|status|issuetype|type|labels|sprint|priority|reporter|component|fixVersion)" +
                "\\s+(?:not\\s+in|in|is|was)\\b",
            RegexOption.IGNORE_CASE,
        )
        private val FILTER_ID = Regex("^-?\\d+$")
        private val FILTER_QUERY = Regex("^filter = (-?\\d+)$")
        private val DASHBOARD_PATH = Regex("/dashboards?/(\\d+)")
        private val FILTER_PATH = Regex("/filters?/(\\d+)")
        private val BOARD_PATH = Regex("/projects/([A-Z][A-Z0-9_]+)/boards/\\d+")
        private val PROJECT_WORD = Regex("\\bproject\\b", RegexOption.IGNORE_CASE)
        private val SPRINT_WORD = Regex("\\bsprint\\b", RegexOption.IGNORE_CASE)
        private val ORDER_BY = Regex("\\s+order\\s+by\\s+.+$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

        /**
         * The JQL actually searched: the source's, in parentheses, `AND assignee = currentUser()` when `onlyMine`,
         * and `AND statusCategory != Done` (a finished ticket is not work to do); a trailing ORDER BY is kept last.
         * Without an explicit ORDER BY, orders by `updated DESC` so the first page (`maxResults` = 50) always returns
         * the most recently active tickets instead of the oldest ones in the project.
         */
        fun effectiveJql(source: WatchSource): String {
            val raw = source.query.trim()
            val order = ORDER_BY.find(raw)
            val base = order?.let { raw.removeRange(it.range).trim() } ?: raw
            val clauses = buildList {
                add("($base)")
                if (onlyMine(source)) add("assignee = currentUser()")
                add("statusCategory != Done")
            }
            return clauses.joinToString(" AND ") + (order?.let { " " + it.value.trim() }.orEmpty())
        }

        private fun onlyMine(source: WatchSource): Boolean = when (val value = source.config[ONLY_MINE]) {
            is Boolean -> value
            is String -> value.toBoolean()
            else -> false
        }

        /**
         * A board shows the active sprint(s) of its project: scopes the JQL to `project = KEY` (unless already named)
         * and `sprint in openSprints()` (unless a sprint is already named); a trailing ORDER BY stays last.
         */
        private fun scopedToProject(jql: String?, project: String): String {
            if (jql == null) return "project = $project AND sprint in openSprints()"
            val order = ORDER_BY.find(jql)
            val base = order?.let { jql.removeRange(it.range).trim() } ?: jql
            val hasProject = PROJECT_WORD.containsMatchIn(base)
            val hasSprint = SPRINT_WORD.containsMatchIn(base)
            if (hasProject && hasSprint) return jql
            val parts = buildList {
                if (!hasProject) add("project = $project")
                add(if (!hasProject || !hasSprint) "($base)" else base)
                if (!hasSprint) add("sprint in openSprints()")
            }
            return parts.joinToString(" AND ") + (order?.let { " " + it.value.trim() }.orEmpty())
        }

        private fun jqlId(jql: String) = "jql-" + Integer.toHexString(jql.trim().lowercase().hashCode())

        private fun queryParams(raw: String?): Map<String, String> =
            raw.orEmpty().split('&').filter { it.isNotEmpty() }.associate { pair ->
                val i = pair.indexOf('=')
                val name = if (i < 0) pair else pair.substring(0, i)
                val value = if (i < 0) "" else pair.substring(i + 1)
                URLDecoder.decode(name, StandardCharsets.UTF_8) to URLDecoder.decode(value, StandardCharsets.UTF_8)
            }
    }
}
