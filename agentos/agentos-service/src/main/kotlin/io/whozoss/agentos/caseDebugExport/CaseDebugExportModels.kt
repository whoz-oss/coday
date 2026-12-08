package io.whozoss.agentos.caseDebugExport

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import java.time.Instant
import java.util.UUID

/** A case debug export, ready to download: a ZIP archive and the name to save it under. */
class CaseDebugExport(
    val fileName: String,
    val content: ByteArray,
)

/**
 * `manifest.json`: what the archive holds, for a program (or an agent) that reads it. The README says the same for a
 * person.
 *
 * @param omittedSubCases Sub-cases of the exported case that the exporting user may not read, with everything below
 *   them: they are not in the archive.
 */
data class CaseDebugManifest(
    val format: String = FORMAT,
    val formatVersion: Int = FORMAT_VERSION,
    val exportedAt: Instant,
    val exportedBy: UUID,
    val agentosVersion: String?,
    val rootCaseId: UUID,
    val cases: List<Case>,
    val omittedSubCases: Int,
    val agents: List<Agent>,
    val integrations: List<Integration>,
    val anomalies: List<CaseDebugAnomalies.Anomaly>,
) {
    /** One exported case; [directory] holds its files. [depth] is 0 for the exported case, 1 for its sub-cases… */
    data class Case(
        val id: UUID,
        val parentCaseId: UUID?,
        val title: String,
        val status: CaseStatus,
        val namespaceId: UUID,
        val depth: Int,
        val directory: String,
        val eventCount: Int,
        val usageRecordCount: Int,
    )

    /**
     * One agent that ran in the exported cases. [configFile] is its config in the namespace file format, [resolvedFile]
     * what a run of it is given (prompt, model, tools); [resolutionError] says why [resolvedFile] is missing.
     */
    data class Agent(
        val name: String,
        val agentConfigId: UUID,
        val platformLevel: Boolean,
        val configFile: String,
        val resolvedFile: String?,
        val resolutionError: String?,
    )

    /** One integration used by those agents, in the namespace file format; [redactedParameters] were masked. */
    data class Integration(
        val name: String,
        val integrationType: String,
        val file: String,
        val redactedParameters: List<String>,
    )

    companion object {
        const val FORMAT = "agentos-case-debug-export"
        const val FORMAT_VERSION = 1
        const val FILE_NAME = "manifest.json"
    }
}

/**
 * `agents/<name>.resolved.json`: the definition of an agent as a run receives it, resolved when the export is taken.
 *
 * @param resolvedFor How it was resolved, since it can differ from what the run of the case received.
 */
data class CaseDebugResolvedAgent(
    val resolvedFor: String,
    val agentConfigId: UUID,
    val name: String,
    val namespaceId: UUID,
    val executionMode: ExecutionMode,
    val model: String,
    val provider: String,
    val maxToolRounds: Int?,
    val systemPrompt: String?,
    val instructions: String?,
    val tools: List<Tool>,
    val skills: List<String>,
) {
    /** A tool as the model is offered it. [inputSchema] is the JSON schema, as a tree when it parses. */
    data class Tool(
        val name: String,
        val description: String,
        val inputSchema: JsonNode,
    )
}
