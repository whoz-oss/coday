package io.whozoss.factory.casegit

import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import org.springframework.stereotype.Component

/** The outcome of a case-git code step: a verdict, the call log (kept as evidence), the PR when one was opened. */
data class CaseGitRun(
    val operation: String,
    val passed: Boolean,
    val log: String,
    val failure: String? = null,
    val pullRequestUrl: String? = null,
    val pullRequestNumber: Int? = null,
)

/** What `GIT__git_status` says about the worktree, parsed from its fixed wording. */
internal data class GitStatus(val branch: String?, val head: String?, val pushedAtHead: Boolean, val hasChanges: Boolean) {
    companion object {
        private val ON_BRANCH = Regex("^On branch (\\S+) at (\\S+)", RegexOption.MULTILINE)
        private val DETACHED = Regex("^HEAD is detached at (\\S+)", RegexOption.MULTILINE)

        fun parse(output: String): GitStatus? {
            val onBranch = ON_BRANCH.find(output)
            val detached = DETACHED.find(output)
            if (onBranch == null && detached == null) return null
            return GitStatus(
                branch = onBranch?.groupValues?.get(1),
                head = onBranch?.groupValues?.get(2) ?: detached?.groupValues?.get(1),
                pushedAtHead = "The branch matches the last pushed or fetched commit" in output,
                hasChanges = "No local changes" !in output,
            )
        }
    }
}

/**
 * Factory-owned Git steps of a run, done in code through AgentOS app tool calls in the run's **root case**,
 * where the agent steps worked: the `GIT` integration is bound to that case family's worktree and uses the
 * credentials of the user owning the run. This replaces the Gitay and PR-author agent steps: the branch name,
 * the commit message and the PR content are all known by Factory, an LLM only added cost and a way to fail.
 */
@Component
class CaseGitOperations(private val tools: AppTools) {

    /** `create-case-branch`: the run's worktree on [branch], created at the current commit when detached. */
    fun ensureBranch(namespaceId: String, caseId: String, branch: String): CaseGitRun {
        val log = StringBuilder()
        val status = status(namespaceId, caseId, log) ?: return fail(CREATE_CASE_BRANCH, log, "could not read the worktree status")
        when (status.branch) {
            branch -> return CaseGitRun(CREATE_CASE_BRANCH, true, log.append("Already on $branch, nothing to do.").toString())
            null -> Unit
            else -> return fail(CREATE_CASE_BRANCH, log, "the worktree is on branch '${status.branch}', expected detached HEAD or '$branch'")
        }
        val created = call(namespaceId, caseId, "git_create_branch", mapOf("name" to branch), log)
            ?: return fail(CREATE_CASE_BRANCH, log, "branch creation refused")
        val after = status(namespaceId, caseId, log)
        if (after?.branch != branch || after.head != status.head) {
            return fail(CREATE_CASE_BRANCH, log, "after '$created' the worktree is not on $branch at ${status.head}")
        }
        return CaseGitRun(CREATE_CASE_BRANCH, true, log.toString())
    }

    /**
     * `open-pull-request`: commits what the agents left uncommitted, pushes the branch and opens a **draft**
     * pull request. Never on another branch than [branch], never merges. Safe to replay: a branch already
     * committed and pushed goes straight to the PR tool, which returns the branch's open pull request.
     *
     * When [ticket] is given, coday-durable is told about the PR once it is open (`CODAY_DURABLE__record_pull_request`, with the
     * optional [summary]): best-effort, see [notifyPullRequest].
     */
    fun openPullRequest(
        namespaceId: String,
        caseId: String,
        branch: String,
        commitMessage: String,
        title: String,
        body: String,
        ticket: String? = null,
        summary: String? = null,
    ): CaseGitRun {
        val log = StringBuilder()
        val status = status(namespaceId, caseId, log) ?: return fail(OPEN_PULL_REQUEST, log, "could not read the worktree status")
        if (status.branch != branch) {
            return fail(OPEN_PULL_REQUEST, log, "the worktree is on '${status.branch ?: "detached HEAD"}', expected '$branch'")
        }
        if (status.hasChanges) {
            call(namespaceId, caseId, "git_commit", mapOf("message" to commitMessage), log)
                ?: return fail(OPEN_PULL_REQUEST, log, "commit refused")
        }
        if (status.hasChanges || !status.pushedAtHead) {
            call(namespaceId, caseId, "git_push", emptyMap(), log) ?: return fail(OPEN_PULL_REQUEST, log, "push refused")
        }
        val opened = call(
            namespaceId, caseId, "git_create_pull_request",
            mapOf("title" to title.take(MAX_TITLE), "body" to body, "draft" to true), log,
        ) ?: return fail(OPEN_PULL_REQUEST, log, "pull request refused")
        val match = OPENED.find(opened)
            ?: return fail(OPEN_PULL_REQUEST, log, "AgentOS answered without a pull request URL")
        val number = match.groupValues[1].toInt()
        val url = match.groupValues[2]
        if (!ticket.isNullOrBlank()) notifyPullRequest(namespaceId, ticket.trim(), url, number, summary, log)
        return CaseGitRun(OPEN_PULL_REQUEST, true, log.toString(), pullRequestNumber = number, pullRequestUrl = url)
    }

    /**
     * Tells coday-durable (AgentOS app tool call, namespace integration `CODAY_DURABLE`, so no case) which pull request fixes [ticket].
     * BEST-EFFORT: the PR is already open and the step has passed, so a missing integration, a ticket durable does not track (404)
     * or any other refusal is only logged. Durable's own RECONCILE phase finds the PR from the workflow if this call never lands.
     * The tool is an HTTP_API one: its request body is the single `body` argument.
     */
    private fun notifyPullRequest(namespaceId: String, ticket: String, url: String, number: Int?, summary: String?, log: StringBuilder) {
        val report = buildMap<String, Any?> {
            put("ticket", ticket)
            put("url", url)
            number?.let { put("number", it) }
            summary?.trim()?.takeIf { it.isNotEmpty() }?.let { put("summary", it.take(MAX_PR_SUMMARY)) }
        }
        log.appendLine("$ $RECORD_PULL_REQUEST ${report.keys.joinToString(",")}")
        val reported = try {
            tools.call(namespaceId, null, RECORD_PULL_REQUEST, mapOf("body" to report))
        } catch (e: Exception) {
            log.appendLine("ignored (best-effort): ${e.message}")
            return
        }
        if (reported.success) {
            log.appendLine(reported.output.trim().take(MAX_LOGGED))
        } else {
            log.appendLine("ignored (best-effort): ${reported.reason}")
        }
    }

    private fun status(namespaceId: String, caseId: String, log: StringBuilder): GitStatus? =
        call(namespaceId, caseId, "git_status", emptyMap(), log)?.let(GitStatus::parse)

    /** One GIT tool call, logged; `null` when refused (the reason is in the log). */
    private fun call(namespaceId: String, caseId: String, tool: String, payload: Map<String, Any?>, log: StringBuilder): String? {
        val result = tools.call(namespaceId, caseId, "GIT__$tool", payload)
        log.appendLine("$ $tool${if (payload.isEmpty()) "" else " " + payload.keys.joinToString(",")}")
        return if (result.success) {
            log.appendLine(result.output.trim().take(MAX_LOGGED))
            result.output
        } else {
            log.appendLine("refused: ${result.reason}")
            null
        }
    }

    private fun fail(operation: String, log: StringBuilder, failure: String) =
        CaseGitRun(operation, false, log.appendLine("FAILED: $failure").toString(), failure)

    companion object {
        /** The summary of a PR sent to coday-durable is cut here (its tool accepts 1000 characters). */
        const val MAX_PR_SUMMARY = 1000
        const val RECORD_PULL_REQUEST = "CODAY_DURABLE__record_pull_request"
        const val CREATE_CASE_BRANCH = "create-case-branch"
        const val OPEN_PULL_REQUEST = "open-pull-request"
        val OPERATIONS = setOf(CREATE_CASE_BRANCH, OPEN_PULL_REQUEST)

        /**
         * The pull request of a run: the last passing `open-pull-request` code-verification evidence, whose
         * log carries GitHub's answer. `{url, number, stepId}`, or `null` while there is none.
         */
        fun pullRequestOf(evidence: List<WorkflowEvidenceItem>): Map<String, Any?>? {
            val item = evidence.lastOrNull { it.outcome == "pass" && it.source?.get("name") == OPEN_PULL_REQUEST } ?: return null
            val log = (item.facts["stdout"] as? Map<*, *>)?.get("excerpt") as? String ?: return null
            val match = OPENED.find(log) ?: return null
            return mapOf("url" to match.groupValues[2], "number" to match.groupValues[1].toInt(), "stepId" to item.stepId)
        }

        /**
         * GitCreatePullRequestTool's answer: `Opened pull request #<n>: <html_url>`, or
         * `Pull request #<n> is already open: <html_url>` when a retried step finds the one it opened.
         */
        val OPENED = Regex("(?:Opened pull request|Pull request) #(\\d+)(?: is already open)?: (\\S+)")
        private const val MAX_TITLE = 200
        private const val MAX_LOGGED = 2000
    }
}
