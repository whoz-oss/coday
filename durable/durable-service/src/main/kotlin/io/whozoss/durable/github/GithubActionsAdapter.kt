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
import io.whozoss.durable.pipeline.RunState
import io.whozoss.durable.pipeline.Scrubber
import io.whozoss.durable.pipeline.SourceAdapter
import io.whozoss.durable.pipeline.SourceOption
import io.whozoss.durable.store.IncidentRepository
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * The GitHub Actions source: the workflow runs of a repository (optionally one workflow, a branch, an event, an actor), read through the
 * AgentOS `GITHUB_API` integration as the watch owner. One item per run, identified by `github-run:<owner>/<repo>#<run id>`; a rerun of
 * the same run keeps its id and raises `run_attempt`, which is a new event of the same item.
 *
 * What can be pasted: `https://github.com/<owner>/<repo>/actions[/workflows/<file>.yml][?query=branch%3Amain]` or the text
 * `actions repo:owner/name workflow:ci.yml branch:main event:push`. A single run, a pull request, a bare repository, any other page or host
 * is refused with the reason (an address is only parsed, never fetched). A `status:` filter is ignored and reported: every status is read
 * to follow transitions.
 *
 * Semantics (the simplest that never loses a failure): there is NO cursor. Every sweep reads the newest `durable.github.max-runs` runs
 * of the filter (pages of 25), and re-reads by id the runs a previous sweep saw still running that fell out of that page, at most
 * `durable.github.max-follow-ups`. So a run seen in progress alerts when it fails later. A run that cannot be read back (404, or any other
 * error) FAILS the sweep with what to check and keeps its state (a 404 may be a deleted run or a lost access: never "gone"); nothing is advanced.
 * The source is never a snapshot: a run absent from a truncated page is not "gone". The jobs of a run (`listWorkflowRunJobs`) are read ONLY for
 * a failed run whose failure Slack was not told yet, at
 * most `durable.github.max-job-lookups` per sweep, to name the failing job and step. Nothing is ever rerun, cancelled or dispatched.
 * Known limit: a run that is rerun after it left the newest page is not seen again.
 */
@Component
class GithubActionsAdapter(
    properties: DurableProperties,
    private val github: GithubClient,
    private val incidents: IncidentRepository,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) : SourceAdapter {
    private val props = properties.github
    private fun hosts() = settings.current().githubWebHosts.split(',', ';').map { it.trim().lowercase().removePrefix("www.") }.filter { it.isNotEmpty() }.toSet().ifEmpty { props.hosts }

    override val kind = SourceKind.GITHUB_ACTIONS
    override val label = "GitHub Actions runs"
    override val inspectHint =
        "GitHub Actions: https://github.com/<owner>/<repo>/actions, .../actions/workflows/<file>.yml?query=branch%3Amain, or actions repo:owner/name workflow:ci.yml branch:main"
    override val options = listOf(
        SourceOption(WORKFLOW, "Workflow (file name or id, empty = every workflow)", "string", ""),
        SourceOption(BRANCH, "Branch (empty = every branch)", "string", ""),
        SourceOption(EVENT, "Event (push, pull_request, schedule..., empty = every event)", "string", ""),
        SourceOption(ACTOR, "Actor (login, empty = anybody)", "string", ""),
        SourceOption(RunState.NOTIFY_SUCCESS, "Also tell about a run that succeeds at its first attempt", "boolean", false),
    )
    override val examples = listOf(
        "https://github.com/acme/app/actions",
        "https://github.com/acme/app/actions/workflows/ci.yml?query=branch%3Amain",
        "actions repo:acme/app workflow:ci.yml branch:main",
    )
    override val detectionPriority = GithubIssuesAdapter.GITHUB_PRIORITY

    override fun recognizes(input: String): Boolean {
        val text = input.trim()
        if (text.isEmpty()) return false
        return when (val parsed = GithubUrls.parse(text, hosts())) {
            null -> GithubUrls.isActionsText(text)
            is GithubAddress.Actions -> true
            else -> false
        }
    }

    override fun inspect(namespaceId: String, owner: String?, url: String): InspectResult {
        val input = url.trim()
        require(input.isNotEmpty()) { "Paste a GitHub Actions address (https://github.com/<owner>/<repo>/actions)" }
        val parsed = GithubUrls.parse(input, hosts())
        val ignored = mutableListOf<String>()
        val filter = when (parsed) {
            null -> fromText(input, ignored)
            is GithubAddress.Actions -> RunFilter.ofUi(parsed.owner, parsed.repo, parsed.workflow, parsed.query, ignored)
            is GithubAddress.IssuesOf, is GithubAddress.IssuesSearch, is GithubAddress.Repository -> throw IllegalArgumentException(
                "This GitHub address is not an Actions page: paste https://github.com/<owner>/<repo>/actions (or .../actions/workflows/<file>.yml); " +
                    "issues are watched with the kind GITHUB_ISSUES",
            )
            is GithubAddress.Unsupported -> throw IllegalArgumentException("Unsupported GitHub address: ${parsed.reason}")
            is GithubAddress.ForeignHost -> throw IllegalArgumentException(
                "The host ${parsed.host} is not a GitHub address of this installation (allowed: ${hosts().sorted().joinToString()}): " +
                    "coday-durable only reads GitHub through the AgentOS GITHUB_API integration and never fetches another host.",
            )
        }
        // A real read: a missing integration, grant or token, an unknown repository or workflow fails HERE with what to do.
        val probe = github.workflowRuns(namespaceId, owner, filter.owner, filter.repo, filter.workflow, filter.branch, filter.event, filter.actor, 1, 1)
        val source = filter.toSource()
        return InspectResult(
            WatchOrigin(kind, input, "GitHub Actions ${filter.owner}/${filter.repo} (${probe.total} runs so far)", input.takeIf { it.startsWith("http", true) }),
            listOf(source),
            ignored,
        )
    }

    private fun fromText(input: String, ignored: MutableList<String>): RunFilter {
        val repo = GithubUrls.REPO_QUALIFIER.find(input)
            ?: throw IllegalArgumentException("A GitHub Actions search needs repo:owner/name (actions repo:acme/app workflow:ci.yml branch:main)")
        val rest = input.removeRange(repo.range).replace(Regex("^\\s*actions\\b", RegexOption.IGNORE_CASE), " ")
        return RunFilter.ofUi(repo.groupValues[1], repo.groupValues[2], null, rest, ignored)
    }

    override fun validate(source: WatchSource) {
        RunFilter.of(source)
    }

    override fun gather(watch: Watch, source: WatchSource, until: Instant): GatherPage {
        val filter = RunFilter.of(source)
        val cap = props.maxRuns.coerceIn(1, MAX_RUNS)
        val raw = ArrayList<JsonNode>()
        var total = 0
        var page = 1
        while (raw.size < cap && (page - 1) * RUN_PAGE < LIST_RESULT_LIMIT) {
            val read = github.workflowRuns(
                watch.namespaceId, watch.owner, filter.owner, filter.repo, filter.workflow, filter.branch, filter.event, filter.actor, RUN_PAGE, page,
            )
            total = read.total
            raw += read.runs
            if (read.runs.size < RUN_PAGE) break
            page++
        }
        // A run repeated because the list moved between two pages is kept once.
        val runs = LinkedHashMap<Long, JsonNode>()
        raw.forEach { runs.putIfAbsent(idOf(it), it) }
        val listed = runs.values.take(cap)
        val truncated = total > raw.size || runs.size > cap

        val known = incidents.findByWatch(watch.id).filter { it.sourceId == source.id }.associateBy { it.fingerprint }
        // The first sweep of a baseline watch records what is finished: no need to read its jobs.
        val firstSweep = watch.rules.baselineEnabled && watch.lastSweepAt == null && incidents.findByWatch(watch.id).isEmpty()
        var jobLookups = 0
        val maxJobs = props.maxJobLookups.coerceAtLeast(0)

        /** The failing jobs of a run that needs them, within the quota of this sweep; a note says when they could not be read. */
        fun diagnose(node: JsonNode, item: io.whozoss.durable.domain.WorkItem?): Pair<List<String>, String?> = when {
            firstSweep || !needsJobs(node, item) -> emptyList<String>() to null
            jobLookups >= maxJobs -> emptyList<String>() to "jobs not read: at most $maxJobs run(s) per sweep"
            else -> {
                jobLookups++
                jobsOf(watch, filter, node)
            }
        }
        val candidates = ArrayList<Candidate>()
        for (node in listed) {
            val diagnostic = diagnose(node, known[fingerprintOf(filter, node)])
            candidates += candidateOf(filter, source, node, until, diagnostic.first, diagnostic.second)
        }

        // Runs a previous sweep saw in progress that are no longer on the page: read by id (they may have finished, failed, or vanished).
        val listedPrints = candidates.map { it.fingerprint }.toSet()
        val stillRunning = known.values.filter {
            it.status == IncidentStatus.DETECTED && RunState.kindOf(it.attributes) == RunState.Kind.RUNNING && it.fingerprint !in listedPrints
        }
        for (item in stillRunning.take(props.maxFollowUps.coerceIn(0, MAX_RUNS))) {
            val id = item.fingerprint.substringAfterLast('#').toLongOrNull() ?: continue
            val node = try {
                github.workflowRun(watch.namespaceId, watch.owner, filter.owner, filter.repo, id)
            } catch (e: GithubApiException) {
                // A 404 is ambiguous: a run GitHub deleted, or a repository the token can no longer read (access revoked, integration or
                // grant changed). It is NEVER taken for "the run is gone": the sweep fails with what to check, the item keeps its state, and
                // the next sweep asks again. If the run really was deleted, muting the item in the cockpit stops the follow-up.
                if (e.notFound) {
                    throw GithubApiException(
                        e.errorType,
                        "${e.message} The run $id of ${filter.slug} was seen running by an earlier sweep: check that the GITHUB_TOKEN of the watch " +
                            "owner can still read ${filter.slug}; if the run was deleted on GitHub, mute its item (${item.fingerprint}) in the cockpit.",
                        notFound = true,
                    )
                }
                throw e
            }
            val diagnostic = diagnose(node, item)
            candidates += candidateOf(filter, source, node, until, diagnostic.first, diagnostic.second)
        }
        // Never a snapshot: a run absent from a truncated page is not gone, and no run is ever reported gone by this source.
        return GatherPage(candidates, truncated, nextCursor = null)
    }

    override fun link(source: WatchSource, candidate: Candidate): String? =
        (candidate.attributes[URL] as? String)?.takeIf { HTTP.matches(it) }

    // ---------------------------------------------------------------------------------------------

    private fun idOf(node: JsonNode): Long =
        node.path("id").takeIf { it.isIntegralNumber }?.asLong()
            ?: throw GithubApiException(
                GithubClient.UNREADABLE,
                "GitHub: a workflow run of the answer has no id: check keepPaths of listWorkflowRuns in the GITHUB_API integration",
            )

    private fun fingerprintOf(filter: RunFilter, node: JsonNode) = "github-run:${filter.slug.lowercase()}#${idOf(node)}"

    /** A failed run whose failure Slack was not told yet: only then are its jobs worth a call (never for a baseline run left as it was). */
    private fun needsJobs(node: JsonNode, known: io.whozoss.durable.domain.WorkItem?): Boolean {
        val state = RunState.kindOf(node.path("status").textValue(), node.path("conclusion").textValue())
        if (state != RunState.Kind.FAILURE) return false
        val attempt = node.path("run_attempt").asInt(1)
        if (known?.status == IncidentStatus.BASELINE && attempt <= RunState.attempt(known.attributes)) return false
        val event = RunState.event(state, attempt, node.path("conclusion").asText(""), notifySuccess = false)
        return known == null || RunState.notifiedOf(known.attributes) != event
    }

    /** (failing jobs, note). Best effort: the alert never depends on it, a job read that fails only leaves a note. */
    private fun jobsOf(watch: Watch, filter: RunFilter, node: JsonNode): Pair<List<String>, String?> =
        try {
            val jobs = github.runJobs(watch.namespaceId, watch.owner, filter.owner, filter.repo, idOf(node))
            val failed = jobs.filter { it.path("conclusion").asText("").lowercase() in RunState.FAILURE_CONCLUSIONS }.take(MAX_JOBS).map { job ->
                val step = job.path("steps").firstOrNull { it.path("conclusion").asText("").lowercase() in RunState.FAILURE_CONCLUSIONS }
                Scrubber.scrub(job.path("name").asText("?").take(100) + (step?.let { " → step ${it.path("name").asText("?").take(100)}" }.orEmpty()))
            }
            failed to null
        } catch (e: GithubApiException) {
            emptyList<String>() to "jobs not read: ${e.message?.take(160)}"
        }

    private fun candidateOf(filter: RunFilter, source: WatchSource, node: JsonNode, until: Instant, failedJobs: List<String>, note: String?): Candidate {
        val id = idOf(node)
        val status = node.path("status").textValue()
        val conclusion = node.path("conclusion").textValue()
        val state = RunState.kindOf(status, conclusion)
        val attempt = node.path("run_attempt").asInt(1).coerceAtLeast(1)
        val created = instant(node.path("created_at").textValue()) ?: until
        val updated = maxOf(instant(node.path("updated_at").textValue()) ?: until, created)
        val workflow = node.path("name").asText("workflow").take(100)
        val branch = node.path("head_branch").textValue()
        val number = node.path("run_number").asInt(0)
        val sha = node.path("head_sha").asText("").take(7)
        val title = node.path("display_title").asText("").take(150)
        return Candidate(
            fingerprint = fingerprintOf(filter, node),
            sourceId = source.id,
            sourceKind = kind,
            title = Scrubber.scrub("$workflow #$number${branch?.let { " · $it" }.orEmpty()}").take(200),
            count = 1,
            firstSeen = created,
            lastSeen = updated,
            evidence = listOf(
                EvidenceSample(
                    timestamp = updated, service = null, status = conclusion ?: status,
                    message = Scrubber.scrub(
                        "Run $id of $workflow (#$number, attempt $attempt) on ${branch ?: "?"} at $sha: ${status ?: "?"}/${conclusion ?: "-"}. $title" +
                            failedJobs.joinToString("") { "\nFailed: $it" } + (note?.let { "\n($it)" }.orEmpty()),
                    ).take(EVIDENCE_MAX),
                ),
            ),
            attributes = buildMap<String, Any?> {
                put(RunState.STATE, state.name)
                status?.let { put(RunState.STATUS, it) }
                conclusion?.let { put(RunState.CONCLUSION, it) }
                put(RunState.ATTEMPT, attempt)
                put("status", conclusion ?: status ?: "?")
                put("workflow", workflow)
                branch?.let { put("branch", it) }
                node.path("event").textValue()?.let { put("event", it) }
                put("runNumber", number)
                put("runId", id)
                if (sha.isNotEmpty()) put("sha", sha)
                if (title.isNotBlank()) put("runTitle", Scrubber.scrub(title))
                node.path("actor").path("login").textValue()?.let { put("actor", it) }
                put("repo", "${filter.owner}/${filter.repo}")
                node.path("html_url").textValue()?.let { put(URL, it) }
                put(RunState.FAILED_JOBS, failedJobs)
                note?.let { put(RunState.DIAGNOSTIC_NOTE, it) }
                put(RunState.NOTIFY_SUCCESS, filter.notifySuccess)
            },
            externalKey = "${filter.owner}/${filter.repo}:run:$id",
        )
    }

    private fun instant(text: String?): Instant? = text?.let { runCatching { Instant.parse(it) }.getOrNull() }

    companion object {
        const val WORKFLOW = "workflow"
        const val BRANCH = "branch"
        const val EVENT = "event"
        const val ACTOR = "actor"
        const val REPO = "repo"
        const val URL = "url"
        private const val RUN_PAGE = 25
        private const val MAX_RUNS = 200
        private const val LIST_RESULT_LIMIT = 1000
        private const val MAX_JOBS = 3
        private const val EVIDENCE_MAX = 2000
        private val HTTP = Regex("^https?://[^\\s<>|]+$", RegexOption.IGNORE_CASE)
    }
}

/** The filter of a source of runs, read from its `config` (strict: an unknown or malformed option is refused, never ignored). */
internal data class RunFilter(
    val owner: String,
    val repo: String,
    val workflow: String?,
    val branch: String?,
    val event: String?,
    val actor: String?,
    val notifySuccess: Boolean,
) {
    val slug: String get() = "$owner/$repo"

    fun toSource(): WatchSource {
        val readable = listOfNotNull(
            "repo:$slug", workflow?.let { "workflow:$it" }, branch?.let { "branch:$it" }, event?.let { "event:$it" }, actor?.let { "actor:$it" },
        ).joinToString(" ")
        return WatchSource(
            id = "gh-actions-" + Integer.toHexString(readable.lowercase().hashCode()),
            kind = SourceKind.GITHUB_ACTIONS,
            title = "Runs of $slug" + listOfNotNull(workflow, branch).joinToString("") { " · $it" },
            query = readable,
            config = buildMap<String, Any?> {
                put(GithubActionsAdapter.REPO, slug)
                put(GithubActionsAdapter.WORKFLOW, workflow.orEmpty())
                put(GithubActionsAdapter.BRANCH, branch.orEmpty())
                put(GithubActionsAdapter.EVENT, event.orEmpty())
                put(GithubActionsAdapter.ACTOR, actor.orEmpty())
                put(RunState.NOTIFY_SUCCESS, notifySuccess)
            },
        )
    }

    companion object {
        private val REPO = Regex("^([A-Za-z0-9_.-]{1,100})/([A-Za-z0-9_.-]{1,100})$")
        private val WORKFLOW = Regex("^[A-Za-z0-9_.-]{1,100}$")
        private val VALUE = Regex("^[A-Za-z0-9_./@+=,:-]{1,200}$")
        private val ALLOWED = setOf(
            GithubActionsAdapter.REPO, GithubActionsAdapter.WORKFLOW, GithubActionsAdapter.BRANCH, GithubActionsAdapter.EVENT,
            GithubActionsAdapter.ACTOR, RunState.NOTIFY_SUCCESS,
        )

        fun of(source: WatchSource): RunFilter {
            val unknown = source.config.keys - ALLOWED
            require(unknown.isEmpty()) { "Unknown option(s) for GitHub Actions: ${unknown.joinToString()} (allowed: ${ALLOWED.sorted().joinToString()})" }
            val repo = text(source, GithubActionsAdapter.REPO)
            val match = repo?.let { REPO.matchEntire(it) } ?: throw IllegalArgumentException("The GitHub Actions source has no valid repository (owner/name)")
            val workflow = text(source, GithubActionsAdapter.WORKFLOW)
            require(workflow == null || WORKFLOW.matches(workflow)) { "Invalid workflow '$workflow': a file name (ci.yml) or an id" }
            return RunFilter(
                owner = match.groupValues[1],
                repo = match.groupValues[2],
                workflow = workflow,
                branch = value(source, GithubActionsAdapter.BRANCH),
                event = value(source, GithubActionsAdapter.EVENT),
                actor = value(source, GithubActionsAdapter.ACTOR),
                notifySuccess = when (val v = source.config[RunState.NOTIFY_SUCCESS]) {
                    null -> false
                    is Boolean -> v
                    is String -> v.equals("true", ignoreCase = true).also { require(v.equals("true", true) || v.equals("false", true) || v.isEmpty()) { "notifySuccess must be true or false" } }
                    else -> throw IllegalArgumentException("notifySuccess must be true or false")
                },
            )
        }

        private fun text(source: WatchSource, key: String): String? = (source.config[key] as? String)?.trim()?.takeIf { it.isNotEmpty() }

        private fun value(source: WatchSource, key: String): String? =
            text(source, key)?.also { require(VALUE.matches(it)) { "Invalid $key '$it'" } }

        /** From the filters of the GitHub UI (`branch:main event:push`) or of the text form; what is not understood is listed in [ignored]. */
        fun ofUi(owner: String, repo: String, workflow: String?, query: String?, ignored: MutableList<String>): RunFilter {
            var wf = workflow
            var branch: String? = null
            var event: String? = null
            var actor: String? = null
            query.orEmpty().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach { token ->
                val name = token.substringBefore(':', "").lowercase()
                val value = token.substringAfter(':', "").trim('"')
                when {
                    value.isEmpty() -> ignored += "$token (not a filter)"
                    name == "workflow" -> wf = value
                    name == "branch" -> branch = value
                    name == "event" -> event = value
                    name == "actor" -> actor = value
                    name == "status" || name == "is" -> ignored += "$token (every status is read to follow transitions)"
                    else -> ignored += "$token (filter not supported)"
                }
            }
            val filter = RunFilter(owner, repo.removeSuffix(".git"), wf, branch, event, actor, notifySuccess = false)
            of(filter.toSource())
            return filter
        }
    }
}
