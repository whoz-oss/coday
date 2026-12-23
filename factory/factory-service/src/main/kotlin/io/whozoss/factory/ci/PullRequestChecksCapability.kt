package io.whozoss.factory.ci

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.factory.capability.CapabilityOutcome
import io.whozoss.factory.capability.GITHUB_PR_CHECKS
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.verification.redaction.SecretRedaction
import java.nio.file.Path
import org.springframework.stereotype.Component

/**
 * Deterministic CI-check capability: reads the GitHub checks of the pull request opened for the run branch and
 * answers PASS / FAIL / still-pending WITHOUT any LLM call and without spawning a process.
 * Repository and branch come from local Git, or AgentOS, with repository configuration as a final fallback.
 *
 * The GitHub credential is resolved first, at every poll, as Run -> Workstream -> GitHub key by [credentials]: no key
 * for the workstream refuses the step (`CI_GITHUB_KEY_MISSING`), an undecryptable key too (`CI_GITHUB_KEY_UNREADABLE`).
 * No other key, environment variable or `gh` login is ever tried.
 *
 * Only a real CI verdict is a [CapabilityOutcome.CiChecksCompleted]: red checks, or a confirmed merge conflict
 * (`mergeable=false` and `mergeable_state=dirty`, whatever the checks say). Everything else is either
 * [CapabilityOutcome.ExternalPending] (the condition may settle: checks still running or not conclusive, head not
 * pushed yet, transient or rate-limited GitHub) or [CapabilityOutcome.CodeRefused] (missing configuration, no PR,
 * draft PR, repository not allowed, auth error): a refusal blocks the step and never triggers a correction return.
 *
 * Verdict rules, on the LATEST run of each check name (a rerun replaces an older run):
 *  - red: `failure`, `timed_out`, `startup_failure`, or a commit status `failure` / `error`;
 *  - not a verdict: `cancelled`, `stale`, `action_required` (or an unknown conclusion): the step keeps polling
 *    (`CI_CHECKS_NOT_CONCLUSIVE`) so a rerun or a newer push can settle it;
 *  - green: `success`, `neutral`, `skipped` and a commit status `success`.
 *
 * With green checks and no confirmed conflict the verdict also needs GitHub's mergeability to be known
 * (`PR_MERGEABILITY_UNKNOWN` otherwise) and the GraphQL `reviewDecision` not to be `REVIEW_REQUIRED` or
 * `CHANGES_REQUESTED` (`PR_APPROVAL_REQUIRED` / `PR_CHANGES_REQUESTED`: the step waits for a human). A null decision
 * means no approval is required. `blocked`, `behind`, `unstable` with `mergeable=true` are never a conflict nor a wait.
 * A red CI or a conflict is evaluated before the approval, so a pending review never masks them.
 */
@Component
class PullRequestChecksCapability(
    private val properties: GitHubChecksProperties,
    private val client: GitHubChecksClient,
    private val credentials: GitHubCredentialResolver,
    private val proxy: AgentOsProxyClient? = null,
) {

    fun check(stepId: String, repoRoot: Path, context: PullRequestChecksContext? = null): CapabilityOutcome {
        val organizationId = context?.organizationId
        val workstreamId = context?.workstreamId
        if (organizationId == null || workstreamId == null) {
            return refused(stepId, KEY_MISSING_CODE, keyMissingMessage(workstreamId ?: "unknown"))
        }
        val credential = when (val resolution = credentials.resolve(organizationId, workstreamId)) {
            is GitHubCredentialResolution.Resolved -> resolution.credential
            is GitHubCredentialResolution.Missing -> return refused(stepId, KEY_MISSING_CODE, keyMissingMessage(resolution.workstreamId))
            is GitHubCredentialResolution.Unreadable -> return refused(
                stepId, "CI_GITHUB_KEY_UNREADABLE",
                "The GitHub key '${resolution.keyName}' cannot be decrypted (server encryption key changed?). Replace its token in the Factory Admin page.",
            )
        }
        val token = credential.token
        val fromOrigin = GitWorktreeReader.githubOrigin(repoRoot)
        val remoteRepository = if (fromOrigin == null && proxy != null && context.namespaceId != null) {
            try {
                (proxy.fetchNamespaceGit(context.namespaceId, context.actorId)?.get("repositoryUrl") as? String)
                    ?.let(GitWorktreeReader::parseGithubRemote)
            } catch (_: Exception) {
                return agentOsUnavailable(stepId)
            }
        } else null
        val (owner, repo) = fromOrigin ?: remoteRepository
            ?: properties.repository.split('/').takeIf { it.size == 2 && it.all(String::isNotBlank) }?.let { it[0] to it[1] }
            ?: return refused(stepId, "CI_REPOSITORY_UNRESOLVED", "The GitHub repository of the run worktree could not be resolved.")
        val allowed = properties.effectiveAllowedRepositories
        if (allowed.isNotEmpty() && allowed.none { it.equals("$owner/$repo", ignoreCase = true) }) {
            return refused(stepId, "CI_REPOSITORY_NOT_ALLOWED", "The repository of the run worktree is not allowed for CI checks.")
        }
        val localBranch = GitWorktreeReader.branch(repoRoot)
        val workspace = if (localBranch == null && proxy != null && context.rootCaseId != null) {
            try {
                proxy.fetchWorkspaceChanges(context.rootCaseId, context.actorId)
            } catch (_: Exception) {
                return agentOsUnavailable(stepId)
            }
        } else null
        if (workspace?.get("error") != null) {
            return agentOsUnavailable(stepId)
        }
        val branch = localBranch ?: workspace?.takeIf { it["equipped"] == true && it["status"] == "READY" }
            ?.get("branch")?.let { it as? String }?.takeIf { it.isNotBlank() }
            ?: return refused(stepId, "CI_BRANCH_UNRESOLVED", "The run worktree has no attached branch.")

        val pullRequest = when (val found = client.findOpenPullRequest(token, owner, repo, branch)) {
            is GitHubResult.Ok -> found.value ?: return refused(stepId, "CI_PR_NOT_FOUND", "No open or merged pull request exists for branch '$branch'.")
            is GitHubResult.Transient -> return transient(stepId, found)
            is GitHubResult.Refused -> return githubRefused(stepId, found, credential)
        }
        // When auto-merge is enabled, the PR can be merged between two polls once required checks turn green.
        // A merged PR on the current local HEAD (or when local HEAD is unknown) has passed its merge gate and is green.
        val localHead = GitWorktreeReader.head(repoRoot)
        if (pullRequest.merged && (localHead == null || localHead.equals(pullRequest.headSha, ignoreCase = true))) {
            return CapabilityOutcome.CiChecksCompleted(
                stepId = stepId,
                passed = true,
                prNumber = pullRequest.number,
                prUrl = pullRequest.url,
                headSha = pullRequest.headSha,
                branch = branch,
                checks = listOf(checkEntry("pull-request-merged", "completed", "success", pullRequest.url)),
                failedChecks = emptyList(),
            )
        }
        if (pullRequest.draft) {
            return refused(stepId, "CI_PR_IS_DRAFT", "Pull request #${pullRequest.number} is a draft: its CI is skipped. Mark it ready for review first.")
        }
        if (localHead != null && !localHead.equals(pullRequest.headSha, ignoreCase = true)) {
            return pending(
                stepId, "CI_HEAD_NOT_PUSHED",
                "The pull request head ${pullRequest.headSha.take(SHORT_SHA)} differs from the local HEAD ${localHead.take(SHORT_SHA)}.",
                facts = mapOf("prNumber" to pullRequest.number, "headSha" to pullRequest.headSha, "localHead" to localHead),
                category = CATEGORY_CI_RUNNING,
            )
        }

        // Re-observed at every poll: GET /pulls/{n} also makes GitHub recompute the mergeability against the base branch.
        val state = when (val result = client.pullRequestState(token, owner, repo, pullRequest.number)) {
            is GitHubResult.Ok -> result.value
            is GitHubResult.Transient -> return transient(stepId, result)
            is GitHubResult.Refused -> return githubRefused(stepId, result, credential)
        }
        if (!state.headSha.equals(pullRequest.headSha, ignoreCase = true)) {
            // A push landed between the list and the detail read: neither observation is a verdict on the other.
            return pending(
                stepId, "PR_HEAD_CHANGED",
                "The pull request head moved from ${pullRequest.headSha.take(SHORT_SHA)} to ${state.headSha.take(SHORT_SHA)} while it was read.",
                facts = mapOf("prNumber" to pullRequest.number, "headSha" to pullRequest.headSha) + observedState(state, null),
                category = CATEGORY_GITHUB_COMPUTING,
            )
        }
        val conflictConfirmed = state.mergeable == false && state.mergeableState == STATE_DIRTY
        val mergeabilityUnknown = !conflictConfirmed && (state.mergeable == null || state.mergeableState == STATE_UNKNOWN)

        val allRuns = when (val result = client.checkRuns(token, owner, repo, pullRequest.headSha)) {
            is GitHubResult.Ok -> result.value
            is GitHubResult.Transient -> return transient(stepId, result)
            is GitHubResult.Refused -> return githubRefused(stepId, result, credential)
        }
        val statuses = when (val result = client.statuses(token, owner, repo, pullRequest.headSha)) {
            is GitHubResult.Ok -> result.value
            is GitHubResult.Transient -> return transient(stepId, result)
            is GitHubResult.Refused -> return githubRefused(stepId, result, credential)
        }
        val runs = latestRunPerName(allRuns)

        val checks = runs.map { run ->
            checkEntry(run.path("name").asText(), run.path("status").asText(), run.path("conclusion").asText(""), run.path("html_url").asText(""))
        } + statuses.map { status ->
            val statusState = status.path("state").asText()
            checkEntry(status.path("context").asText(), if (statusState == "pending") "in_progress" else "completed", statusState, status.path("target_url").asText(""))
        }
        val pendingCount = checks.count { it["status"] != "completed" }
        val checksSettled = checks.isNotEmpty() && pendingCount == 0
        val redRuns = runs.filter { it.path("conclusion").asText() in RED_CONCLUSIONS }
        val redStatuses = statuses.filter { it.path("state").asText() in RED_STATES }

        // A confirmed conflict is a verdict whatever the checks say (green, red, running or none at all): the PR can
        // never be merged as it is. The failed checks are only listed when the checks are settled and red.
        if (conflictConfirmed) {
            return CapabilityOutcome.CiChecksCompleted(
                stepId = stepId,
                passed = false,
                prNumber = pullRequest.number,
                prUrl = pullRequest.url,
                headSha = pullRequest.headSha,
                branch = branch,
                checks = checks.take(MAX_CHECKS),
                failedChecks = if (checksSettled) collectFailedChecks(token, owner, repo, redRuns, redStatuses) else emptyList(),
                conflict = mapOf(
                    "repository" to "$owner/$repo",
                    "prNumber" to pullRequest.number,
                    "prUrl" to pullRequest.url,
                    "baseRef" to state.baseRef,
                    "baseSha" to state.baseSha,
                    "headRef" to state.headRef,
                    "headSha" to pullRequest.headSha,
                    "mergeableState" to state.mergeableState,
                ),
                pullRequestState = observedState(state, null),
            )
        }

        if (checks.isEmpty() || pendingCount > 0) {
            return pending(
                stepId, "CI_CHECKS_PENDING",
                if (checks.isEmpty()) "No check has been reported for ${pullRequest.headSha.take(SHORT_SHA)} yet." else "$pendingCount of ${checks.size} checks are still running.",
                facts = mapOf("prNumber" to pullRequest.number, "headSha" to pullRequest.headSha, "total" to checks.size, "pending" to pendingCount) + observedState(state, null),
                category = CATEGORY_CI_RUNNING,
            )
        }

        if (redRuns.isEmpty() && redStatuses.isEmpty()) {
            val inconclusive = runs.filter { it.path("conclusion").asText() !in GREEN_CONCLUSIONS }
            if (inconclusive.isNotEmpty()) {
                return pending(
                    stepId, "CI_CHECKS_NOT_CONCLUSIVE",
                    "${inconclusive.size} checks have no verdict (${inconclusive.map { it.path("conclusion").asText() }.distinct().joinToString()}): waiting for a rerun or a new push.",
                    facts = mapOf("prNumber" to pullRequest.number, "headSha" to pullRequest.headSha, "inconclusive" to inconclusive.map { it.path("name").asText() }) + observedState(state, null),
                    category = CATEGORY_CI_RUNNING,
                )
            }
        }

        val failedChecks = collectFailedChecks(token, owner, repo, redRuns, redStatuses)
        if (failedChecks.isNotEmpty()) {
            return CapabilityOutcome.CiChecksCompleted(
                stepId = stepId,
                passed = false,
                prNumber = pullRequest.number,
                prUrl = pullRequest.url,
                headSha = pullRequest.headSha,
                branch = branch,
                checks = checks.take(MAX_CHECKS),
                failedChecks = failedChecks,
                pullRequestState = observedState(state, null),
            )
        }

        // Green checks and no confirmed conflict: the remaining gates are GitHub's mergeability, then required approvals.
        if (mergeabilityUnknown) {
            return pending(
                stepId, "PR_MERGEABILITY_UNKNOWN",
                "GitHub is still computing whether pull request #${pullRequest.number} can be merged.",
                facts = mapOf("prNumber" to pullRequest.number, "headSha" to pullRequest.headSha) + observedState(state, null),
                category = CATEGORY_GITHUB_COMPUTING,
            )
        }
        // A GraphQL failure is never read as "no review required": it is transient or refused, like any GitHub call.
        val reviewDecision = when (val result = client.reviewDecision(token, owner, repo, pullRequest.number)) {
            is GitHubResult.Ok -> result.value
            is GitHubResult.Transient -> return transient(stepId, result)
            is GitHubResult.Refused -> return githubRefused(stepId, result, credential)
        }
        val approvalReason = when (reviewDecision) {
            REVIEW_REQUIRED -> "PR_APPROVAL_REQUIRED" to "Pull request #${pullRequest.number} is waiting for a required approval."
            CHANGES_REQUESTED -> "PR_CHANGES_REQUESTED" to "Pull request #${pullRequest.number} has requested changes: waiting for an approval."
            else -> null
        }
        if (approvalReason != null) {
            return pending(
                stepId, approvalReason.first, approvalReason.second,
                facts = mapOf("prNumber" to pullRequest.number, "headSha" to pullRequest.headSha) + observedState(state, reviewDecision),
                category = CATEGORY_APPROVAL_REQUIRED,
            )
        }
        return CapabilityOutcome.CiChecksCompleted(
            stepId = stepId,
            passed = true,
            prNumber = pullRequest.number,
            prUrl = pullRequest.url,
            headSha = pullRequest.headSha,
            branch = branch,
            checks = checks.take(MAX_CHECKS),
            failedChecks = emptyList(),
            pullRequestState = observedState(state, reviewDecision),
        )
    }

    /** What GitHub reported about the pull request, as diagnosis facts; absent values are left out. */
    private fun observedState(state: GitHubPullRequestState, reviewDecision: String?): Map<String, Any?> =
        listOf(
            "mergeable" to state.mergeable,
            "mergeableState" to state.mergeableState,
            "reviewDecision" to reviewDecision,
        ).filter { it.second != null }.toMap()

    /** The red check runs (with a redacted log tail, within the poll budget) and red commit statuses. */
    private fun collectFailedChecks(
        token: String,
        owner: String,
        repo: String,
        redRuns: List<JsonNode>,
        redStatuses: List<JsonNode>,
    ): List<Map<String, Any?>> {
        val deadlineNanos = System.nanoTime() + properties.pollBudgetMs * NANOS_PER_MILLI
        return redRuns.mapIndexed { index, run ->
            val withLog = index < properties.maxFailedJobsWithLogs && System.nanoTime() < deadlineNanos
            failedRun(token, owner, repo, run, withLog)
        } + redStatuses.map { status ->
            mapOf<String, Any?>(
                "name" to status.path("context").asText(), "conclusion" to status.path("state").asText(),
                "url" to status.path("target_url").asText(""), "summary" to SecretRedaction.redact(status.path("description").asText("")),
            )
        }
    }

    /** A rerun replaces an older run of the same name: keep the highest `started_at`, then the highest id. */
    private fun latestRunPerName(runs: List<JsonNode>): List<JsonNode> =
        runs.groupBy { it.path("name").asText() }.values.map { sameName ->
            sameName.maxWith(compareBy<JsonNode> { it.path("started_at").asText("") }.thenBy { it.path("id").asLong(0) })
        }

    /** A failed check run with its summary and, for a GitHub Actions job, the redacted tail of its log. */
    private fun failedRun(token: String, owner: String, repo: String, run: JsonNode, withLog: Boolean): Map<String, Any?> {
        val entry = linkedMapOf<String, Any?>(
            "name" to run.path("name").asText(),
            "conclusion" to run.path("conclusion").asText(),
            "url" to run.path("html_url").asText(""),
            "summary" to SecretRedaction.redact(run.path("output").path("summary").asText("")).take(SUMMARY_CHARS),
        )
        if (withLog && run.path("app").path("slug").asText() == "github-actions" && run.path("id").canConvertToLong()) {
            when (val log = client.jobLogTail(token, owner, repo, run.path("id").asLong(), properties.logExcerptBytes)) {
                is GitHubResult.Ok -> {
                    // Redaction runs AFTER the tail was trimmed to a line boundary, so no secret is cut in two.
                    entry["logExcerpt"] = SecretRedaction.redact(log.value.text)
                    entry["logTruncated"] = log.value.truncated
                }
                // Logs are a best effort: the failed check itself is already a sufficient verdict.
                is GitHubResult.Transient, is GitHubResult.Refused -> entry["logExcerpt"] = null
            }
        }
        return entry
    }

    private fun checkEntry(name: String, status: String, conclusion: String, url: String): Map<String, Any?> =
        mapOf("name" to name, "status" to status, "conclusion" to conclusion, "url" to url)

    private fun pending(
        stepId: String,
        reason: String,
        summary: String,
        retryAfterSeconds: Int? = null,
        facts: Map<String, Any?> = emptyMap(),
        category: String? = null,
    ) = CapabilityOutcome.ExternalPending(
        stepId, source = "ci-checks", reason = reason, summary = summary,
        retryAfterSeconds = retryAfterSeconds, facts = facts, category = category,
    )

    private fun agentOsUnavailable(stepId: String) = pending(
        stepId, "CI_AGENTOS_TRANSIENT", "AgentOS is temporarily unavailable to resolve the run workspace.",
        category = CATEGORY_GITHUB_UNAVAILABLE,
    )

    /** A transient or rate-limited GitHub answer: poll again, after the delay GitHub asked for when it said so. */
    private fun transient(stepId: String, result: GitHubResult.Transient) = pending(
        stepId, "CI_GITHUB_TRANSIENT: ${result.reason}", "GitHub is temporarily unavailable.",
        retryAfterSeconds = result.retryAfterSeconds, category = CATEGORY_GITHUB_UNAVAILABLE,
    )

    private fun refused(stepId: String, code: String, message: String) =
        CapabilityOutcome.CodeRefused(stepId, GITHUB_PR_CHECKS, code, message)

    /** The refusal names the key that was used (never its token) so an administrator knows which one to fix. */
    private fun githubRefused(stepId: String, refusal: GitHubResult.Refused, credential: GitHubCredential) =
        if (refusal.code == 0) {
            refused(stepId, "CI_GITHUB_UNTRUSTED_URL", "GitHub returned a URL outside the configured API origin; it was not followed.")
        } else {
            refused(
                stepId, "CI_GITHUB_REFUSED",
                "GitHub refused the request with the GitHub key '${credential.keyName}' (HTTP ${refusal.code}).",
            )
        }

    private fun keyMissingMessage(workstreamId: String) =
        "No GitHub key is assigned to workstream '$workstreamId'. Assign one in the Factory Admin page."

    private companion object {
        const val KEY_MISSING_CODE = "CI_GITHUB_KEY_MISSING"
        const val SHORT_SHA = 8
        const val MAX_CHECKS = 100
        const val SUMMARY_CHARS = 2_000
        const val NANOS_PER_MILLI = 1_000_000L
        const val STATE_DIRTY = "dirty"
        const val STATE_UNKNOWN = "unknown"
        const val REVIEW_REQUIRED = "REVIEW_REQUIRED"
        const val CHANGES_REQUESTED = "CHANGES_REQUESTED"
        const val CATEGORY_CI_RUNNING = "ci_running"
        const val CATEGORY_GITHUB_COMPUTING = "github_computing"
        const val CATEGORY_APPROVAL_REQUIRED = "approval_required"
        const val CATEGORY_GITHUB_UNAVAILABLE = "github_unavailable"
        val RED_CONCLUSIONS = setOf("failure", "timed_out", "startup_failure")
        val GREEN_CONCLUSIONS = setOf("success", "neutral", "skipped")
        val RED_STATES = setOf("failure", "error")
    }
}
