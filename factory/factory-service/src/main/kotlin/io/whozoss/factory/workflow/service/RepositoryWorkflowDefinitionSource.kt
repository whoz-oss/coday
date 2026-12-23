package io.whozoss.factory.workflow.service

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.executionPolicyOf
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import mu.KotlinLogging
import org.springframework.stereotype.Component
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path

/** A valid workflow definition read from a repository file, with its location relative to the config directory. */
data class RepositoryWorkflowFile(val record: WorkflowDefinitionRecord, val relativePath: String)

/** Why a repository file (or the repository itself) could not be used. [path] is relative, never absolute. */
data class RepositoryWorkflowDiagnostic(val path: String?, val code: String, val message: String)

data class RepositoryWorkflowFiles(
    val files: List<RepositoryWorkflowFile>,
    val diagnostics: List<RepositoryWorkflowDiagnostic>,
)

/** Diagnostic codes of the repository source, part of the catalog contract. */
object RepositoryWorkflowDiagnosticCodes {
    const val INVALID_JSON = "WORKFLOW_FILE_INVALID_JSON"
    const val INVALID_DEFINITION = "WORKFLOW_FILE_INVALID_DEFINITION"
    const val PATH_MISMATCH = "WORKFLOW_FILE_PATH_MISMATCH"
    const val UNREADABLE = "WORKFLOW_FILE_UNREADABLE"
    const val TOO_LARGE = "WORKFLOW_FILE_TOO_LARGE"
    const val OUTSIDE_ROOT = "WORKFLOW_FILE_OUTSIDE_ROOT"
    const val REPOSITORY_UNAVAILABLE = "WORKFLOW_REPOSITORY_UNAVAILABLE"
}

/**
 * Reads the workflow definitions committed in a repository, under
 * `<configDir>/factory/workflows/<workflowType>/<version>.json`, where `<configDir>` is the AgentOS namespace
 * `configPath` (or the directory holding it when it points to a file such as `coday.yaml`).
 *
 * Every file goes through the canonical [WorkflowDefinitionValidator] and hash, exactly like a registered definition.
 * A file that cannot be used is excluded entirely and reported as a diagnostic: it is never partially used.
 * Nothing is cached, so updating the checkout is visible on the next call. The registry is never touched here.
 */
@Component
class RepositoryWorkflowDefinitionSource(
    private val objectMapper: ObjectMapper,
) {
    private val logger = KotlinLogging.logger {}

    fun load(configPath: String): RepositoryWorkflowFiles {
        val diagnostics = mutableListOf<RepositoryWorkflowDiagnostic>()
        val files = mutableListOf<RepositoryWorkflowFile>()
        try {
            readAll(configPath, files, diagnostics)
        } catch (error: IOException) {
            diagnostics += unavailable()
        } catch (error: UncheckedIOException) {
            diagnostics += unavailable()
        }
        diagnostics.forEach { logger.warn { "Repository workflow diagnostic ${it.code} at ${it.path ?: "-"}: ${it.message}" } }
        return RepositoryWorkflowFiles(files, diagnostics)
    }

    private fun unavailable() = RepositoryWorkflowDiagnostic(
        null,
        RepositoryWorkflowDiagnosticCodes.REPOSITORY_UNAVAILABLE,
        "The repository workflow folder could not be read.",
    )

    private fun readAll(
        configPath: String,
        files: MutableList<RepositoryWorkflowFile>,
        diagnostics: MutableList<RepositoryWorkflowDiagnostic>,
    ) {
        val given = Path.of(configPath).toAbsolutePath().normalize()
        val configDir = if (Files.isRegularFile(given)) given.parent else given
        if (configDir == null || !Files.isDirectory(configDir)) {
            diagnostics += RepositoryWorkflowDiagnostic(
                null,
                RepositoryWorkflowDiagnosticCodes.REPOSITORY_UNAVAILABLE,
                "The repository configuration directory is not available on the Factory host.",
            )
            return
        }
        val root = configDir.resolve(WORKFLOWS_FOLDER)
        if (!Files.isDirectory(root)) return
        val rootReal = root.toRealPath()

        var seen = 0
        for (typeDir in sortedChildren(root, directories = true)) {
            val type = typeDir.fileName.toString()
            if (!TYPE_PATTERN.matches(type)) continue
            for (file in sortedChildren(typeDir, directories = false)) {
                val name = file.fileName.toString()
                if (!name.endsWith(JSON_SUFFIX)) continue
                val version = name.removeSuffix(JSON_SUFFIX)
                if (!VERSION_PATTERN.matches(version)) continue
                val relativePath = "$WORKFLOWS_FOLDER/$type/$name"
                if (++seen > MAX_FILES) {
                    diagnostics += RepositoryWorkflowDiagnostic(
                        null,
                        RepositoryWorkflowDiagnosticCodes.TOO_LARGE,
                        "More than $MAX_FILES workflow files: the extra ones are ignored.",
                    )
                    return
                }
                readOne(file, rootReal, relativePath, type, version, files, diagnostics)
            }
        }
    }

    private fun readOne(
        file: Path,
        rootReal: Path,
        relativePath: String,
        type: String,
        version: String,
        files: MutableList<RepositoryWorkflowFile>,
        diagnostics: MutableList<RepositoryWorkflowDiagnostic>,
    ) {
        fun reject(code: String, message: String) {
            diagnostics += RepositoryWorkflowDiagnostic(relativePath, code, message)
        }

        val bytes = try {
            val real = file.toRealPath()
            if (!real.startsWith(rootReal) || !Files.isRegularFile(real)) {
                return reject(RepositoryWorkflowDiagnosticCodes.OUTSIDE_ROOT, "The file resolves outside the workflow folder.")
            }
            if (Files.size(real) > MAX_FILE_BYTES) {
                return reject(RepositoryWorkflowDiagnosticCodes.TOO_LARGE, "The file exceeds ${MAX_FILE_BYTES / 1024} KiB.")
            }
            Files.readAllBytes(real)
        } catch (_: IOException) {
            return reject(RepositoryWorkflowDiagnosticCodes.UNREADABLE, "The file could not be read.")
        }
        val raw = try {
            objectMapper.readValue(bytes, Any::class.java)
        } catch (error: JsonProcessingException) {
            return reject(
                RepositoryWorkflowDiagnosticCodes.INVALID_JSON,
                "Invalid JSON at line ${error.location?.lineNr ?: "?"}, column ${error.location?.columnNr ?: "?"}.",
            )
        } catch (_: IOException) {
            return reject(RepositoryWorkflowDiagnosticCodes.UNREADABLE, "The file could not be read.")
        }
        val valid = when (val validation = WorkflowDefinitionValidator.validate(raw)) {
            is WorkflowDefinitionValidation.Valid -> validation
            is WorkflowDefinitionValidation.Invalid ->
                return reject(
                    RepositoryWorkflowDiagnosticCodes.INVALID_DEFINITION,
                    "${validation.error.code} at ${validation.error.path}",
                )
        }
        val declaredType = valid.definition["workflowType"] as String
        val declaredVersion = valid.definition["version"] as String
        if (declaredType != type || declaredVersion != version) {
            return reject(
                RepositoryWorkflowDiagnosticCodes.PATH_MISMATCH,
                "The file location does not match its declared workflowType/version ($declaredType@$declaredVersion).",
            )
        }
        files += RepositoryWorkflowFile(
            WorkflowDefinitionRecord(
                workflowType = declaredType,
                version = declaredVersion,
                definitionHash = hashWorkflowDefinition(valid.definition),
                definition = valid.definition,
                executionPolicy = executionPolicyOf(valid.definition),
            ),
            relativePath,
        )
    }

    /** Direct children of [dir], sorted by name, regular entries only (symlinks are followed and checked later). */
    private fun sortedChildren(dir: Path, directories: Boolean): List<Path> =
        Files.list(dir).use { stream ->
            stream.iterator().asSequence()
                .filter { if (directories) Files.isDirectory(it) else !Files.isDirectory(it) }
                .sortedBy { it.fileName.toString() }
                .toList()
        }

    private companion object {
        const val WORKFLOWS_FOLDER = "factory/workflows"
        const val JSON_SUFFIX = ".json"
        const val MAX_FILES = 500
        const val MAX_FILE_BYTES = 512L * 1024
        val TYPE_PATTERN = Regex("^[A-Za-z0-9](?:[A-Za-z0-9._-]{0,127})$")
        val VERSION_PATTERN = Regex("^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)$")
    }
}
