package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.Incident
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.factory.WorkflowState

/** Slack texts (mrkdwn). Written in code so their content does not depend on the agent. */
object SlackMessages {
    private fun label(incident: Incident): String =
        "*${incident.service ?: "?"}* · ${incident.errorType ?: incident.pattern.take(80)}"

    private fun link(url: String?, text: String): String = url?.let { "<$it|$text>" } ?: text

    fun detected(watch: Watch, sweep: Sweep, incidents: List<Incident>): String = buildString {
        appendLine(":rotating_light: *coday-durable · ${watch.name}* — ${incidents.size} critical incident(s) (slot ${sweep.slot})")
        incidents.sortedByDescending { it.impact }.take(10).forEach { incident ->
            val score = incident.criticality?.let { " · criticality %.2f".format(it) } ?: ""
            val reopened = if (incident.reopenCount > 0) " · :repeat: regression" else ""
            appendLine("• ${label(incident)} — ${incident.lastWindowOccurrences} occ. · ${incident.category}$score$reopened · ${link(incident.datadogUrl, "logs")}")
        }
    }

    fun completed(watch: Watch, sweep: Sweep, incidents: List<Incident>): String = buildString {
        val icon = if (sweep.status == SweepStatus.COMPLETED) ":white_check_mark:" else ":warning:"
        appendLine("$icon *coday-durable · ${watch.name}* — sweep ${sweep.slot} ${sweep.status.name.lowercase()}")
        incidents.forEach { incident ->
            val parts = listOfNotNull(
                incident.jiraKey?.let { "ticket $it" },
                incident.workflowId?.let { "Factory workflow $it" },
            )
            appendLine("• ${label(incident)} → ${parts.joinToString(", ").ifBlank { "no action" }}")
        }
        sweep.error?.let { appendLine("_${it}_") }
    }

    fun pullRequest(watch: Watch, incident: Incident, state: WorkflowState): String =
        pullRequest(watch, incident, state.pullRequestUrl, state.pullRequestNumber, summary = null)

    /** PR number + link, the incident, and the fix summary when the PR author gave one. */
    fun pullRequest(watch: Watch, incident: Incident, url: String?, number: Int?, summary: String?): String =
        ":sparkles: *coday-durable · ${watch.name}* — PR ${link(url, "#${number ?: "?"}")} " +
            "ready for review for ${label(incident)}" +
            (incident.jiraKey?.let { " (ticket $it)" } ?: "") +
            "\n${incident.occurrences} occurrences since ${incident.firstSeen} · ${incident.category}" +
            (summary?.let { "\n>${it.replace("\n", "\n>")}" }
                ?: incident.verdicts.lastOrNull { it.command == "fixability" }?.reason?.let { " — $it" }
                ?: "")

    fun workflowFailed(watch: Watch, incident: Incident, status: String?): String =
        ":x: *coday-durable · ${watch.name}* — Factory workflow ${incident.workflowId} $status for ${label(incident)}" +
            (incident.jiraKey?.let { " (ticket $it)" } ?: "") + ": a human has to take over."
}
