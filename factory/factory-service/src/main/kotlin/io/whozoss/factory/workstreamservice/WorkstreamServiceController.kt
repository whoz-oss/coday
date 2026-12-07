package io.whozoss.factory.workstreamservice

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.whozoss.factory.error.ErrorResponse
import io.swagger.v3.oas.annotations.tags.Tag
import io.whozoss.factory.agentattempt.domain.toDto
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.casegit.CaseGitOperations
import io.whozoss.factory.config.SessionProperties
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.web.AuthenticatedUser
import io.whozoss.factory.web.FactoryCaller
import io.whozoss.factory.workflow.web.requireNamespaceId
import io.whozoss.factory.workflow.web.resolveWorkflowCaller
import io.whozoss.factory.web.factoryError
import io.whozoss.factory.workflow.domain.WorkflowBlockerDto
import io.whozoss.factory.workflow.domain.WorkflowActionTypes
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowIdentifiers
import io.whozoss.factory.workflow.domain.WorkflowTicket
import io.whozoss.factory.workflow.domain.workflowException
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.service.CreateWorkflowRunService
import io.whozoss.factory.workflow.service.RelaunchWorkflowRunService
import io.whozoss.factory.workflow.service.RetryChannels
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.web.WorkflowDataEnvelope
import io.whozoss.factory.workstream.WorkstreamService
import io.whozoss.factory.workstream.projection.WorkstreamProjectionService
import io.whozoss.factory.workstream.web.WorkstreamProjectionResponse
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * Dedicated facade of the conversational `FACTORY_WORKSTREAM` HTTP_API integration.
 *
 * Nine operations replace the former bridge tools: `list_workflows`,
 * `get_workflow`, `get_step_attempts`, `get_blockers`, `get_required_human_actions`,
 * `get_workstream` (read), `start_workflow`, `relaunch_workflow` and `request_agent_retry` (write).
 *
 * It is an ordinary authenticated API: the caller is whoever the
 * `AuthenticationFilter` admitted (the OS user in local mode, or the user a Factory JWT / proxy header identifies in auth mode), and
 * the tenant is that user's scope. The namespace is resolved from the workstream
 * registry of that organization (a domain rule, not an authorization one). Only
 * launch initializes a missing mapping; reads, retry and relaunch are lookup-only.
 * Workflow and step identifiers supplied by the model are references.
 *
 * Governed retries queue directly, using the same commands as the Cockpit.
 * Human validations are listed for information only and cannot be answered here.
 */
@RestController
@RequestMapping("/api/factory/workstream-service")
@Tag(name = "workstream-service", description = "FACTORY_WORKSTREAM HTTP_API facade")
class WorkstreamServiceController(
    private val workflowService: WorkflowService,
    private val durableAttempts: DurableAgentAttemptService,
    private val projectionService: WorkstreamProjectionService,
    private val workstreamService: WorkstreamService,
    private val createWorkflowRunService: CreateWorkflowRunService,
    private val relaunchWorkflowRunService: RelaunchWorkflowRunService,
    private val sessionProperties: SessionProperties,
    /** Reads the pull request recorded by an `open-pull-request` code step (null in narrow unit tests). */
    private val evidenceRepository: WorkflowEvidenceRepository? = null,
) {

    // ----- reads ---------------------------------------------------------

    @GetMapping("/workflows", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(operationId = "list_workflows", summary = "List the workflows of the configured workstream.")
    fun listWorkflows(
        @RequestParam(name = "namespaceId") namespaceId: String,
        @RequestParam(name = "state", required = false) state: String?,
        @RequestParam(name = "workflowType", required = false) workflowType: String?,
        @RequestParam(name = "limit", required = false) limit: Int?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveCaller(user, namespaceId)
        val namespace = workstreamService.requireConfiguredNamespace(caller.scope)
        val resolvedState = state?.takeIf { it.isNotBlank() } ?: "active"
        if (resolvedState !in setOf("active", "removed")) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "state must be active or removed.")
        }
        val type = workflowType?.takeIf { it.isNotBlank() }?.also {
            if (!ID_PATTERN.matches(it)) throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "workflowType is invalid.")
        }
        val listed = workflowService.listProjections(
            caller.scope,
            namespace,
            resolvedState,
            type,
            (limit ?: DEFAULT_LIST_LIMIT).coerceIn(1, MAX_LIST_LIMIT),
        )
        val items = (listed["items"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { item ->
            val projection = item["projection"] as? Map<*, *>
            mapOf(
                "workflowId" to item["workflowId"],
                "namespaceId" to item["namespaceId"],
                "workflowType" to projection?.get("workflowType"),
                "title" to projection?.get("title"),
                "status" to projection?.get("status"),
                "revision" to item["revision"],
            )
        }
        return WorkflowDataEnvelope(mapOf("items" to items, "truncated" to (listed["truncated"] == true)))
    }

    @GetMapping("/workflows/{workflowId}", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(operationId = "get_workflow", summary = "Read the authoritative state of one workflow.")
    fun getWorkflow(
        @RequestParam(name = "namespaceId") namespaceId: String,
        @PathVariable workflowId: String,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveCaller(user, namespaceId)
        val id = requireWorkflowId(workflowId)
        val namespace = workstreamService.requireConfiguredNamespace(caller.scope)
        val state = workflowService.getProjection(caller.scope, namespace, id)
        if (state["state"] != "existing") {
            return WorkflowDataEnvelope(mapOf("state" to state["state"], "workflowId" to id, "namespaceId" to namespace))
        }
        val projection = state["projection"] as? Map<*, *>
        val steps = (projection?.get("steps") as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { step ->
            mapOf("id" to step["id"], "name" to step["name"], "status" to step["status"])
        }
        val actions = workflowService.workflowActions(caller.scope, namespace, id, canReply = false, actorId = caller.userId)
        val attempts = durableAttempts.findByWorkflow(caller.scope, namespace, id)
        return WorkflowDataEnvelope(
            linkedMapOf(
                "state" to "existing",
                "workflowId" to id,
                "namespaceId" to namespace,
                "revision" to state["revision"],
                "workflowType" to projection?.get("workflowType"),
                "title" to projection?.get("title"),
                "status" to projection?.get("status"),
                "steps" to steps,
                "blockers" to actions.blockers.take(MAX_ITEMS).map(::blockerView),
                // Expose the same retry targets the Cockpit offers, including sub-case recovery.
                "allowedActions" to actions.allowedActions
                    .filter { it.type in RETRY_TYPES }
                    .map { action ->
                        buildMap {
                            put("type", action.type)
                            put("stepId", action.stepId)
                            put("stepKind", action.stepKind)
                            put("expectedRevision", action.expectedRevision)
                            action.attemptId?.let { put("attemptId", it) }
                            action.caseId?.let { put("caseId", it) }
                        }
                    },
                "attempts" to attempts.take(MAX_ITEMS).map { it.toDto() },
                "attemptsTruncated" to (attempts.size > MAX_ITEMS),
                "pullRequest" to pullRequestOf(caller.scope, namespace, id),
            ),
        )
    }

    /**
     * The draft pull request opened by the run's Factory `open-pull-request` code step (passing evidence, its
     * log carries GitHub's `Opened pull request #n: url`), so a caller such as coday-durable learns it from the
     * workflow itself. `null` while there is none.
     */
    private fun pullRequestOf(scope: TenantScope, namespaceId: String, workflowId: String): Map<String, Any?>? =
        evidenceRepository?.let { CaseGitOperations.pullRequestOf(it.list(scope, namespaceId, workflowId)) }

    @GetMapping("/workflows/{workflowId}/attempts", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(operationId = "get_step_attempts", summary = "List the durable attempts of a workflow, optionally of one step.")
    fun getStepAttempts(
        @RequestParam(name = "namespaceId") namespaceId: String,
        @PathVariable workflowId: String,
        @RequestParam(name = "stepId", required = false) stepId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveCaller(user, namespaceId)
        val id = requireWorkflowId(workflowId)
        val namespace = workstreamService.requireConfiguredNamespace(caller.scope)
        val step = stepId?.takeIf { it.isNotBlank() }?.also { requireStepId(it) }
        val attempts = durableAttempts.findByWorkflow(caller.scope, namespace, id)
            .filter { step == null || it.stepId == step }
        return WorkflowDataEnvelope(
            mapOf("items" to attempts.take(MAX_ITEMS).map { it.toDto() }, "truncated" to (attempts.size > MAX_ITEMS)),
        )
    }

    @GetMapping("/workflows/{workflowId}/blockers", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(operationId = "get_blockers", summary = "List the active blockers of a workflow.")
    fun getBlockers(
        @RequestParam(name = "namespaceId") namespaceId: String,
        @PathVariable workflowId: String,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveCaller(user, namespaceId)
        val blockers = workflowService
            .workflowActions(caller.scope, workstreamService.requireConfiguredNamespace(caller.scope), requireWorkflowId(workflowId), canReply = false, actorId = caller.userId)
            .blockers
        return WorkflowDataEnvelope(
            mapOf("items" to blockers.take(MAX_ITEMS).map(::blockerView), "truncated" to (blockers.size > MAX_ITEMS)),
        )
    }

    @GetMapping("/workflows/{workflowId}/human-actions", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        operationId = "get_required_human_actions",
        summary = "List the pending human decisions of a workflow. Information only: they are answered in Factory.",
    )
    fun getRequiredHumanActions(
        @RequestParam(name = "namespaceId") namespaceId: String,
        @PathVariable workflowId: String,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveCaller(user, namespaceId)
        val interactions = openInteractions(
            caller.scope,
            workstreamService.requireConfiguredNamespace(caller.scope),
            requireWorkflowId(workflowId),
        )
        return WorkflowDataEnvelope(
            mapOf(
                "items" to interactions.take(MAX_ITEMS).map { interaction ->
                    mapOf(
                        "interactionId" to interaction["interactionId"],
                        "stepId" to interaction["stepId"],
                        "interactionType" to interaction["interactionType"],
                        "prompt" to interaction["prompt"],
                        "expectedRevision" to interaction["revision"],
                        // Human validations belong to Factory only.
                        "answerableFromThisChannel" to false,
                    )
                },
                "truncated" to (interactions.size > MAX_ITEMS),
            ),
        )
    }

    @GetMapping("/workstreams/{workstreamId}", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(operationId = "get_workstream", summary = "Read the bounded aggregated projection of the configured workstream.")
    fun getWorkstream(
        @RequestParam(name = "namespaceId") namespaceId: String,
        @PathVariable workstreamId: String,
        @RequestParam(name = "limit", required = false) limit: Int?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkstreamProjectionResponse> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        val namespace = workstreamService.requireConfiguredNamespace(caller.scope)
        // The projection checks the requested workstream against the resolved namespace mapping.
        val factoryCaller = FactoryCaller(caller.scope, user.userId, user.userId, null)
        return ResponseEntity.ok(projectionService.getAggregatedProjection(factoryCaller, workstreamId, namespace, limit))
    }

    // ----- writes --------------------------------------------------------

    @PostMapping("/workflows", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(operationId = "start_workflow", summary = "Create a workflow run. Factory owns its identity and execution.")
    fun startWorkflow(
        @RequestParam(name = "namespaceId") namespaceId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Map<String, Any?>>> {
        // Validate all request shape and key constraints before initialization can write.
        val requestedNamespace = requireNamespaceId(namespaceId.trim().lowercase())
        val request = body ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        if (request.keys.any { it !in START_FIELDS }) throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        for (field in listOf("title", "ticket", "initialRequest")) {
            if (request.containsKey(field) && request[field] !is String) {
                throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "$field must be a string.")
            }
        }
        val definitionVersion = optionalPin(request, "definitionVersion")
        val definitionHash = optionalPin(request, "definitionHash")
        if ((definitionVersion == null) != (definitionHash == null) ||
            (definitionVersion != null && (definitionVersion.length > 128 || !DEFINITION_VERSION_PATTERN.matches(definitionVersion) ||
                definitionHash == null || !DEFINITION_HASH_PATTERN.matches(definitionHash)))
        ) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "definitionVersion and a canonical definitionHash are required together.")
        }
        val workflowType = (request["workflowType"] as? String)?.trim()
            ?.takeIf { ID_PATTERN.matches(it) }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "workflowType is invalid.")
        val title = (request["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        if (title != null && title.length > MAX_TITLE) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "title must not exceed $MAX_TITLE characters.")
        }
        val ticket = (request["ticket"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        if (ticket != null && !TICKET_PATTERN.matches(ticket)) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "ticket is invalid.")
        }
        val key = idempotencyKey?.trim()?.takeIf { KEY_PATTERN.matches(it) }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "A valid Idempotency-Key is required.")

        // Reuse the race-safe initializer; existing entries (including governance
        // and inactive status) are never reset. No other facade operation initializes.
        val workstream = workstreamService.findOrInitializeForNamespace(user.organizationId, requestedNamespace)
        val caller = ScopedCaller(TenantScope(user.organizationId, workstream.workstreamId), user.userId)
        val namespace = workstreamService.requireConfiguredNamespace(caller.scope)
        assertWorkflowTypeAllowed(caller.scope, workflowType)

        // The key is namespaced by the user, so two callers can never collide, and
        // an identical key with a different payload is rejected by the existing
        // command-hash identity check.
        val result = createWorkflowRunService.create(
            scope = caller.scope,
            namespaceId = namespace,
            actorId = caller.userId,
            // No runtime case is invented: this run is not attributed to an AgentOS case.
            caseId = null,
            command = CreateWorkflowRunService.Command(
                workflowType = workflowType,
                title = title,
                initialRequest = (request["initialRequest"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
                parameters = ticket?.let { mapOf("ticket" to it) } ?: emptyMap(),
                idempotencyKey = "svc:${caller.userId}:$key",
                definitionVersion = definitionVersion,
                definitionHash = definitionHash,
            ),
            repoRoot = sessionProperties.defaultRepoRoot?.takeIf { it.isNotBlank() },
        )
        val data = result.data as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val view = linkedMapOf<String, Any?>(
            "workflowId" to data["workflowId"],
            "namespaceId" to namespace,
            "title" to data["title"],
            "revision" to data["revision"],
            "created" to data["created"],
            "queued" to data["queued"],
            "idempotent" to data["idempotent"],
            "submissionId" to data["submissionId"],
            "submissionStatus" to data["submissionStatus"],
        )
        return ResponseEntity.status(result.status).body(WorkflowDataEnvelope(view))
    }

    @PostMapping("/workflows/{workflowId}/relaunch", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(operationId = "relaunch_workflow", summary = "Relaunch a workflow as a new independent run.")
    @ApiResponses(
        ApiResponse(responseCode = "201", description = "New independent run created."),
        ApiResponse(responseCode = "200", description = "Idempotent replay."),
        ApiResponse(
            responseCode = "400",
            description = "INVALID_START_REQUEST, INVALID_WORKFLOW_ID or INVALID_NAMESPACE_ID.",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "WORKSTREAM_BOUNDARY_VIOLATION or WORKSTREAM_NAMESPACE_MAPPING_INVALID.",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "WORKFLOW_NOT_FOUND or WORKFLOW_DEFINITION_NOT_FOUND.",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "WORKFLOW_REMOVED, WORKFLOW_PURGED, ACTION_NOT_ALLOWED, WORKFLOW_IDENTITY_CONFLICT, " +
                "WORKFLOW_DEFINITION_MISMATCH, WORKFLOW_DEFINITION_DEPRECATED or RELAUNCH_INPUTS_INCOMPATIBLE.",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
    )
    fun relaunchWorkflow(
        @RequestParam(name = "namespaceId") namespaceId: String,
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Map<String, Any?>>> {
        val request = body ?: emptyMap()
        if (request.keys.any { it !in RELAUNCH_FIELDS } || request.values.any { it !is String }) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        }
        val key = idempotencyKey?.trim()?.takeIf { KEY_PATTERN.matches(it) }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "A valid Idempotency-Key is required.")
        val id = requireWorkflowId(workflowId)
        val caller = resolveCaller(user, namespaceId)
        val namespace = workstreamService.requireConfiguredNamespace(caller.scope)
        val overrides = RelaunchWorkflowRunService.RelaunchOverrides(
            titleSet = request.containsKey("title"),
            title = request["title"] as? String,
            initialRequestSet = request.containsKey("initialRequest"),
            initialRequest = request["initialRequest"] as? String,
        )
        val plan = relaunchWorkflowRunService.prepare(caller.scope, namespace, id, overrides, "svc:${caller.userId}:$key")
        assertWorkflowTypeAllowed(caller.scope, plan.workflowType)
        val result = relaunchWorkflowRunService.execute(
            caller.scope,
            namespace,
            caller.userId,
            plan,
            sessionProperties.defaultRepoRoot?.takeIf { it.isNotBlank() },
        )
        val data = result.data as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val view = listOf(
            "workflowId", "sourceWorkflowId", "namespaceId", "title", "revision", "created", "queued",
            "idempotent", "submissionId", "submissionStatus",
        ).associateWith { data[it] }
        return ResponseEntity.status(result.status).body(WorkflowDataEnvelope(view))
    }

    @PostMapping("/workflows/{workflowId}/retries", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(operationId = "request_agent_retry", summary = "Request a governed retry of a failed step.")
    fun requestRetry(
        @RequestParam(name = "namespaceId") namespaceId: String,
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
    ): ResponseEntity<WorkflowDataEnvelope<Map<String, Any?>>> {
        val caller = resolveCaller(user, namespaceId)
        val id = requireWorkflowId(workflowId)
        val request = body ?: throw workflowException(WorkflowErrorCodes.INVALID_RETRY_REQUEST, "Retry request is invalid.")
        if (request.keys.any { it !in RETRY_FIELDS }) {
            throw workflowException(WorkflowErrorCodes.INVALID_RETRY_REQUEST, "Retry request is invalid.")
        }
        val namespace = workstreamService.requireConfiguredNamespace(caller.scope)
        val stepId = (request["stepId"] as? String)?.also { requireStepId(it) }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_RETRY_REQUEST, "stepId is required.")
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
            ?: throw workflowException(WorkflowErrorCodes.INVALID_RETRY_REQUEST, "expectedRevision is required.")
        if (request.containsKey("reasonCode") && (request["reasonCode"] as? String)?.matches(REASON_PATTERN) != true) {
            throw workflowException(WorkflowErrorCodes.INVALID_RETRY_REQUEST, "reasonCode is invalid.")
        }
        val context = if (request.containsKey("additionalContext")) {
            (request["additionalContext"] as? String)?.takeIf { it.length <= 4000 }
                ?: throw workflowException(WorkflowErrorCodes.INVALID_RETRY_REQUEST, "additionalContext is invalid.")
        } else null
        val type = if (request.containsKey("type")) {
            (request["type"] as? String)?.takeIf { it in RETRY_TYPES }
                ?: throw workflowException(WorkflowErrorCodes.INVALID_RETRY_REQUEST, "type is invalid.")
        } else WorkflowActionTypes.RETRY
        val key = if (idempotencyKey == null) {
            "svc-retry:${caller.userId}:$type:$stepId:$expectedRevision"
        } else {
            val supplied = idempotencyKey.trim().takeIf { KEY_PATTERN.matches(it) }
                ?: throw workflowException(WorkflowErrorCodes.INVALID_RETRY_REQUEST, "Idempotency-Key is invalid.")
            "svc:${caller.userId}:$supplied"
        }
        val subCase = type == WorkflowActionTypes.RETRY_IN_SUB_CASE
        val result = if (subCase) {
            workflowService.retryFailedStepInSubCase(caller.scope, namespace, id, stepId, expectedRevision, context, caller.userId, key, RetryChannels.WORKSTREAM)
        } else {
            workflowService.retryFailedStep(caller.scope, namespace, id, stepId, expectedRevision, context, caller.userId, key, RetryChannels.WORKSTREAM)
        }
        val response = result.data as Map<*, *>
        val view = buildMap {
            put("status", "accepted")
            put("workflowId", id)
            put("stepId", stepId)
            put("type", type)
            put("stepKind", if (subCase) "agent" else response["stepKind"] ?: "agent")
            for (field in listOf("attemptId", "executionId", "caseId", "revision", "submissionId", "queued", "idempotent")) {
                response[field]?.let { put(field, it) }
            }
            put("message", "Retry of step $stepId queued.")
        }
        return ResponseEntity.status(result.status).body(WorkflowDataEnvelope(view))
    }

    // ----- helpers -------------------------------------------------------

    private data class ScopedCaller(val scope: TenantScope, val userId: String)

    private fun resolveCaller(user: AuthenticatedUser, namespaceId: String): ScopedCaller {
        val resolved = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return ScopedCaller(resolved.scope, user.userId)
    }

    private fun assertWorkflowTypeAllowed(scope: TenantScope, workflowType: String) {
        val workstream = workstreamService.findDomain(scope, scope.workstreamId)
            ?: factoryError(403, "WORKSTREAM_NAMESPACE_MAPPING_INVALID", "The workstream namespace mapping is unavailable.")
        if (workstream.allowedWorkflowTypes.isNotEmpty() && workflowType !in workstream.allowedWorkflowTypes) {
            factoryError(403, "WORKSTREAM_BOUNDARY_VIOLATION", "The workflow type is not allowed in this workstream.")
        }
    }

    private fun openInteractions(scope: TenantScope, namespace: String, workflowId: String): List<Map<*, *>> =
        ((workflowService.listInteractions(scope, namespace, workflowId, openOnly = true).data as? Map<*, *>)?.get("items") as? List<*>)
            .orEmpty()
            .filterIsInstance<Map<*, *>>()

    private fun blockerView(blocker: WorkflowBlockerDto): Map<String, Any?> = buildMap {
        put("code", blocker.code)
        put("stepId", blocker.stepId)
        put("message", blocker.message)
        blocker.details?.let { put("details", it) }
    }

    private fun optionalPin(request: Map<String, Any?>, field: String): String? {
        if (!request.containsKey(field)) return null
        return (request[field] as? String)?.takeIf { it.isNotBlank() }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "$field must be a nonblank string.")
    }

    private fun requireWorkflowId(raw: String): String =
        raw.takeIf { ID_PATTERN.matches(it) }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_WORKFLOW_ID, "workflowId is invalid.")

    private fun requireStepId(raw: String) {
        if (!STEP_PATTERN.matches(raw)) throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "stepId is invalid.")
    }

    private companion object {
        const val MAX_ITEMS = 50
        const val DEFAULT_LIST_LIMIT = 50
        const val MAX_LIST_LIMIT = 200
        const val MAX_TITLE = 200

        val ID_PATTERN = WorkflowIdentifiers.WORKFLOW_ID_PATTERN
        val STEP_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._:@-]{0,127}$")
        val KEY_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._:@-]{0,127}$")
        val TICKET_PATTERN = WorkflowTicket.WORKSTREAM_START_PATTERN
        val DEFINITION_VERSION_PATTERN = Regex("""^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$""")
        val DEFINITION_HASH_PATTERN = Regex("^[0-9a-f]{64}$")
        val REASON_PATTERN = Regex("^[A-Za-z0-9._-]{1,64}$")
        val START_FIELDS = setOf("workflowType", "title", "ticket", "initialRequest", "definitionVersion", "definitionHash")
        val RELAUNCH_FIELDS = setOf("title", "initialRequest")
        val RETRY_FIELDS = setOf("stepId", "expectedRevision", "reasonCode", "additionalContext", "type")
        val RETRY_TYPES = setOf(WorkflowActionTypes.RETRY, WorkflowActionTypes.RETRY_IN_SUB_CASE)
    }
}
