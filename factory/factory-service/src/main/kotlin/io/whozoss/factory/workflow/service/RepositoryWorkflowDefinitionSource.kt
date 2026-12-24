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
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * A valid workflow definition read from a repository file, with its location relative to the config directory.
 * The identity (`workflowType` + `version`) of [record] comes from the file content, never from [relativePath].
 */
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
    const val DUPLICATE_IDENTITY = "WORKFLOW_FILE_DUPLICATE_IDENTITY"
    const val TOO_DEEP = "WORKFLOW_FILE_TOO_DEEP"
    const val UNREADABLE = "WORKFLOW_FILE_UNREADABLE"
    const val TOO_LARGE = "WORKFLOW_FILE_TOO_LARGE"
    const val OUTSIDE_ROOT = "WORKFLOW_FILE_OUTSIDE_ROOT"
    const val REPOSITORY_UNAVAILABLE = "WORKFLOW_REPOSITORY_UNAVAILABLE"
}

/**
 * Reads the workflow definitions committed in a repository: every `*.json` file under
 * `<configDir>/factory/workflows/`, up to [MAX_DEPTH] levels below it, whatever its name. `<configDir>` is the AgentOS
 * namespace `configPath` (or the directory holding it when it points to a file such as `coday.yaml`). The recommended
 * layout is the latest version in `<workflowType>.json` and older ones in `<workflowType>/<version>.json`, but only the
 * content counts: the identity (`workflowType` + `version`) is the one the file declares.
 *
 * Every file goes through the canonical [WorkflowDefinitionValidator] and hash, exactly like a registered definition.
 * A file that cannot be used is excluded entirely and reported as a diagnostic: it is never partially used, and no
 * JSON file is skipped silently. Non-JSON files are ignored. A folder at the depth bound, whose content would not be
 * read, is reported as [RepositoryWorkflowDiagnosticCodes.TOO_DEEP].
 * Two files declaring the same identity are accepted when their canonical hashes are equal (the first path is used);
 * when they differ, none of them is used and one [RepositoryWorkflowDiagnosticCodes.DUPLICATE_IDENTITY] is reported.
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

        // Sorted by display path: `x.json` sorts before `x/...` ('.' < '/'), so the layout's latest file comes first.
        val entries = Files.walk(root, MAX_DEPTH).use { stream ->
            stream.iterator().asSequence()
                .filter { it != root }
                .map { it to root.relativize(it) }
                .map { (path, rel) -> Triple(path, rel, "$WORKFLOWS_FOLDER/" + rel.joinToString("/")) }
                .sortedBy { it.third }
                .toList()
        }

        val candidates = mutableListOf<RepositoryWorkflowFile>()
        var seen = 0
        for ((path, rel, relativePath) in entries) {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                if (rel.nameCount == MAX_DEPTH) {
                    diagnostics += RepositoryWorkflowDiagnostic(
                        relativePath,
                        RepositoryWorkflowDiagnosticCodes.TOO_DEEP,
                        "Folders nested deeper than $MAX_DEPTH levels are not read.",
                    )
                }
                continue
            }
            if (!path.fileName.toString().endsWith(JSON_SUFFIX)) continue
            if (++seen > MAX_FILES) {
                diagnostics += RepositoryWorkflowDiagnostic(
                    null,
                    RepositoryWorkflowDiagnosticCodes.TOO_LARGE,
                    "More than $MAX_FILES workflow files: the extra ones are ignored.",
                )
                break
            }
            readOne(path, rootReal, relativePath, candidates, diagnostics)
        }
        files += withoutDuplicateIdentities(candidates, diagnostics)
    }

    /**
     * One file per identity: equal content keeps the first path, different content keeps none and is diagnosed once.
     * [candidates] come in path order, which is preserved.
     */
    private fun withoutDuplicateIdentities(
        candidates: List<RepositoryWorkflowFile>,
        diagnostics: MutableList<RepositoryWorkflowDiagnostic>,
    ): List<RepositoryWorkflowFile> {
        val kept = mutableListOf<RepositoryWorkflowFile>()
        candidates.groupBy { it.record.workflowType to it.record.version }.forEach { (identity, group) ->
            if (group.map { it.record.definitionHash }.distinct().size == 1) {
                kept += group.first()
            } else {
                val paths = group.joinToString(", ") { it.relativePath }
                diagnostics += RepositoryWorkflowDiagnostic(
                    group.first().relativePath,
                    RepositoryWorkflowDiagnosticCodes.DUPLICATE_IDENTITY,
                    "${identity.first}@${identity.second} is declared by several files with different content: $paths. " +
                        "None of them is used.",
                )
            }
        }
        return kept.sortedBy { it.relativePath }
    }

    private fun readOne(
        file: Path,
        rootReal: Path,
        relativePath: String,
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

    private companion object {
        const val WORKFLOWS_FOLDER = "factory/workflows"
        const val JSON_SUFFIX = ".json"

        /** Levels read below the workflows folder: `root/x.json` is 1, `root/a/x.json` is 2, `root/a/b/x.json` is 3. */
        const val MAX_DEPTH = 3
        const val MAX_FILES = 500
        const val MAX_FILE_BYTES = 512L * 1024
    }
}
