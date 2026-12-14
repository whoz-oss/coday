package io.whozoss.factory.workflow.web

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import io.whozoss.factory.persistence.OrganizationScope
import io.whozoss.factory.web.AuthenticatedUser
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionStatuses
import io.whozoss.factory.workflow.domain.executionPolicyOf
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import io.whozoss.factory.workflow.domain.workflowException
import io.whozoss.factory.workflow.service.WorkflowDefinitionCatalog
import io.whozoss.factory.workflow.service.WorkflowService
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import io.whozoss.factory.workflow.persistence.WorkflowDefinitionCreator
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile

/**
 * Read/write surface of the workflow definition registry.
 *
 * Definitions are tenant-scoped; the validated, canonical SHA-256 hash is computed server-side
 * and never trusted from the client.
 */
@RestController
@RequestMapping("/api/factory/workflow-definitions")
@Tag(name = "workflows", description = "Workflow definitions")
class WorkflowDefinitionController(
    private val service: WorkflowService,
    private val objectMapper: ObjectMapper,
    private val definitionCreator: WorkflowDefinitionCreator,
    private val catalog: WorkflowDefinitionCatalog,
) {

    @GetMapping(produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "List workflow definitions from the organization registry and the repository files of the destination. " +
            "Archived definitions are excluded unless includeDeprecated is true.",
        description = "Without namespaceId: global view (registry + files of every visible namespace). With namespaceId: " +
            "registry + files of that namespace only. Each item carries its provenance (sources), conflict and launchable flags; " +
            "unusable repository files are reported in diagnostics.",
    )
    fun list(
        @RequestParam(name = "includeDeprecated", required = false, defaultValue = "false") includeDeprecated: Boolean,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        return WorkflowDataEnvelope(
            catalog.list(user.organizationId, optionalNamespace(namespaceId), user.userId, includeDeprecated),
        )
    }

    @GetMapping(path = ["/{workflowType}/{version}"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Get one workflow definition by type and version, from the registry or the destination repository files.")
    fun detail(
        @PathVariable workflowType: String,
        @PathVariable version: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val definition = catalog.get(user.organizationId, workflowType, version, optionalNamespace(namespaceId), user.userId)
            ?: throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_NOT_FOUND, "Workflow definition was not found.")
        return WorkflowDataEnvelope(definition)
    }

    @PostMapping(path = ["/validate"], consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(operationId = "validate_definition", summary = "Validate a canonical workflow definition without saving or executing it.")
    fun validateDefinition(
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        resolveWorkflowCaller(user, requireNamespace = false)
        val record = validatedRecord(body)
        return WorkflowDataEnvelope(
            mapOf(
                "valid" to true,
                "workflowType" to record.workflowType,
                "version" to record.version,
                "definitionHash" to record.definitionHash,
            ),
        )
    }

    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Register an immutable workflow definition version.")
    fun register(
        @RequestBody(required = false) body: Map<String, Any?>?,
        @RequestHeader(name = "If-None-Match", required = false) ifNoneMatch: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Map<String, Any?>>> {
        val caller = resolveWorkflowCaller(user, requireNamespace = false)
        if (ifNoneMatch != null && ifNoneMatch != "*") {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Only If-None-Match: * is supported.")
        }
        return registerParsedDefinition(caller, body, createOnly = ifNoneMatch == "*")
    }

    @PostMapping(
        path = ["/upload"],
        consumes = [MediaType.MULTIPART_FORM_DATA_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @Operation(summary = "Upload and register a workflow definition JSON file.")
    fun uploadDefinition(
        @RequestPart("file") file: MultipartFile,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Map<String, Any?>>> {
        val caller = resolveWorkflowCaller(user, requireNamespace = false)
        if (file.isEmpty) {
            throw workflowException(
                WorkflowErrorCodes.WORKFLOW_DEFINITION_INVALID,
                "Uploaded file is empty.",
            )
        }
        val body = try {
            objectMapper.readValue(file.inputStream, object : TypeReference<Map<String, Any?>>() {})
        } catch (ex: Exception) {
            throw workflowException(
                WorkflowErrorCodes.WORKFLOW_DEFINITION_INVALID,
                "Invalid JSON file format: ${ex.message ?: "unreadable content"}",
            )
        }
        return registerParsedDefinition(caller, body)
    }

    @DeleteMapping(path = ["/{workflowType}/{version}"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(operationId = "deleteDefinitionWorkflowDefinition", summary = "Archive a workflow definition. Refused while an active workflow uses it or an active parent Run has it in its frozen catalog.", description = "The deleted=true response field is retained for compatibility and means archived, not physically removed.")
    fun archiveDefinition(
        @PathVariable workflowType: String,
        @PathVariable version: String,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveWorkflowCaller(user, requireNamespace = false)
        val archived = service.archiveDefinition(caller.scope, workflowType, version)
        if (!archived) {
            throw workflowException(
                WorkflowErrorCodes.WORKFLOW_DEFINITION_NOT_FOUND,
                "Workflow definition was not found.",
            )
        }
        return WorkflowDataEnvelope(
            mapOf(
                // Kept for compatibility with existing DELETE clients; the node is archived, not removed.
                "deleted" to true,
                "status" to WorkflowDefinitionStatuses.DEPRECATED,
                "workflowType" to workflowType,
                "version" to version,
            ),
        )
    }

    private data class DefinitionCaller(val scope: OrganizationScope)

    /** Absent or blank means the global view; otherwise a valid namespace UUID (normalized to lowercase). */
    private fun optionalNamespace(raw: String?): String? {
        val normalized = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (!isValidNamespaceId(normalized)) {
            throw workflowException(WorkflowErrorCodes.INVALID_NAMESPACE_ID, "namespaceId must be a valid namespace UUID.")
        }
        return normalized
    }

    // Definitions are organization-owned; no namespace or workstream lookup is performed.
    private fun resolveWorkflowCaller(user: AuthenticatedUser, requireNamespace: Boolean): DefinitionCaller =
        DefinitionCaller(OrganizationScope(user.organizationId))

    /** Validates, canonicalizes and persists a parsed definition payload. */
    private fun registerParsedDefinition(
        caller: DefinitionCaller,
        body: Map<String, Any?>?,
        createOnly: Boolean = false,
    ): ResponseEntity<WorkflowDataEnvelope<Map<String, Any?>>> {
        val record = validatedRecord(body)
        if (!definitionCreator.createIfAbsent(caller.scope, record)) {
            val stored = service.getDefinition(caller.scope, record.workflowType, record.version)
            if (stored?.get("status") == WorkflowDefinitionStatuses.DEPRECATED) {
                throw workflowException(
                    WorkflowErrorCodes.WORKFLOW_DEFINITION_DEPRECATED,
                    "This version is archived. Register a new version; an archived version is never reactivated.",
                )
            }
            if (createOnly) {
                throw workflowException(
                    "WORKFLOW_DEFINITION_ALREADY_EXISTS",
                    "This workflow type and version already exist. Choose a new identity; nothing was overwritten.",
                )
            }
            if (stored?.get("definitionHash") != record.definitionHash) {
                throw workflowException(
                    "WORKFLOW_DEFINITION_ALREADY_EXISTS",
                    "This version already exists with different content. Register a new version; pinned definitions cannot be overwritten.",
                )
            }
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(
            WorkflowDataEnvelope(
                mapOf(
                    "workflowType" to record.workflowType,
                    "version" to record.version,
                    "definitionHash" to record.definitionHash,
                ),
            ),
        )
    }

    private fun validatedRecord(body: Map<String, Any?>?): WorkflowDefinitionRecord {
        val validation = WorkflowDefinitionValidator.validate(body)
        if (validation is WorkflowDefinitionValidation.Invalid) {
            throw workflowException(
                validation.error.code,
                "Workflow definition is invalid.",
                validation.error.details + mapOf("path" to validation.error.path),
            )
        }
        val valid = validation as WorkflowDefinitionValidation.Valid
        return WorkflowDefinitionRecord(
            workflowType = valid.definition["workflowType"] as String,
            version = valid.definition["version"] as String,
            definitionHash = hashWorkflowDefinition(valid.definition),
            definition = valid.definition,
            executionPolicy = executionPolicyOf(valid.definition),
        )
    }
}
