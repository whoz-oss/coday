package io.whozoss.agentos.caseDebugExport

/**
 * `README.md` of a case debug export: what the archive holds, where to start, the case tree, the anomalies found, and
 * what the archive cannot tell. Written for whoever investigates the case, a developer or a coding agent.
 *
 * Pure: everything comes from the [CaseDebugManifest].
 */
object CaseDebugReadme {
    const val FILE_NAME = "README.md"

    fun render(manifest: CaseDebugManifest): String {
        val root = manifest.cases.first()
        return buildString {
            appendLine("# Debug export of case \"${root.title}\"")
            appendLine()
            appendLine("- Exported case: `${root.id}` (${root.status})")
            appendLine("- Exported at: ${manifest.exportedAt}, by user `${manifest.exportedBy}`")
            appendLine("- AgentOS version: ${manifest.agentosVersion ?: "unknown"}")
            appendLine("- Format: `${manifest.format}` v${manifest.formatVersion} (machine-readable index in `${CaseDebugManifest.FILE_NAME}`)")
            appendLine()
            appendLine("## Where to start")
            appendLine()
            appendLine("1. **Anomalies** below: each one names a case and an event id.")
            appendLine("2. `cases/<case id>/${CaseDebugTimeline.FILE_NAME}`: every stored event of the case, readable, headed by its id.")
            appendLine("3. `cases/<case id>/$EVENTS_FILE`: the same events, one JSON record per line, complete (nothing cut).")
            appendLine("4. `agents/<agent>.resolved.json`: the prompt, the model and the tool schemas an agent is given.")
            appendLine("5. `config/`: the agents and integrations in the namespace file format, to reproduce the case locally.")
            appendLine()
            appendLine("## Cases")
            appendLine()
            manifest.cases.forEach { case ->
                val indent = "  ".repeat(case.depth)
                appendLine(
                    "$indent- [${case.title}](${case.directory}/${CaseDebugTimeline.FILE_NAME}) · `${case.id}` · ${case.status} · " +
                        "${case.eventCount} events",
                )
            }
            if (manifest.omittedSubCases > 0) {
                appendLine()
                appendLine(
                    "> ${manifest.omittedSubCases} sub-case(s) left out: the exporting user may not read them " +
                        "(with everything delegated from them).",
                )
            }
            appendLine()
            appendLine("## Anomalies")
            appendLine()
            if (manifest.anomalies.isEmpty()) {
                appendLine("_None found in the stored events._")
            } else {
                val directories = manifest.cases.associate { it.id to it.directory }
                manifest.anomalies.forEach { anomaly ->
                    val where = directories[anomaly.caseId] ?: "case ${anomaly.caseId}"
                    val event = anomaly.eventId?.let { " · event `$it`" }.orEmpty()
                    appendLine("- **${anomaly.kind}** · `$where`$event · ${anomaly.summary}")
                }
            }
            appendLine()
            appendLine("## Agents")
            appendLine()
            if (manifest.agents.isEmpty()) {
                appendLine("_No agent configuration readable by the exporting user._")
            } else {
                manifest.agents.forEach { agent ->
                    val resolved = agent.resolvedFile?.let { "[resolved]($it)" } ?: "not resolved: ${agent.resolutionError}"
                    val scope = if (agent.platformLevel) " (platform agent)" else ""
                    appendLine("- ${agent.name}$scope · [config](${agent.configFile}) · $resolved")
                }
            }
            if (manifest.integrations.isNotEmpty()) {
                appendLine()
                appendLine("## Integrations")
                appendLine()
                manifest.integrations.forEach { integration ->
                    val redacted =
                        integration.redactedParameters
                            .takeIf { it.isNotEmpty() }
                            ?.joinToString(", ", prefix = " · redacted: ") { "`$it`" }
                            .orEmpty()
                    appendLine("- [${integration.name}](${integration.file}) · ${integration.integrationType}$redacted")
                }
            }
            appendLine()
            appendLine("## What this export cannot tell")
            appendLine()
            appendLine("- Server logs and stack traces: only the error messages stored in the events are here.")
            appendLine(
                "- A model response that failed before AgentOS recorded its tool calls (for instance a call to a tool " +
                    "that does not exist): only the warning it left is stored.",
            )
            appendLine("- Live-only events (streamed text chunks, thinking indicators): they are never stored.")
            appendLine("- The files of the case (exchange, Git worktree).")
            appendLine(
                "- The agent definitions are resolved at export time, for the exporting user and without the case " +
                    "(paths such as `{{CASE_EXCHANGE}}` stay unresolved, case-only tools may be missing): they show the " +
                    "current configuration, which may have changed since the run.",
            )
            appendLine("- Credentials: integration parameters that look like one are replaced by `$REDACTED`.")
        }
    }

    const val EVENTS_FILE = "events.jsonl"
}
