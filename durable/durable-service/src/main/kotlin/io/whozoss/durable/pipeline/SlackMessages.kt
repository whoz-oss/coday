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

    fun workflowFailed(watch: Watch, incident: WorkItem, status: String?, failureReason: String? = null): String =
        ":x: *coday-durable · ${watch.name}* — Factory workflow `${incident.workflowId}` ${status ?: "failed"} for ${label(incident)}" +
            (incident.jiraKey?.let { " (ticket $it)" } ?: "") +
            (failureReason?.takeIf { it.isNotBlank() }?.let { "\n>• *Cause*: ${safe(it)}" } ?: "") +
            "\n_A question has been opened in the Supervisor drawer (and you can reply to the Supervisor or click Reopen to retry)._" + mention(watch)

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
     * A Factory execution (parent Run or workflow) that failed, or has waited for a human long enough (see [FactoryRunState]): an ALERT, nothing
     * more. What a human wrote (the question, the title) is somebody else's text: escaped. When Factory gives no date for the wait the message
     * says "at least" and when it was first observed, never a date it does not have.
     */
    fun factoryEvent(watch: Watch, item: WorkItem): String {
        val a = item.attributes
        val kind = if (a[FactoryRunState.KIND] == "run") "Run" else "Workflow"
        val name = safe((item.title?.takeIf { it.isNotBlank() } ?: item.externalKey ?: item.fingerprint).take(120))
        val id = safe(a[FactoryRunState.FACTORY_ID]?.toString() ?: item.externalKey.orEmpty())
        val type = a[FactoryRunState.TYPE]?.toString()?.let { " (${safe(it)})" }.orEmpty()
        val head = "$kind *$name*$type \u00b7 `$id`" + workstreamOf(a)
        if (RunState.eventOf(a) == FactoryRunState.failedEvent()) {
            return ":x: *coday-durable \u00b7 ${watch.name}* \u2014 Factory $head failed" +
                (a[FactoryRunState.FAILURE_NOTE]?.toString()?.takeIf { it.isNotBlank() }?.let { "\n_${safe(it)}_" }.orEmpty()) + mention(watch)
        }
        val primary = a[FactoryRunState.PRIMARY]?.toString()
        val wait = FactoryRunState.waitsOf(a).firstOrNull { it.id == primary }
        val minutes = (a[FactoryRunState.WAIT_MINUTES] as? Number)?.toLong() ?: FactoryRunState.delayOf(a).toLong()
        val since = a[FactoryRunState.WAIT_SINCE]?.toString()
        val exact = a[FactoryRunState.WAIT_EXACT] == true
        val duration = if (exact) "for $minutes min (since $since)" else "for at least $minutes min (first observed at $since: Factory gives no date for this question)"
        return ":hourglass_flowing_sand: *coday-durable \u00b7 ${watch.name}* \u2014 Factory $head waits for a human $duration" +
            (wait?.stepId?.let { " \u00b7 step ${safe(it)}" }.orEmpty()) +
            (wait?.prompt?.takeIf { it.isNotBlank() }?.let { "\n>${safe(it.take(300)).replace("\n", "\n>")}" }.orEmpty()) +
            "\n_It is answered in Factory: coday-durable only reports it._" + mention(watch)
    }

    /** The head of a Factory execution in a message: kind, name, type and id, all of it somebody else's text (escaped). */
    private fun factoryHead(item: WorkItem): String {
        val a = item.attributes
        val kind = if (a[FactoryRunState.KIND] == "run") "Run" else "Workflow"
        val name = safe((item.title?.takeIf { it.isNotBlank() } ?: item.externalKey ?: item.fingerprint).take(120))
        val id = safe(a[FactoryRunState.FACTORY_ID]?.toString() ?: item.externalKey.orEmpty())
        val type = a[FactoryRunState.TYPE]?.toString()?.let { " (${safe(it)})" }.orEmpty()
        return "$kind *$name*$type \u00b7 `$id`" + workstreamOf(a)
    }

    /** ` \u00b7 workstream X` when the execution belongs to a named workstream (a watch of several), else nothing. */
    private fun workstreamOf(attributes: Map<String, Any?>): String =
        attributes[FactoryRunState.WORKSTREAM]?.toString()?.takeIf { it.isNotBlank() }?.let { " \u00b7 workstream ${safe(it)}" }.orEmpty()

    /**
     * A failed execution whose analysis is held back by a limit of the service: said once, so a failure is never silent while it waits. It is
     * analysed when capacity allows and the summary follows.
     */
    fun failureAnalysisPending(watch: Watch, item: WorkItem, limit: String): String =
        ":x: *coday-durable \u00b7 ${watch.name}* \u2014 Factory ${factoryHead(item)} failed \u00b7 :hourglass_flowing_sand: its architect analysis is queued " +
            "(${safe(limit)} is reached); the summary follows once it ran." + mention(watch)

    /**
     * The summary of the architect analysis of a failed Factory execution, sent AFTER the analysis and the ticket outcome. Honest by construction:
     * a cause is called a hypothesis unless the code verified it, an unavailable analysis says it concluded nothing, a ticket that may or may not exist
     * says so, and every word that came from the architect or from Factory is escaped (no mention, no link, no markup comes out of it).
     */
    fun failureAnalysis(watch: Watch, item: WorkItem, state: FailureDiagnosisState, ticketUrl: String?): String = buildString {
        append(":x: *coday-durable \u00b7 ${watch.name}* \u2014 Factory ${factoryHead(item)} failed")
        item.attributes[FactoryRunState.FAILURE_NOTE]?.toString()?.takeIf { it.isNotBlank() }?.let { append("\n_${safe(it.take(300))}_") }
        if (state.phase == DiagnosisPhase.UNAVAILABLE) {
            append("\n:warning: *Automatic analysis unavailable*: ${safe(state.unavailableReason ?: "unknown reason")}. Nothing is concluded about the cause, a human has to look.")
        } else {
            val verdict = when (state.classification) {
                DiagnosisClass.TECHNICAL -> ":wrench: *technical issue* (Factory, its configuration or the orchestrated repository)"
                DiagnosisClass.NON_TECHNICAL -> ":information_source: *not a technical issue*"
                else -> ":grey_question: *undetermined*: the evidence does not establish whether it is technical"
            }
            append("\nArchitect analysis: $verdict")
            state.summary?.let { append("\n>${safe(it)}") }
            state.cause?.let { append("\n${if (state.causeEstablished) "Cause (established by the cited evidence)" else "Cause (a *hypothesis*, not established)"}: ${safe(it)}") }
            state.remediation?.let { append("\nProposed remediation (a proposal, nothing was done): ${safe(it)}") }
            if (state.evidenceRefs.isNotEmpty()) append("\nEvidence: ${state.evidenceRefs.joinToString(", ") { safe(it) }}")
            val limits = state.evidenceNotes + state.groundingNotes
            if (!state.evidenceComplete || limits.isNotEmpty()) {
                append("\n_Limits: ${safe(limits.ifEmpty { listOf("the evidence read from Factory is incomplete") }.joinToString("; ").take(400))}_")
            }
        }
        when (state.ticket) {
            TicketPhase.CREATED -> {
                val key = safe(state.ticketKey.orEmpty())
                append("\n:ticket: Jira ticket: " + (ticketUrl?.let { "<$it|$key>" } ?: "*$key*"))
            }
            // A create whose outcome was never confirmed is NOT "no ticket": a ticket may exist, and a human has to look (no second one was created).
            TicketPhase.FAILED ->
                if (state.ticketMayExist) {
                    append("\n:warning: *Jira ticket unconfirmed*: ${safe(state.ticketNote ?: "its outcome could not be told")}")
                } else {
                    append("\n:warning: *No Jira ticket*: ${safe(state.ticketNote ?: "it could not be created")}")
                }
            TicketPhase.PENDING, TicketPhase.UNCERTAIN -> append("\n:hourglass_flowing_sand: Jira ticket pending.")
            TicketPhase.NONE -> state.ticketNote?.let { append("\n_${safe(it)}._") }
        }
        append("\n_Nothing is retried, repaired or cancelled in Factory by this analysis._")
        append(mention(watch))
    }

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
