package io.whozoss.factory.workflow.web

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.tags.Tag
import io.whozoss.factory.agentattempt.domain.DurableAgentAttemptDto
import io.whozoss.factory.agentattempt.domain.toDto
import io.whozoss.factory.agentattempt.service.AgentStepQuestionService
import io.whozoss.factory.agentattempt.service.BridgeCancellationService
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.config.SessionProperties
import io.whozoss.factory.error.ErrorResponse
import io.whozoss.factory.capability.CapabilityExecutionService
import io.whozoss.factory.capability.NeedsResearchRouter
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.web.AuthenticatedUser
import io.whozoss.factory.workflow.domain.ControllerExecutionInput
import io.whozoss.factory.workflow.domain.ControllerRequestInput
import io.whozoss.factory.workflow.domain.HumanWaitsResponseDto
import io.whozoss.factory.workflow.domain.WorkflowActionsResponseDto
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowIdentifiers
import io.whozoss.factory.workflow.domain.WorkflowExecution
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.WorkflowStartCommand
import io.whozoss.factory.workflow.domain.WorkflowException
import io.whozoss.factory.workflow.domain.workflowException
import io.whozoss.factory.workflow.service.CreateWorkflowRunService
import io.whozoss.factory.workflow.service.RelaunchWorkflowRunService
import io.whozoss.factory.workflow.service.SessionRunService
import io.whozoss.factory.workflow.service.SessionRunSubmissionService
import io.whozoss.factory.workflow.service.WorkflowHttpResult
import io.whozoss.factory.workflow.service.HumanWaitProjectionService
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workstream.WorkstreamService
import io.whozoss.factory.workstream.domain.WorkstreamStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import mu.KotlinLogging

/**
 * Canonical HTTP surface of the workflow aggregate.
 *
 * Port of the Node dashboard route handlers
 * (`workflow-projection-routes.mjs`, `workflow-transition-routes.mjs`,
 * `workflow-code-transition-routes.mjs`, `workflow-evidence-routes.mjs`,
 * `workflow-human-interaction-routes.mjs`,
 * `workflow-operational-metrics-routes.mjs`, `factory-frontend-run-routes.mjs`).
 *
 * Success responses use the `{ "data": ... }` envelope; failures are rendered by
 * the shared `FactoryExceptionHandler` as `{ "error": { code, message } }`.
 * Authentication is done once by the `AuthenticationFilter`; a handler only reads
 * the [AuthenticatedUser] (its id and tenant scope). The `namespaceId` is a request
 * input: a body field, or a query parameter on a GET.
 */
@RestController
@RequestMapping("/api/factory/workflows")
@Tag(name = "workflows", description = "Workflow projections, transitions and interactions")
class WorkflowController(
    private val service: WorkflowService,
    private val createWorkflowRunService: CreateWorkflowRunService,
    private val relaunchWorkflowRunService: RelaunchWorkflowRunService,
    private val sessionRunService: SessionRunService,
    private val sessionRunSubmissionService: SessionRunSubmissionService,
    private val sessionProperties: SessionProperties,
    private val agentOsProxyClient: AgentOsProxyClient,
    private val workstreamService: WorkstreamService,
    /**
     * Read side of the durable execution attempts, used by the Factory Cockpit
     * attempts listing route.
     */
    private val durableAgentAttemptService: DurableAgentAttemptService,
    /**
     * Phase 4 ask-step-question channel: the human answer to a worker step
     * question supersedes attempt N and registers the resumption attempt N+1.
     */
    private val agentStepQuestionService: AgentStepQuestionService,
    /**
     * Optional bridge cancellation command. Present only when the AgentOS
     * execution adapter is enabled; the cancellation route reports a clean 503
     * otherwise.
     */
    private val bridgeCancellationService: BridgeCancellationService? = null,
    private val humanWaitProjectionService: HumanWaitProjectionService? = null,
) {

    private val logger = KotlinLogging.logger {}

    // ----- collection / detail ------------------------------------------

    @GetMapping(produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "List workflow projections in an explicit namespace; an unmapped namespace returns an empty collection.")
    fun list(
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @RequestParam(name = "state", required = false) state: String?,
        @RequestParam(name = "workflowType", required = false) workflowType: String?,
        @RequestParam(name = "limit", required = false) limit: Int?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val namespace = requireNamespaceId(namespaceId?.trim()?.lowercase())
        val lifecycleState = state ?: "active"
        if (lifecycleState !in setOf("active", "removed")) {
            throw workflowException(WorkflowErrorCodes.UNSUPPORTED_STATE, "state must be active or removed.")
        }
        // A namespace may exist in AgentOS before its first Factory run. Do not
        // create a mapping, invent a scope, or swallow lookup errors on this GET.
        val workstream = workstreamService.findByNamespace(user.organizationId, namespace)
            ?: return WorkflowDataEnvelope(mapOf(
                "namespaceId" to namespace,
                "state" to lifecycleState,
                "items" to emptyList<Any>(),
                "truncated" to false,
            ))
        return WorkflowDataEnvelope(
            service.listProjections(TenantScope(user.organizationId, workstream.workstreamId), namespace, lifecycleState, workflowType, limit),
        )
    }

    @GetMapping(path = ["/{workflowId}"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Read a workflow projection or its lifecycle state.")
    fun detail(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.getProjection(caller.scope, caller.namespaceId, workflowId))
    }

    @DeleteMapping(path = ["/{workflowId}"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Remove a workflow projection (recoverable).")
    @Suppress("UNCHECKED_CAST")
    fun remove(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.remove(caller.scope, caller.namespaceId, workflowId).data as Map<String, Any?>)
    }

    // ----- projection ----------------------------------------------------

    @GetMapping(path = ["/{workflowId}/projection"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Read the current workflow projection.")
    fun projection(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.getProjection(caller.scope, caller.namespaceId, workflowId))
    }

    @PutMapping(path = ["/{workflowId}/projection"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Publish a declarative workflow projection.")
    fun publishProjection(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        val allowed = setOf("projection", "execution", "expectedRevision")
        if (request.keys.any { it !in allowed }) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Request body must contain projection and execution.")
        }
        val execution = requireExecution(request["execution"] as? Map<*, *>)
        val caller = resolveWorkflowCaller(user, execution.namespaceId, workstreamService = workstreamService)
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
        return respond(
            service.publishProjection(
                caller.scope,
                caller.namespaceId,
                workflowId,
                request["projection"],
                expectedRevision,
                execution.toJson(),
            ),
        )
    }

    @PutMapping(path = ["/{workflowId}/title"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Rename a run (display title only).")
    fun renameRun(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Any?> {
        val request = requireBody(body)
        if (request.keys.any { it !in setOf("namespaceId", "title") }) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Only namespaceId and title are accepted.")
        }
        val title = request["title"] as? String
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "title is required.")
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.renameWorkflow(caller.scope, caller.namespaceId, workflowId, title).data)
    }

    // ----- create / compatibility start ---------------------------------

    @PostMapping(produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Create and durably submit a workflow run. Factory assigns identity and execution context.")
    fun createRun(
        @RequestBody(required = false) body: Map<String, Any?>?,
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        val allowedFields = setOf("namespaceId", "caseId", "workflowType", "title", "initialRequest", "parameters", "definitionVersion", "definitionHash")
        if (request.keys.any { it !in allowedFields }) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        }
        val namespace = (request["namespaceId"] as? String)?.trim()?.lowercase()?.takeIf { isValidNamespaceId(it) }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_NAMESPACE_ID, "A valid namespaceId is required.")
        val workflowType = request["workflowType"] as? String
            ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        for (field in listOf("definitionVersion", "definitionHash")) {
            if (request.containsKey(field) && (request[field] !is String || (request[field] as String).isBlank())) {
                throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "$field must be a nonblank string.")
            }
        }
        val suppliedKey = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "Idempotency-Key is required.")
        val parameters = (request["parameters"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value } ?: emptyMap()
        // The registry mapping of the namespace selects the workstream the run is stored under.
        val selectedWorkstream = workstreamService.findOrInitializeForNamespace(user.organizationId, namespace)
        if (selectedWorkstream.status != WorkstreamStatus.ACTIVE) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "The namespace workstream is inactive.")
        }
        val selectedScope = TenantScope(user.organizationId, selectedWorkstream.workstreamId)
        val repoRoot = resolveRepoRoot(namespace, user.userId)
            ?: sessionProperties.defaultRepoRoot?.takeIf { it.isNotBlank() }
        return respond(
            createWorkflowRunService.create(
                selectedScope,
                namespace,
                user.userId,
                (request["caseId"] as? String)?.takeIf { it.isNotBlank() },
                CreateWorkflowRunService.Command(
                    workflowType = workflowType,
                    title = request["title"] as? String,
                    initialRequest = request["initialRequest"] as? String,
                    parameters = parameters,
                    idempotencyKey = suppliedKey,
                    definitionVersion = request["definitionVersion"] as? String,
                    definitionHash = request["definitionHash"] as? String,
                ),
                repoRoot,
            ),
        )
    }

    @PostMapping(path = ["/{workflowId}/relaunch"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Relaunch a run as a new independent run with the same pinned definition, ticket and inputs.")
    @ApiResponses(
        ApiResponse(responseCode = "201", description = "New independent run created."),
        ApiResponse(responseCode = "200", description = "Idempotent replay."),
        ApiResponse(
            responseCode = "400",
            description = "INVALID_START_REQUEST, INVALID_WORKFLOW_ID or INVALID_NAMESPACE_ID.",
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
    fun relaunchRun(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = body ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        if (request.keys.any { it !in setOf("namespaceId", "title", "initialRequest") } ||
            listOf("title", "initialRequest").any { request.containsKey(it) && request[it] !is String }) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        }
        val key = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "A valid Idempotency-Key is required.")
        if (!WorkflowIdentifiers.WORKFLOW_ID_PATTERN.matches(workflowId)) {
            throw workflowException(WorkflowErrorCodes.INVALID_WORKFLOW_ID)
        }
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        if (workstreamService.findDomain(caller.scope, caller.scope.workstreamId)?.status != WorkstreamStatus.ACTIVE) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "The namespace workstream is inactive.")
        }
        val root = resolveRepoRoot(caller.namespaceId, user.userId) ?: sessionProperties.defaultRepoRoot
        val overrides = RelaunchWorkflowRunService.RelaunchOverrides(
            titleSet = request.containsKey("title"),
            title = request["title"] as? String,
            initialRequestSet = request.containsKey("initialRequest"),
            initialRequest = request["initialRequest"] as? String,
        )
        val plan = relaunchWorkflowRunService.prepare(caller.scope, caller.namespaceId, workflowId, overrides, key)
        return respond(relaunchWorkflowRunService.execute(caller.scope, caller.namespaceId, caller.actorId, plan, root))
    }

    /** @deprecated Compatibility route for callers that still own workflow identity. */
    @Deprecated("Use POST /api/factory/workflows; Factory now owns workflow identity and execution attribution.")
    @PostMapping(path = ["/{workflowId}/start"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Start a governed workflow instance from a definition.")
    fun start(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> = startInternal(workflowId, body, user)

    @PostMapping(path = ["/start"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Start a governed workflow instance (collection form).")
    fun startCollection(
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        val workflow = request["workflow"] as? Map<*, *>
            ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        val workflowId = workflow["workflowId"] as? String
            ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        return startInternal(workflowId, body, user)
    }

    private fun startInternal(
        workflowId: String,
        body: Map<String, Any?>?,
        user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        if (request.keys.any { it !in setOf("workflow", "execution", "controllerRequest") }) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Request body must contain workflow, execution and controllerRequest.")
        }
        val workflow = (request["workflow"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        if (workflow.keys.any { it !in setOf("workflowId", "workflowType", "title", "relations", "ticket") } ||
            workflow["workflowId"] != workflowId ||
            workflow["workflowType"] !is String ||
            (workflow["title"] as? String).isNullOrBlank()
        ) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        }
        val execution = requireExecution(request["execution"] as? Map<*, *>)
        val caller = resolveWorkflowCaller(user, execution.namespaceId, workstreamService = workstreamService)
        // The optional ticket may be carried by the workflow object (preferred) or
        // the top-level request. It is mirrored into `relations` so the branch
        // naming / session context can read it from the persisted instance.
        val ticket = ((workflow["ticket"] as? String) ?: (request["ticket"] as? String))?.takeIf { it.isNotBlank() }
        val explicitRelations = (workflow["relations"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
        val relations: Map<String, Any?>? = when {
            explicitRelations != null && ticket != null -> explicitRelations + ("ticket" to ticket)
            explicitRelations != null -> explicitRelations
            ticket != null -> mapOf("rootWorkflowId" to workflowId, "ticket" to ticket)
            else -> null
        }
        val requestText = (request["controllerRequest"] as? String)?.trim()
            ?: if (isFactoryCockpitExecution(execution)) {
                throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "controllerRequest is required.")
            } else {
                null
            }
        if (requestText != null && (requestText.isEmpty() || requestText.length > CONTROLLER_REQUEST_MAX)) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "controllerRequest must contain 1 to $CONTROLLER_REQUEST_MAX characters.")
        }
        val command = WorkflowStartCommand(
            workflowId = workflowId,
            workflowType = workflow["workflowType"] as String,
            title = workflow["title"] as String,
            // The title is mandatory on this deprecated route, hence always explicit.
            caseTitleExplicit = true,
            relations = relations,
            ticket = ticket,
            controllerRequest = (requestText ?: "").let {
                ControllerRequestInput(
                    text = it,
                    namespaceId = caller.namespaceId,
                    observedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString(),
                    actorId = caller.actorId,
                    source = CONTROLLER_REQUEST_SOURCE,
                )
            },
        )
        val repoRoot = resolveRepoRoot(caller.namespaceId, user.userId)
            ?: sessionProperties.defaultRepoRoot?.takeIf { it.isNotBlank() }
        return respond(service.start(caller.scope, caller.namespaceId, command, execution.copy(actorId = caller.actorId), repoRoot, ownerExternalUserId = user.userId))
    }

    // ----- transitions ---------------------------------------------------

    @PostMapping(path = ["/{workflowId}/transitions"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Apply a revision-safe workflow transition.")
    fun transition(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Any?> = transitionInternal(workflowId, body, user, code = false)

    @PostMapping(path = ["/transitions"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Apply a revision-safe workflow transition (collection form).")
    fun transitionCollection(
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Any?> {
        val request = requireBody(body)
        val workflowId = transitionWorkflowId(request)
        return transitionInternal(workflowId, body, user, code = false)
    }

    @PostMapping(path = ["/{workflowId}/code-transitions"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Apply a deterministic code transition.")
    fun codeTransition(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Any?> = transitionInternal(workflowId, body, user, code = true)

    @PostMapping(path = ["/code-transitions"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Apply a deterministic code transition (collection form).")
    fun codeTransitionCollection(
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Any?> {
        val request = requireBody(body)
        val workflowId = transitionWorkflowId(request)
        return transitionInternal(workflowId, body, user, code = true)
    }

    private fun transitionInternal(
        workflowId: String,
        body: Map<String, Any?>?,
        user: AuthenticatedUser,
        code: Boolean,
    ): WorkflowDataEnvelope<Any?> {
        val request = requireBody(body)
        if (code) {
            if (request.keys.any { it != "transition" }) {
                throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Only transition is accepted.")
            }
        } else if (request.keys.any { it !in setOf("transition", "execution") }) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Request body must contain transition and execution.")
        }
        val caller = resolveWorkflowCaller(
            user,
            (request["execution"] as? Map<*, *>)?.get("namespaceId") as? String,
            workstreamService = workstreamService,
        )
        val result = if (code) {
            service.codeTransition(caller.scope, caller.namespaceId, workflowId, request["transition"])
        } else {
            val execution = executionFrom(request["execution"] as? Map<*, *>, caller.namespaceId)
            service.transition(caller.scope, caller.namespaceId, workflowId, request["transition"], execution)
        }
        return WorkflowDataEnvelope(result.data)
    }

    private fun transitionWorkflowId(request: Map<String, Any?>): String {
        val transition = request["transition"] as? Map<*, *>
        return transition?.get("workflowId") as? String
            ?: throw workflowException(WorkflowErrorCodes.INVALID_TRANSITION_REQUEST)
    }

    // ----- run / continue / retries --------------------------------------

    @PostMapping(path = ["/{workflowId}/run"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Run the frontend-controlled workflow.")
    fun run(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @RequestParam(name = "sync", required = false) sync: Boolean?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> = runInternal(workflowId, body, user, "run", sync ?: false)

    @PostMapping(path = ["/{workflowId}/continue"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Continue a paused workflow.")
    fun continueWorkflow(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @RequestParam(name = "sync", required = false) sync: Boolean?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> = runInternal(workflowId, body, user, "continue", sync ?: false)

    private fun runInternal(
        workflowId: String,
        body: Map<String, Any?>?,
        user: AuthenticatedUser,
        operation: String,
        sync: Boolean,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        val projection = service.getProjection(caller.scope, caller.namespaceId, workflowId)
        if (projection["state"] != "existing") {
            throw workflowException(
                if (projection["state"] == "absent") WorkflowErrorCodes.WORKFLOW_NOT_FOUND else WorkflowErrorCodes.WORKFLOW_REMOVED,
            )
        }
        val repoRoot = (request["repoRoot"] as? String)?.takeIf { it.isNotBlank() }
            ?: resolveRepoRoot(caller.namespaceId, user.userId)
            ?: sessionProperties.defaultRepoRoot?.takeIf { it.isNotBlank() }
            ?: throw workflowException(
                WorkflowErrorCodes.INVALID_REQUEST,
                "The namespace has no resolvable repository root and no explicit/default repoRoot was provided.",
            )
        val ticket = (request["ticket"] as? String)?.takeIf { it.isNotBlank() }
        if (!sync) {
            // Asynchronous, durable submission: enqueue the run and answer 202 with
            // the tracking identity. The bounded outbox worker drains it, so the
            // HTTP connection is never held for the agent turn and an undrained
            // submission survives a restart.
            val submission = sessionRunSubmissionService.submit(
                caller.scope,
                caller.namespaceId,
                workflowId,
                repoRoot,
                operation,
                ticket,
            )
            return ResponseEntity.accepted().body(
                WorkflowDataEnvelope(
                    mapOf(
                        "workflowId" to workflowId,
                        "namespaceId" to caller.namespaceId,
                        "operation" to operation,
                        "status" to if (submission.queued) "accepted" else submission.status,
                        "queued" to submission.queued,
                        "idempotent" to submission.idempotent,
                        "submissionId" to submission.submissionId,
                        "runtimeNotification" to "durable-outbox",
                    ),
                ),
            )
        }
        return ResponseEntity.ok(
            WorkflowDataEnvelope(
                runSession(caller.scope, caller.namespaceId, workflowId, Paths.get(repoRoot), operation, ticket),
            ),
        )
    }

    /**
     * Resolves the target repository from AgentOS' trusted namespace configPath.
     * The namespace points to its Coday configuration directory; the proxy
     * adapter returns its parent repository root.
     */
    private fun resolveRepoRoot(namespaceId: String, externalUserId: String?): String? =
        runCatching { agentOsProxyClient.resolveRepoRoot(namespaceId, externalUserId) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }

    private fun runSession(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        repoRoot: Path,
        operation: String,
        ticket: String?,
    ): Map<String, Any?> {
        val result = sessionRunService.runSession(scope, namespaceId, workflowId, repoRoot, ticket)
        return mapOf(
            "workflowId" to result.workflowId,
            "namespaceId" to result.namespaceId,
            "operation" to operation,
            "status" to result.status,
            "steps" to result.steps.map { mapOf("id" to it.stepId, "status" to it.status) },
            "runtimeNotification" to "not-configured",
        )
    }

    // ----- attempts / explicit cancellation ------------------------------

    /**
     * List every durable execution attempt of a workflow (Factory Cockpit).
     *
     * Returns a bounded, secret-free read model per attempt. An unknown or
     * attempt-less workflow degrades cleanly to an empty `{ "data": [] }` with
     * HTTP 200 (never an error).
     */
    @GetMapping(path = ["/{workflowId}/attempts"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "List durable execution attempts of a workflow.")
    fun listAttempts(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @RequestParam(name = "stepId", required = false) stepId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<List<DurableAgentAttemptDto>> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        val attempts = durableAgentAttemptService.findByWorkflow(caller.scope, caller.namespaceId, workflowId).map { it.toDto() }
        // Optional read-only step filter (Phase 6 Workstream Agent reads): a pure
        // in-memory filter over the bounded DTO list; an unknown step degrades to
        // an empty `{ "data": [] }` with HTTP 200, never an error.
        val stepFilter = stepId?.takeIf { it.isNotBlank() }
        return WorkflowDataEnvelope(stepFilter?.let { wanted -> attempts.filter { it.stepId == wanted } } ?: attempts)
    }

    /**
     * Explicit business cancellation of a durable agent attempt (Stop).
     *
     * Closing the SSE stream (or a browser tab) only stops *observing* the run;
     * it never cancels it. Cancellation requires this explicit, revision-fenced
     * command. AgentOS decides who may stop the run: the kill is sent with the caller's identity
     * (`403 STOP_NOT_AUTHORIZED` when refused, `503 STOP_RUNTIME_UNAVAILABLE` when AgentOS cannot be
     * reached for a caller who is not the run owner; nothing is changed in both cases). A Stop on an
     * attempt already stopped is a retry of the kill, which a cockpit offers while the kill is not proven.
     */
    @PostMapping(path = ["/{workflowId}/attempts/{attemptId}/cancel"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Explicitly cancel a durable agent attempt (Stop): authenticated kill, durable cancel, kill proof; also retries a Stop whose kill is not proven.")
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Stop recorded; killResult and killProven report what AgentOS did"),
        ApiResponse(
            responseCode = "403",
            description = "STOP_NOT_AUTHORIZED: AgentOS refused the caller's kill; nothing was changed",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "ATTEMPT_INVALID_TRANSITION or REVISION_CONFLICT; nothing was sent",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "503",
            description = "STOP_RUNTIME_UNAVAILABLE: AgentOS could not be reached to authorize the caller; nothing was changed",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
    )
    fun cancelAttempt(
        @PathVariable workflowId: String,
        @PathVariable attemptId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val request = requireBody(body)
        if (request.keys.any { it !in setOf("namespaceId", "expectedRevision", "reason") }) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Request body must contain expectedRevision.")
        }
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "expectedRevision is required.")
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        val cancellation = bridgeCancellationService
            ?: throw WorkflowException(
                "BRIDGE_CANCELLATION_UNAVAILABLE",
                "The AgentOS execution bridge is not enabled; explicit cancellation is unavailable.",
                503,
            )
        val reason = (request["reason"] as? String)?.takeIf { it.isNotBlank() } ?: BridgeCancellationService.DEFAULT_REASON
        val outcome = cancellation.requestCancel(
            caller.scope,
            caller.namespaceId,
            workflowId,
            attemptId,
            expectedRevision,
            reason,
            caller.actorId,
        )
        // The cancellation is committed. Enqueue a durable continuation (also on an idempotent
        // replay or a retry of the Stop, which heals a run left stuck by an earlier Stop) so the
        // sequencer seals the step and the run as cancelled even when no live sequencer observed the kill.
        enqueueCancellationContinuation(caller, user, workflowId, attemptId)
        return WorkflowDataEnvelope(
            mapOf(
                "workflowId" to outcome.workflowId,
                "attemptId" to outcome.attemptId,
                "stepId" to outcome.stepId,
                "status" to outcome.status.dbValue,
                "revision" to outcome.revision,
                "idempotent" to outcome.idempotent,
                "reconciledVerdict" to outcome.reconciledVerdict,
                "killResult" to outcome.killResult.name,
                "killProven" to outcome.killProven,
            ),
        )
    }

    /**
     * Best-effort durable continuation after a committed cancellation: never turns it into an error.
     */
    private fun enqueueCancellationContinuation(
        caller: WorkflowCaller,
        user: AuthenticatedUser,
        workflowId: String,
        attemptId: String,
    ) {
        val repoRoot = resolveRepoRoot(caller.namespaceId, user.userId)
            ?: sessionProperties.defaultRepoRoot?.takeIf { it.isNotBlank() }
        if (repoRoot == null) {
            logger.warn { "No repository root resolvable: no continuation enqueued after cancelling attempt '$attemptId' of workflow '$workflowId'" }
            return
        }
        runCatching {
            sessionRunSubmissionService.submit(
                caller.scope,
                caller.namespaceId,
                workflowId,
                repoRoot,
                "attempt-cancelled:$attemptId",
                null,
            )
        }.onFailure { error ->
            logger.warn(error) { "Continuation after cancelling attempt '$attemptId' of workflow '$workflowId' could not be enqueued" }
        }
    }

    @GetMapping(path = ["/{workflowId}/session"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Read the session DAG state (per-step statuses + overall status).")
    fun sessionState(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        val result = sessionRunService.sessionState(caller.scope, caller.namespaceId, workflowId)
            ?: throw workflowException(WorkflowErrorCodes.WORKFLOW_NOT_FOUND)
        return WorkflowDataEnvelope(
            mapOf(
                "workflowId" to result.workflowId,
                "namespaceId" to result.namespaceId,
                "status" to result.status,
                "steps" to result.steps.map { mapOf("id" to it.stepId, "status" to it.status) },
            ),
        )
    }

    @PostMapping(path = ["/{workflowId}/retries"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Open a retry for a blocked step.")
    fun retries(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        val allowed = setOf("namespaceId", "stepId", "expectedRevision", "reasonCode")
        val stepId = request["stepId"] as? String
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
        val reasonCode = request["reasonCode"] as? String
        if (request.keys.any { it !in allowed } || stepId == null || expectedRevision == null || reasonCode == null) {
            throw workflowException(WorkflowErrorCodes.INVALID_RETRY_REQUEST, "Retry request is invalid.")
        }
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        return respond(service.openRetry(caller.scope, caller.namespaceId, workflowId, stepId, expectedRevision, reasonCode))
    }

    @PostMapping(path = ["/{workflowId}/steps/{stepId}/research-resumptions"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Resume a NEEDS_RESEARCH step as a new attempt.")
    fun resumeResearch(
        @PathVariable workflowId: String,
        @PathVariable stepId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        if (request.keys.any { it !in setOf("namespaceId", "expectedRevision", "additionalContext") }) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Only namespaceId, expectedRevision and additionalContext are accepted.")
        }
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "expectedRevision is required.")
        val additionalContext = request["additionalContext"] as? String
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "additionalContext is required.")
        val key = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Idempotency-Key is required and must not exceed 128 characters.")
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        return respond(service.resumeResearch(caller.scope, caller.namespaceId, workflowId, stepId, expectedRevision, additionalContext, caller.actorId, key))
    }

    @PostMapping(path = ["/{workflowId}/steps/{stepId}/agent-continuations"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Continue an agent paused at its iteration limit.")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(
        required = true,
        content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = AgentContinuationRequestDto::class))],
    )
    @ApiResponses(
        ApiResponse(responseCode = "202", description = "Continuation accepted: the message was posted to the agent."),
        ApiResponse(
            responseCode = "200",
            description = "Idempotent replay of an identical continuation (`idempotent: true`), or the pause was already " +
                "continued (`status: already_continued`): nothing was posted.",
        ),
        ApiResponse(
            responseCode = "400",
            description = "INVALID_REQUEST (unknown field, missing field or Idempotency-Key) or INVALID_AGENT_CONTINUATION (message over 2000 characters)",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "401",
            description = "AGENT_ACTOR_REQUIRED or UNAUTHENTICATED: no authenticated actor",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "AGENT_CONTINUATION_STALE, AGENT_CONTINUATION_NOT_ALLOWED, REVISION_CONFLICT, " +
                "IDEMPOTENCY_KEY_COLLISION, WORKFLOW_SEALED or AGENT_ATTEMPT_NOT_FOUND",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "503",
            description = "AGENT_CONTINUATION_UNAVAILABLE: AgentOS could not be reached; nothing was saved",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
    )
    fun continueAgent(
        @PathVariable workflowId: String,
        @PathVariable stepId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(
            required = true,
            description = "Client-chosen key making the command replay-safe (1 to 128 characters).",
        )
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        if (request.keys.any { it !in setOf("namespaceId", "pauseEventId", "expectedRevision", "message") } ||
            (request["message"] != null && request["message"] !is String)
        ) {
            throw workflowException(
                WorkflowErrorCodes.INVALID_REQUEST,
                "Only namespaceId, pauseEventId, expectedRevision and message are accepted.",
            )
        }
        val pauseEventId = (request["pauseEventId"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "pauseEventId is required.")
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "expectedRevision is required.")
        val key = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 }
            ?: throw workflowException(
                WorkflowErrorCodes.INVALID_REQUEST,
                "Idempotency-Key is required and must not exceed 128 characters.",
            )
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        return respond(
            service.continueAgent(
                caller.scope, caller.namespaceId, workflowId, stepId, pauseEventId, expectedRevision,
                request["message"] as? String, caller.actorId, key,
            ),
        )
    }

    @PostMapping(path = ["/{workflowId}/correction-decisions"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Decide an exhausted correction budget.")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(
        required = true,
        content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = CorrectionDecisionRequestDto::class))],
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Decision recorded or idempotent replay."),
        ApiResponse(
            responseCode = "400",
            description = "INVALID_REQUEST",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "INTERACTION_NOT_FOUND",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "REVISION_CONFLICT, IDEMPOTENCY_KEY_COLLISION, INTERACTION_STALE, ACTION_NOT_ALLOWED or WORKFLOW_SEALED",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
    )
    fun decideCorrection(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(required = true)
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        if (request.keys.any { it !in setOf("namespaceId", "interactionId", "expectedRevision", "decision", "guidance") }) {
            throw workflowException(
                WorkflowErrorCodes.INVALID_REQUEST,
                "Only namespaceId, interactionId, expectedRevision, decision and guidance are accepted.",
            )
        }
        if (request.containsKey("guidance") && request["guidance"] != null && request["guidance"] !is String) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "guidance must be a string.")
        }
        val interactionId = (request["interactionId"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "interactionId is required.")
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "expectedRevision is required.")
        val decision = request["decision"] as? String
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "decision is required.")
        val key = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Idempotency-Key is required and must not exceed 128 characters.")
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        return respond(
            service.decideCorrection(
                caller.scope,
                caller.namespaceId,
                workflowId,
                interactionId,
                expectedRevision,
                decision,
                request["guidance"] as? String,
                caller.actorId,
                key,
            ),
        )
    }

    // ----- failed-step retry ----------------------------------------------

    @PostMapping(path = ["/{workflowId}/steps/{stepId}/failed-step-retries"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Retry a failed agent or code step as a new execution of the same run.")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(
        required = true,
        content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = FailedStepRetryRequestDto::class))],
    )
    @ApiResponses(
        ApiResponse(responseCode = "201", description = "Retry created: the step is queued for another execution."),
        ApiResponse(responseCode = "200", description = "Idempotent replay of an identical retry (`idempotent: true`)."),
        ApiResponse(
            responseCode = "400",
            description = "INVALID_REQUEST (unknown field, context over 4000 characters, additionalContext on a code step, missing Idempotency-Key, repository root not resolvable)",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "REVISION_CONFLICT, IDEMPOTENCY_KEY_COLLISION, INTERACTION_STALE (run still active, step not failed, " +
                "stale execution or attempt, no frozen context), ACTION_NOT_ALLOWED (human step, parent Run fragment, " +
                "CONTEXT_TOO_LARGE, exhausted correction budget, business FAIL or red CI routed by fail.return, " +
                "branch preparation or automatic oracle) or WORKFLOW_SEALED (completed or cancelled run)",
            content = [Content(schema = Schema(implementation = ErrorResponse::class))],
        ),
    )
    fun retryFailedStep(
        @PathVariable workflowId: String,
        @PathVariable stepId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(
            required = true,
            description = "Client-chosen key making the command replay-safe (1 to 128 characters).",
        )
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> =
        retryFailedStepRequest(workflowId, stepId, body, idempotencyKey, user) { s, ns, wf, st, rev, ctx, actor, key ->
            service.retryFailedStep(s, ns, wf, st, rev, ctx, actor, key)
        }

    /**
     * Conflicts: `REVISION_CONFLICT`, `IDEMPOTENCY_KEY_COLLISION`, `INTERACTION_STALE`, `ACTION_NOT_ALLOWED`,
     * `WORKFLOW_SEALED`, or `SUB_CASE_RECOVERY_REFUSED` with `details.reason`.
     */
    @PostMapping(path = ["/{workflowId}/steps/{stepId}/sub-case-retries"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Retry a CONTEXT_TOO_LARGE step in a new sub-case.")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(
        required = true,
        content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = FailedStepRetryRequestDto::class))],
    )
    @ApiResponses(
        ApiResponse(responseCode = "201", description = "Sub-case retry created."),
        ApiResponse(responseCode = "200", description = "Idempotent replay of an identical sub-case retry."),
        ApiResponse(responseCode = "400", description = "INVALID_REQUEST", content = [Content(schema = Schema(implementation = ErrorResponse::class))]),
        ApiResponse(responseCode = "409", description = "Refused, see error.code and error.details.reason", content = [Content(schema = Schema(implementation = ErrorResponse::class))]),
    )
    fun retryFailedStepInSubCase(
        @PathVariable workflowId: String,
        @PathVariable stepId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(required = true, description = "Client-chosen key making the command replay-safe (1 to 128 characters).")
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> =
        retryFailedStepRequest(workflowId, stepId, body, idempotencyKey, user) { s, ns, wf, st, rev, ctx, actor, key ->
            service.retryFailedStepInSubCase(s, ns, wf, st, rev, ctx, actor, key)
        }

    private fun retryFailedStepRequest(
        workflowId: String,
        stepId: String,
        body: Map<String, Any?>?,
        idempotencyKey: String?,
        user: AuthenticatedUser,
        retry: (TenantScope, String, String, String, Int, String?, String, String) -> WorkflowHttpResult,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        if (request.keys.any { it !in setOf("namespaceId", "expectedRevision", "additionalContext") }) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Only namespaceId, expectedRevision and additionalContext are accepted.")
        }
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "expectedRevision is required.")
        // additionalContext is optional: absent, null and blank all mean "no extra information".
        val rawContext = request["additionalContext"]
        if (rawContext != null && rawContext !is String) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "additionalContext must be a string.")
        }
        val key = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Idempotency-Key is required and must not exceed 128 characters.")
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        return respond(retry(caller.scope, caller.namespaceId, workflowId, stepId, expectedRevision, rawContext, caller.actorId, key))
    }

    // ----- lifecycle -----------------------------------------------------

    @PostMapping(path = ["/{workflowId}/restore"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Restore a removed workflow projection.")
    @Suppress("UNCHECKED_CAST")
    fun restore(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.restore(caller.scope, caller.namespaceId, workflowId).data as Map<String, Any?>)
    }

    @PostMapping(path = ["/{workflowId}/purge"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Purge a removed workflow projection.")
    fun purgePost(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> = purgeInternal(workflowId, namespaceId, user)

    @DeleteMapping(path = ["/{workflowId}/purge"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Purge a removed workflow projection (DELETE form).")
    fun purgeDelete(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> = purgeInternal(workflowId, namespaceId, user)

    @Suppress("UNCHECKED_CAST")
    private fun purgeInternal(
        workflowId: String,
        namespaceId: String?,
        user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.purge(caller.scope, caller.namespaceId, workflowId).data as Map<String, Any?>)
    }

    // ----- metrics -------------------------------------------------------

    @GetMapping(path = ["/{workflowId}/timing"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Read workflow timing aggregates.")
    fun timing(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.timing(caller.scope, caller.namespaceId, workflowId))
    }

    @GetMapping(path = ["/{workflowId}/retries"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Read workflow retry aggregates.")
    fun retriesMetrics(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.retries(caller.scope, caller.namespaceId, workflowId))
    }

    @GetMapping(path = ["/{workflowId}/metrics"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Per-workflow operational metrics.")
    fun metrics(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @RequestParam(name = "scope", required = false) scope: String?,
        @RequestParam(name = "includeCaseCosts", required = false) includeCaseCosts: Boolean?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        val resolvedScope = scope ?: "self"
        if (resolvedScope !in setOf("self", "descendants")) {
            throw workflowException("INVALID_METRICS_SCOPE", "scope must be self or descendants.")
        }
        return WorkflowDataEnvelope(
            service.metrics(caller.scope, caller.namespaceId, workflowId, resolvedScope, caller.actorId, includeCaseCosts == true),
        )
    }

    // ----- evidence ------------------------------------------------------

    @GetMapping(path = ["/{workflowId}/evidence"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "List workflow evidence.")
    fun listEvidence(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @RequestParam(name = "stepId", required = false) stepId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Any?> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.listEvidence(caller.scope, caller.namespaceId, workflowId, stepId).data)
    }

    @PostMapping(path = ["/{workflowId}/evidence"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Append an audited workflow evidence fact.")
    fun appendEvidence(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        if (request.keys.any { it !in setOf("evidence", "execution") }) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Request body must contain evidence and execution.")
        }
        val execution = requireExecution(request["execution"] as? Map<*, *>)
        val caller = resolveWorkflowCaller(user, execution.namespaceId, workstreamService = workstreamService)
        val evidence = parseEvidence(request["evidence"], workflowId, execution.namespaceId!!)
        return respond(service.appendEvidence(caller.scope, caller.namespaceId, workflowId, evidence))
    }

    // ----- interactions --------------------------------------------------

    @GetMapping(path = ["/{workflowId}/agent-questions"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "List unresolved standard AgentOS questions from durable case history.")
    fun listAgentQuestions(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<List<Map<String, Any?>>> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.listAgentQuestions(caller.scope, caller.namespaceId, workflowId, caller.actorId))
    }

    @GetMapping(path = ["/{workflowId}/human-waits"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "List the human-answer waits (AgentOS queryUser questions and their answers) of a workflow, for timeline observability.")
    @ApiResponse(responseCode = "200", description = "OK")
    @ApiResponse(
        responseCode = "503",
        description = "HUMAN_WAITS_UNAVAILABLE: AgentOS case history could not be read",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    fun listHumanWaits(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<HumanWaitsResponseDto> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        val projection = humanWaitProjectionService
            ?: throw workflowException(WorkflowErrorCodes.HUMAN_WAITS_UNAVAILABLE, "The human-wait projection is unavailable.")
        return WorkflowDataEnvelope(projection.listHumanWaits(caller.scope, caller.namespaceId, workflowId, caller.actorId))
    }

    @PostMapping(path = ["/{workflowId}/agent-questions/{questionEventId}/answer"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Submit an authenticated answer to the active AgentOS question.")
    fun answerAgentQuestion(
        @PathVariable workflowId: String,
        @PathVariable questionEventId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        if (request.keys.any { it !in setOf("namespaceId", "stepId", "answer") }) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Only namespaceId, stepId and answer are accepted.")
        }
        val stepId = (request["stepId"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "stepId is required.")
        val answer = request["answer"] as? String
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "answer is required.")
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        return respond(
            service.submitAgentQuestionAnswer(
                caller.scope,
                caller.namespaceId,
                workflowId,
                stepId,
                questionEventId,
                answer,
                caller.actorId,
            ),
        )
    }

    @GetMapping(path = ["/{workflowId}/interactions"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "List human interactions for a workflow.")
    fun listInteractions(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @RequestParam(name = "state", required = false) state: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Any?> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(
            service.listInteractions(caller.scope, caller.namespaceId, workflowId, openOnly = state != "all").data,
        )
    }

    /**
     * Human answer to a worker step question (Phase 4 ask-step-question).
     *
     * Deliberately a DEDICATED endpoint rather than an overload of
     * `/interactions/{interactionId}/reply`: the approve/reject reply contract
     * resolves a checkpoint through the governed transition policy, whereas a
     * step-question answer supersedes attempt N and registers the resumption
     * attempt N+1 with its bounded resumption context — a distinct, auditable
     * lifecycle. Revision-safe (optimistic lock on `expectedRevision`),
     * audited (`actorId` is the authenticated user) and single-use.
     */
    @PostMapping(path = ["/{workflowId}/agent-step-questions/{interactionId}/answer"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Submit an authenticated human answer to a worker step question (supersedes attempt N, resumes as N+1).")
    fun answerAgentStepQuestion(
        @PathVariable workflowId: String,
        @PathVariable interactionId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        if (request.keys.any { it !in setOf("namespaceId", "expectedRevision", "answer") }) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Only optional legacy namespaceId, expectedRevision and answer are accepted.")
        }
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "expectedRevision is required.")
        val answer = request["answer"] as? String
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "answer is required.")
        val caller = resolveWorkflowCaller(
            user,
            request["namespaceId"] as? String,
            workstreamService = workstreamService,
        )
        val answered = agentStepQuestionService.answer(
            caller.scope,
            caller.namespaceId,
            workflowId,
            interactionId,
            expectedRevision,
            answer,
            caller.actorId,
        )
        return respond(
            WorkflowHttpResult(
                200,
                mapOf(
                    "workflowId" to workflowId,
                    "interactionId" to answered.interactionId,
                    "status" to answered.status,
                    "supersededAttemptId" to answered.supersededAttemptId,
                    "successorAttemptId" to answered.successorAttemptId,
                    "successorAttemptNumber" to answered.successorAttemptNumber,
                    "actorId" to caller.actorId,
                ),
            ),
        )
    }

    @PostMapping(path = ["/{workflowId}/interactions"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Open a human interaction at an exact workflow revision.")
    fun openInteraction(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<WorkflowDataEnvelope<Any?>> {
        val request = requireBody(body)
        val allowed = setOf("namespaceId", "stepId", "expectedRevision", "prompt", "actions", "idempotencyKey")
        val stepId = request["stepId"] as? String
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
        val prompt = request["prompt"] as? String
        val idempotencyKey = request["idempotencyKey"] as? String
        val actions = request["actions"] as? List<*>
        if (request.keys.any { it !in allowed } || stepId == null || expectedRevision == null ||
            prompt == null || prompt.isEmpty() || prompt.length > 2000 ||
            idempotencyKey == null || idempotencyKey.isEmpty() || idempotencyKey.length > 128 ||
            actions == null || actions.size != 2
        ) {
            throw workflowException(WorkflowErrorCodes.INVALID_INTERACTION)
        }
        val normalizedActions = actions.mapNotNull { entry ->
            val action = (entry as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value } ?: return@mapNotNull null
            if (action.keys.any { it !in setOf("id", "label") } ||
                action["id"] !in setOf("approve", "reject") ||
                (action["label"] as? String).isNullOrBlank()
            ) {
                throw workflowException(WorkflowErrorCodes.INVALID_INTERACTION)
            }
            action
        }
        if (normalizedActions.size != 2 || normalizedActions.map { it["id"] }.distinct().size != 2) {
            throw workflowException(WorkflowErrorCodes.INVALID_INTERACTION)
        }
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        return respond(
            service.openInteraction(
                caller.scope,
                caller.namespaceId,
                workflowId,
                stepId,
                expectedRevision,
                prompt,
                normalizedActions,
                idempotencyKey,
            ),
        )
    }

    @PostMapping(path = ["/{workflowId}/interactions/{interactionId}/reply"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Reply to a human interaction atomically.")
    fun replyInteraction(
        @PathVariable workflowId: String,
        @PathVariable interactionId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Any?> {
        val request = requireBody(body)
        val allowed = setOf("namespaceId", "expectedRevision", "actionId", "text")
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
        val actionId = request["actionId"] as? String
        val text = request["text"] as? String
        if (request.keys.any { it !in allowed } || expectedRevision == null || actionId.isNullOrEmpty() ||
            (text != null && text.length > 2000)
        ) {
            throw workflowException(WorkflowErrorCodes.INVALID_REPLY)
        }
        val caller = resolveWorkflowCaller(user, request["namespaceId"] as? String, workstreamService = workstreamService)
        return WorkflowDataEnvelope(
            service.replyInteraction(
                caller.scope,
                caller.namespaceId,
                workflowId,
                interactionId,
                expectedRevision,
                actionId,
                text,
                caller.actorId,
            ).data,
        )
    }

    // ----- governed actions & cost control -------------------------------

    /**
     * Authoritative read of what a governed workflow permits right now: the
     * allowed actions (each with the revision it must be executed at) and the
     * active blockers. Derived purely from persisted state — the client never
     * decides this itself.
     */
    @GetMapping(path = ["/{workflowId}/actions"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Authoritative allowed actions and blockers of a workflow.")
    fun actions(
        @PathVariable workflowId: String,
        @RequestParam(name = "namespaceId", required = false) namespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<WorkflowActionsResponseDto> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.workflowActions(caller.scope, caller.namespaceId, workflowId, canReply = true, actorId = caller.actorId))
    }

    @PostMapping(path = ["/{workflowId}/cost/continue"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Relay a run-cost continuation to AgentOS for the workflow's cases.")
    fun continueCost(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @RequestParam(name = "namespaceId", required = false) queryNamespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> =
        costControl(workflowId, body, queryNamespaceId, user, continueRun = true)

    @PostMapping(path = ["/{workflowId}/cost/stop"], produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Relay a run-cost stop to AgentOS for the workflow's cases.")
    fun stopCost(
        @PathVariable workflowId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @RequestParam(name = "namespaceId", required = false) queryNamespaceId: String?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): WorkflowDataEnvelope<Map<String, Any?>> =
        costControl(workflowId, body, queryNamespaceId, user, continueRun = false)

    /**
     * Shared cost-control pass-through. The namespace is the optional `namespaceId`
     * query parameter, else the body one; the persisted workflow state is
     * authoritative for the target case ids.
     */
    private fun costControl(
        workflowId: String,
        body: Map<String, Any?>?,
        queryNamespaceId: String?,
        user: AuthenticatedUser,
        continueRun: Boolean,
    ): WorkflowDataEnvelope<Map<String, Any?>> {
        val request = body ?: emptyMap()
        val allowed = setOf("expectedThreshold", "caseId", "namespaceId", "expectedRevision")
        if (request.keys.any { it !in allowed }) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Unsupported cost-control request fields.")
        }
        val bodyNamespaceId = (request["namespaceId"] as? String)?.takeIf { it.isNotBlank() }
        val caller = resolveWorkflowCaller(
            user,
            queryNamespaceId?.takeIf { it.isNotBlank() } ?: bodyNamespaceId,
            workstreamService = workstreamService,
        )
        val expectedThreshold = (request["expectedThreshold"] as? Number)?.toDouble()
        val caseId = (request["caseId"] as? String)?.takeIf { it.isNotBlank() }
        val expectedRevision = (request["expectedRevision"] as? Number)?.toInt()
        val result = if (continueRun) {
            service.continueRunCost(
                caller.scope,
                caller.namespaceId,
                workflowId,
                caller.actorId,
                caseId,
                expectedThreshold,
                expectedRevision,
            )
        } else {
            service.stopRunCost(
                caller.scope,
                caller.namespaceId,
                workflowId,
                caller.actorId,
                caseId,
                expectedRevision,
            )
        }
        return WorkflowDataEnvelope(result)
    }

    // ----- helpers -------------------------------------------------------

    private fun requireBody(body: Map<String, Any?>?): Map<String, Any?> =
        body ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST)

    private fun requireExecution(raw: Map<*, *>?): ControllerExecutionInput {
        val execution = raw?.entries?.associate { it.key.toString() to it.value }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_EXECUTION)
        val namespaceId = (execution["namespaceId"] as? String)?.trim()?.lowercase()
        if (!isValidNamespaceId(namespaceId)) {
            throw workflowException(WorkflowErrorCodes.INVALID_NAMESPACE_ID)
        }
        val runtimeId = execution["runtimeId"] as? String
        val kind = execution["kind"] as? String
        val agentId = execution["agentId"] as? String
        if (runtimeId.isNullOrBlank() || agentId.isNullOrBlank() || kind == null ||
            kind !in setOf("agentos", "coday-express")
        ) {
            throw workflowException(WorkflowErrorCodes.INVALID_EXECUTION)
        }
        return ControllerExecutionInput(
            runtimeId = runtimeId,
            kind = kind,
            agentId = agentId,
            caseId = execution["caseId"] as? String,
            actorId = execution["actorId"] as? String,
            threadId = execution["threadId"] as? String,
            namespaceId = namespaceId,
        )
    }

    private fun executionFrom(raw: Map<*, *>?, namespaceId: String): WorkflowExecution {
        val execution = raw?.entries?.associate { it.key.toString() to it.value } ?: emptyMap()
        return WorkflowExecution(
            kind = execution["kind"] as? String ?: "factory-control-plane",
            runtimeId = execution["runtimeId"] as? String ?: "factory-dashboard",
            agentId = execution["agentId"] as? String,
            actorId = execution["actorId"] as? String,
            caseId = execution["caseId"] as? String,
            threadId = execution["threadId"] as? String,
            namespaceId = namespaceId,
        )
    }

    /** Public keys are isolated from internal writers. A pre-prefix public key is not matched on its first replay. */
    private fun parseEvidence(raw: Any?, workflowId: String, namespaceId: String): WorkflowEvidenceItem {
        val evidence = (raw as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_EVIDENCE)
        val allowed = setOf("workflowId", "stepId", "kind", "outcome", "facts", "idempotencyKey")
        if (evidence.keys.any { it !in allowed } || evidence["workflowId"] != workflowId) {
            throw workflowException(WorkflowErrorCodes.INVALID_EVIDENCE)
        }
        val kind = evidence["kind"] as? String
        if (kind.isNullOrBlank()) throw workflowException(WorkflowErrorCodes.INVALID_EVIDENCE)
        if (kind in setOf(
                "oracle-result", "human-decision", "branch-preparation", NeedsResearchRouter.SUB_CASE_RETRY_EVIDENCE_KIND,
                NeedsResearchRouter.FAILED_STEP_RETRY_EVIDENCE_KIND, CapabilityExecutionService.WORKTREE_OCCUPANCY_EVIDENCE_KIND,
            )
        ) {
            throw workflowException(
                WorkflowErrorCodes.FACTORY_ONLY_EVIDENCE,
                "$kind evidence is produced only by a trusted Factory control-plane route.",
            )
        }
        val stepId = evidence["stepId"] as? String
        val outcome = evidence["outcome"] as? String
        return WorkflowEvidenceItem(
            evidenceId = UUID.randomUUID().toString(),
            namespaceId = namespaceId,
            workflowId = workflowId,
            stepId = stepId,
            kind = kind,
            outcome = outcome,
            source = mapOf("kind" to "factory-control-plane", "runtimeId" to "factory-dashboard"),
            facts = (evidence["facts"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value } ?: emptyMap(),
            idempotencyKey = (evidence["idempotencyKey"] as? String)?.let { "public:$it" },
            createdAt = null,
        )
    }

    private fun isFactoryCockpitExecution(execution: ControllerExecutionInput): Boolean =
        execution.runtimeId == "factory-dashboard" && execution.agentId == "factory-agent"

    private fun respond(result: WorkflowHttpResult): ResponseEntity<WorkflowDataEnvelope<Any?>> =
        ResponseEntity.status(result.status).body(WorkflowDataEnvelope(result.data))

    private companion object {
        const val CONTROLLER_REQUEST_MAX = 4000
        const val CONTROLLER_REQUEST_SOURCE = "factory-cockpit"
    }
}
