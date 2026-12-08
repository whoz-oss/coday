package io.whozoss.agentos.caseDebugExport

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import java.io.OutputStream
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A case debug export, ready to download: the name to save it under and the entries of its ZIP archive.
 *
 * Everything is read when the export is built; the archive itself is only written by [writeTo], entry by entry, so
 * that it is streamed to the response rather than held in memory whole.
 */
class CaseDebugExport(
    val fileName: String,
    private val entries: List<Entry>,
) {
    /** One file of the archive: its path, and what writes its content (without closing the stream). */
    class Entry(
        val path: String,
        val write: (OutputStream) -> Unit,
    )

    /** The paths of the archive, in order. */
    val paths: List<String> get() = entries.map { it.path }

    /** Writes the ZIP archive to [output], which is left open. */
    fun writeTo(output: OutputStream) {
        val zip = ZipOutputStream(output)
        entries.forEach { entry ->
            zip.putNextEntry(ZipEntry(entry.path))
            entry.write(zip)
            zip.closeEntry()
        }
        zip.finish()
        zip.flush()
    }
}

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
    val missingAgents: List<MissingAgent>,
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

    /**
     * An agent named by the events that is not in the archive. [agentConfigId] is the config the run used, when an
     * event carries it: a config deleted since then is reported here, never replaced by another one of the same name.
     */
    data class MissingAgent(
        val name: String,
        val agentConfigId: UUID?,
        val reason: Reason,
    ) {
        enum class Reason { NOT_FOUND, NOT_READABLE }
    }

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
