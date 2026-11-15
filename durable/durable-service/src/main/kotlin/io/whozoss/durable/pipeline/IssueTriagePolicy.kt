package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.judge.Judge
import io.whozoss.durable.store.IncidentRepository
import org.springframework.stereotype.Component

/**
 * The `ISSUE` profile (GitHub issues): the readiness analysis of [TicketTriagePolicy] — same criteria, same judge command, content
 * hash re-analysis (title + body + comments), baseline of the first sweep, items that left the source muted — for an item that is
 * NOT a Jira ticket: it never has a `jiraKey`, nothing is ever written to Jira, and nothing is written to GitHub either (the
 * integration is read-only). A ready issue is reported on Slack and, in mode FIX, a Factory workflow is started for it (see
 * `ActionPlanner`); an incomplete one is reported on Slack only, once per content hash.
 *
 * Three differences with a Jira ticket:
 * - an issue that was incomplete and is completed goes back to DETECTED (reported, nothing is "ticketed");
 * - an issue somebody is assigned to is never treated (never judged, never sent to Factory) unless the search itself talks about
 *   assignees (`assignee:...`): the search adds `no:assignee` by default, this is the same rule on what was already read;
 * - there is no "Ready" status to say a human triaged it: a baseline issue nobody is assigned to leaves the baseline at the next sweep
 *   and is judged like a new one, whatever the watch says (a GitHub watch is meant to pick up the open, unassigned issues; the baseline
 *   of its first sweep, when asked for, only delays that by one sweep). Issues recorded before this rule are healed the same way.
 */
@Component
class IssueTriagePolicy(incidents: IncidentRepository, judge: Judge) : TicketTriagePolicy(incidents, judge) {
    override val profile: TriageProfile = TriageProfile.ISSUE

    override val startStatus: IncidentStatus = IncidentStatus.DETECTED

    override val leftBaselineNote: String = LEFT_BASELINE_NOTE

    override fun assignedReason(candidate: Candidate, watch: Watch): String? {
        val assignee = (candidate.attributes["assignee"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val query = watch.sources.firstOrNull { it.id == candidate.sourceId }?.query.orEmpty()
        return if (assigneeAsked(query)) null else "assigned to $assignee"
    }

    override fun leavesBaseline(watch: Watch): Boolean = true

    companion object {
        private val ASSIGNEE_QUALIFIER = Regex("(?:^|\\s)(?:-?assignee:|-no:assignee\\b)", RegexOption.IGNORE_CASE)

        /** The search names assignees itself (`assignee:bob`, `-assignee:bob`): assigned issues are then wanted, or filtered by GitHub. */
        fun assigneeAsked(query: String): Boolean = ASSIGNEE_QUALIFIER.containsMatchIn(query)
    }
}
