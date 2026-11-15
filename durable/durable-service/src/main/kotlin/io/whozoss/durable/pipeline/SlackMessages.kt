package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.ReadinessVerdict
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.factory.WorkflowState

/** Slack texts (mrkdwn). Written in code so their content does not depend on the agent. */
object SlackMessages {
    private fun isLog(incident: WorkItem) = incident.sourceKind.profile == TriageProfile.LOG

    private fun label(incident: WorkItem): String =
        if (isLog(incident)) {
            "*${incident.service ?: "?"}* · ${incident.errorType ?: incident.pattern.take(80)}"
        } else {
            "*${incident.title ?: incident.externalKey ?: incident.fingerprint}*"
        }

    private fun link(url: String?, text: String): String = url?.let { "<$it|$text>" } ?: text

    /** What the item is called to a reader: a GitHub issue is not a "ticket" (there is none, nothing is created in Jira for it). */
    private fun noun(incident: WorkItem): String = if (incident.sourceKind == SourceKind.GITHUB_ISSUES) "issue" else "ticket"

    /** ` <@U123>` when the watch names somebody to mention, else nothing. */
    private fun mention(watch: Watch): String =
        watch.actions.notifyUser?.trim()?.takeIf { it.isNotEmpty() }?.let { " <@${it.removePrefix("<@").removeSuffix(">")}>" }.orEmpty()

    fun detected(watch: Watch, sweep: Sweep, incidents: List<WorkItem>): String = buildString {
        appendLine(":rotating_light: *coday-durable · ${watch.name}* — ${incidents.size} critical incident(s) (slot ${sweep.slot})")
        incidents.sortedByDescending { it.impact }.take(10).forEach { incident ->
            if (isLog(incident)) {
                val score = incident.criticality?.let { " · criticality %.2f".format(it) } ?: ""
                val reopened = if (incident.reopenCount > 0) " · :repeat: regression" else ""
                appendLine("• ${label(incident)} — ${incident.lastWindowOccurrences} occ. · ${incident.category}$score$reopened · ${link(incident.datadogUrl, "logs")}")
            } else {
                val parts = listOfNotNull(incident.attributes["priority"] as? String, incident.attributes["status"] as? String)
                appendLine("• ${label(incident)}" + (if (parts.isEmpty()) "" else " — ${parts.joinToString(" · ")}") + " · ${link(incident.datadogUrl, noun(incident))}")
            }
        }
    }

    fun completed(watch: Watch, sweep: Sweep, incidents: List<WorkItem>): String = buildString {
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

    fun pullRequest(watch: Watch, incident: WorkItem, state: WorkflowState): String =
        pullRequest(watch, incident, state.pullRequestUrl, state.pullRequestNumber, summary = null)

    /** PR number + link, the incident and its ticket key, the mention of the watch's user, and the fix summary when the PR author gave one. */
    fun pullRequest(watch: Watch, incident: WorkItem, url: String?, number: Int?, summary: String?): String =
        ":sparkles: *coday-durable · ${watch.name}* — PR ${link(url, "#${number ?: "?"}")} " +
            "ready for review for ${label(incident)}" +
            (incident.jiraKey?.let { " (ticket $it)" } ?: "") +
            mention(watch) +
            (if (isLog(incident)) "\n${incident.occurrences} occurrences since ${incident.firstSeen} · ${incident.category}" else "") +
            (summary?.let { "\n>${it.replace("\n", "\n>")}" }
                ?: incident.verdicts.lastOrNull { it.command == "fixability" }?.reason?.let { " — $it" }
                ?: "")

    fun workflowFailed(watch: Watch, incident: WorkItem, status: String?): String =
        ":x: *coday-durable · ${watch.name}* — Factory workflow ${incident.workflowId} $status for ${label(incident)}" +
            (incident.jiraKey?.let { " (ticket $it)" } ?: "") + ": a human has to take over." + mention(watch)

    /** Slack control characters of text somebody else wrote: no mention, no link, no markup comes out of it. */
    private fun safe(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** `ticket KEY` and, when the ticket has a link, a link to it after the message: the title is somebody else's text, not shown. */
    private fun ticketKey(incident: WorkItem): String = safe(incident.externalKey ?: incident.jiraKey ?: incident.fingerprint)

    private fun ticketLink(incident: WorkItem): String = incident.datadogUrl?.let { " · <$it|ouvrir>" }.orEmpty()

    /** A ticket the readiness judge found incomplete: what it lacks, by the descriptions of the watch's criteria. */
    fun needsInfo(watch: Watch, incident: WorkItem, missing: List<String>): String =
        ":question: *coday-durable · ${watch.name}* — ${noun(incident)} ${ticketKey(incident)} incomplet: manque " +
            missing.joinToString(", ") { safe(it) } + ticketLink(incident) + mention(watch)

    /** A ticket the readiness judge found not to be a bug: left alone (muted). */
    fun notABug(watch: Watch, incident: WorkItem, reason: String?): String =
        ":no_entry_sign: *coday-durable · ${watch.name}* — ${noun(incident)} ${ticketKey(incident)} ignoré, ce n'est pas un bug" +
            (reason?.takeIf { it.isNotBlank() }?.let { ": ${safe(it.take(REASON_MAX))}" } ?: "") + ticketLink(incident) + mention(watch)

    private const val REASON_MAX = 200

    /**
     * A GitHub issue the readiness analysis found complete (READY), or a new one when readiness is off. In mode ALERT this message is the whole
     * outcome (and says so); in mode FIX a Factory run is started for it and the message says that. Title, labels and statuses are
     * somebody else's text: escaped, never a mention or a link out of them.
     */
    fun issueReady(watch: Watch, incident: WorkItem): String {
        val ready = incident.attributes[Readiness.VERDICT] == ReadinessVerdict.READY.name
        val parts = listOfNotNull(incident.attributes["priority"] as? String, incident.attributes["status"] as? String).map { safe(it) }
        val outcome = if (watch.actions.mode == WatchMode.FIX) {
            "\n_Workflow Factory (${safe(watch.actions.workflowType)}) demandé pour cette issue (dans la limite des quotas du watch)._"
        } else {
            "\n_Aucun correctif automatique lancé (mode ALERT)._"
        }
        return (if (ready) ":white_check_mark:" else ":bug:") + " *coday-durable · ${watch.name}* — " +
            (if (ready) "issue ${ticketKey(incident)} complète, prête à être traitée" else "nouvelle issue ${ticketKey(incident)}") +
            (if (parts.isEmpty()) "" else " (${parts.joinToString(" · ")})") + ticketLink(incident) + mention(watch) + outcome
    }

    /**
     * A GitHub Actions run that reached an event worth telling (see [RunState]): one message per attempt and conclusion, with the run
     * link, the workflow, the branch and the failing job when it was read. Everything that comes from GitHub (workflow, branch, job and
     * step names) is somebody else's text: escaped, no mention, no markup comes out of it.
     */
    fun runEvent(watch: Watch, run: WorkItem): String {
        val state = RunState.kindOf(run.attributes)
        val attempt = RunState.attempt(run.attributes)
        val conclusion = run.attributes[RunState.CONCLUSION]?.toString().orEmpty()
        val workflow = safe(run.attributes["workflow"]?.toString() ?: "workflow")
        val number = run.attributes["runNumber"]?.toString()?.let { " #$it" }.orEmpty()
        val branch = run.attributes["branch"]?.toString()?.let { " on ${safe(it)}" }.orEmpty()
        val repo = run.attributes["repo"]?.toString()?.let { " (${safe(it)})" }.orEmpty()
        val head = if (state == RunState.Kind.FAILURE) ":x:" else ":white_check_mark:"
        val verb = if (state == RunState.Kind.FAILURE) "failed ($conclusion)" else "succeeded"
        val rerun = if (attempt > 1) " · attempt $attempt" else ""
        val jobs = (run.attributes[RunState.FAILED_JOBS] as? List<*>).orEmpty().filterIsInstance<String>()
        return "$head *coday-durable · ${watch.name}* — $workflow$number$branch$repo $verb$rerun · ${link(run.datadogUrl, "run")}" +
            jobs.joinToString("") { "\n• failing job: ${safe(it)}" } +
            (run.attributes[RunState.DIAGNOSTIC_NOTE]?.toString()?.takeIf { jobs.isEmpty() }?.let { "\n_${safe(it)}_" } ?: "") +
            mention(watch)
    }
}
