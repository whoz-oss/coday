package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.time.Instant

/**
 * The frozen record of ONE finished Factory execution, for the activity metrics (docs/activity-metrics-design.md § 5). Written once when the
 * execution ends, by [io.whozoss.durable.pipeline.RunRecorder]; never recomputed afterwards, so the numbers survive a purge in Factory.
 *
 * Honesty rule: a value durable could not read is NULL and named in [missing], never 0. A reader says "cost known for 42 runs of 45".
 *
 * [key] is the Factory id of the execution (a workflow id, or a parent Run id when [kind] is `run`): one record per execution, whichever
 * watch saw it first. A run durable launched itself carries the part "before the run" ([detectedAt], [ticketedAt], [source]...); a run
 * only seen by a Factory executions watch (launched elsewhere) has none of it, and [origin] says so.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class RunRecord(
    val key: String,
    /** `workflow` or `run` (a parent Run, whose fragments are summed). */
    val kind: String = "workflow",
    val workflowType: String? = null,
    val namespace: String? = null,
    val workstream: String? = null,
    /** `DURABLE` when durable launched it (an item of a FIX watch), `FACTORY` when only seen by a Factory executions watch. */
    val origin: RunOrigin = RunOrigin.FACTORY,
    val watchId: String? = null,
    val itemId: String? = null,
    /** Source kind of the item that led to the run; null for a run launched elsewhere. */
    val source: SourceKind? = null,
    val category: IncidentCategory? = null,
    val critical: Boolean? = null,
    val jiraKey: String? = null,
    /** 1 for the first run of an item, 2 after one retry... Null when the run was launched elsewhere. */
    val attempt: Int? = null,
    // -- before the run (from the item's history)
    val detectedAt: Instant? = null,
    val ticketedAt: Instant? = null,
    // -- the run (from Factory's attempts)
    val runStartedAt: Instant? = null,
    val runEndedAt: Instant? = null,
    val outcome: RunOutcome,
    /** Sum of the RUNNING intervals of every agent attempt. */
    val agentActiveMs: Long? = null,
    /** Sum of the WAITING_HUMAN intervals of every agent attempt. */
    val humanWaitMs: Long? = null,
    val agentAttempts: Int? = null,
    /** Attempts beyond the first of their step. */
    val retries: Int? = null,
    val failureCode: String? = null,
    /** Factory's failure reason, scrubbed and bounded (third-party text: data only). */
    val failureCause: String? = null,
    // -- cost (Factory `/workflows/{id}/metrics` → realCost)
    val costUsd: Double? = null,
    /** Model calls whose price was unknown: the cost is then a lower bound. */
    val unknownCostCount: Long? = null,
    val tokensIn: Long? = null,
    val tokensOut: Long? = null,
    val tokensCached: Long? = null,
    // -- the pull request (from GitHub, followed until it is closed; then frozen like the rest)
    val pullRequestUrl: String? = null,
    val prOpenedAt: Instant? = null,
    /** Merge date of a merged PR, close date of an abandoned one; null while it is open. */
    val prClosedAt: Instant? = null,
    val merged: Boolean? = null,
    val firstReviewAt: Instant? = null,
    /** Submitted reviews by people (not the PR author, not bots). */
    val reviews: Int? = null,
    val changesRequested: Int? = null,
    val commits: Int? = null,
    /** Commits somebody other than the PR author (the agent's identity) and bots added: the PR was touched up by a human. */
    val humanCommits: Int? = null,
    val additions: Int? = null,
    val deletions: Int? = null,
    val changedFiles: Int? = null,
    /** Last read of the PR in GitHub, so an open PR is read at most once per `durable.activity.pull-request-recheck-minutes`. */
    val prCheckedAt: Instant? = null,
    // -- the record itself
    val recordedAt: Instant,
    /** What could not be read (`attempts`, `cost`, `fragments`, `pullRequest`...): the values above are then null, never guessed. */
    val missing: List<String> = emptyList(),
) {
    val complete: Boolean get() = missing.isEmpty()
}

enum class RunOrigin { DURABLE, FACTORY }

/** How the execution ended: a pull request was opened, it failed, or it ended otherwise (cancelled, removed, completed without PR). */
enum class RunOutcome { PULL_REQUEST, FAILED, CANCELLED, COMPLETED }
