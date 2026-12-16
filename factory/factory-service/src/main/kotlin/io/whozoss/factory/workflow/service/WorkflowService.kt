package io.whozoss.factory.workflow.service

import io.whozoss.factory.workflow.domain.runOwner
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.CaseEventView
import io.whozoss.factory.adapter.agentos.TurnToken
import io.whozoss.factory.adapter.agentos.VerdictDeriver
import io.whozoss.factory.adapter.agentos.entryAgentStepName
import io.whozoss.factory.adapter.agentos.shortStepName
import io.whozoss.factory.adapter.agentos.isThreadInterruption
import io.whozoss.factory.agentattempt.domain.toCheckedJsonObject
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AttemptContextEnvelope
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.agentattempt.service.BridgeCancellationService
import io.whozoss.factory.capability.CapabilityExecutionService
import io.whozoss.factory.agentattempt.service.AgentStepResultService
import io.whozoss.factory.agentattempt.persistence.IdempotencyRepository
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.factory.agentattempt.domain.AgentStepResultObservedIdentity
import io.whozoss.factory.agentattempt.domain.ResultAttemptNotRefreshableException
import io.whozoss.factory.persistence.OrganizationScope
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.AgentStepResultStatus
import io.whozoss.factory.agentattempt.domain.IdempotencyKeyCollisionException
import io.whozoss.factory.capability.NeedsResearchRouter
import io.whozoss.factory.capability.CapabilityOutcome
import io.whozoss.factory.capability.FailedAttemptSummary
import io.whozoss.factory.workflow.domain.ProjectionValidation
import io.whozoss.factory.workflow.domain.WorkflowException
import io.whozoss.factory.workflow.domain.WorkflowStepContract
import io.whozoss.factory.workflow.domain.WorkflowDecision
import io.whozoss.factory.environment.domain.WorkEnvironmentState
import io.whozoss.factory.capability.PREPARE_WORK_BRANCH
import io.whozoss.factory.environment.persistence.WorkEnvironmentRepository
import io.whozoss.factory.worktree.WorktreeExecutionOccupancyService
import io.whozoss.factory.persistence.Neo4jTransientRetry
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.proxy.AgentOsUnavailableException
import io.whozoss.factory.proxy.CumulativeUsageDto
import io.whozoss.factory.proxy.CumulativeUsageRead
import io.whozoss.factory.proxy.UsageTrackingUnavailableException
import io.whozoss.factory.sdk.spi.FactoryWorkflowExecutionPolicy
import io.whozoss.factory.workflow.domain.LegacyStepContract
import io.whozoss.factory.workflow.domain.AllowedActionDto
import io.whozoss.factory.workflow.domain.CanonicalHash
import io.whozoss.factory.workflow.domain.CheckpointComment
import io.whozoss.factory.workflow.domain.BlockerDecisionDto
import io.whozoss.factory.workflow.domain.ControllerExecutionInput
import io.whozoss.factory.workflow.domain.HumanInteractionEventRecord
import io.whozoss.factory.workflow.domain.HumanInteractionRecord
import io.whozoss.factory.workflow.domain.ResponsibilityKind
import io.whozoss.factory.workflow.domain.TransitionDecision
import io.whozoss.factory.workflow.domain.TransitionRequestValidation
import io.whozoss.factory.workflow.domain.WorkflowActionTypes
import io.whozoss.factory.workflow.domain.WorkflowActionsResponseDto
import io.whozoss.factory.workflow.domain.WorkflowBlockerCodes
import io.whozoss.factory.workflow.domain.WorkflowBlockerDto
import io.whozoss.factory.workflow.domain.WorkflowCodeTransitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionInput
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionStatuses
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.WorkflowExecution
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowLaunchInputs
import io.whozoss.factory.workflow.domain.WorkflowPolicyDefinition
import io.whozoss.factory.workflow.domain.WorkflowPolicyEvidence
import io.whozoss.factory.workflow.domain.WorkflowProjectionRecord
import io.whozoss.factory.workflow.domain.WorkflowProjectionValidator
import io.whozoss.factory.workflow.domain.WorkflowSnapshot
import io.whozoss.factory.workflow.domain.WorkflowStartCommand
import io.whozoss.factory.workflow.domain.WorkflowStatuses
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import io.whozoss.factory.workflow.domain.WorkflowStepResponsibility
import io.whozoss.factory.workflow.domain.WorkflowStepStateRecord
import io.whozoss.factory.workflow.domain.WorkflowTransitionPolicy
import io.whozoss.factory.workflow.domain.WorkflowTransitionRequest
import io.whozoss.factory.workflow.domain.createWorkflowInstance
import io.whozoss.factory.workflow.domain.executionPolicyOf
import io.whozoss.factory.workflow.domain.nowIso
import io.whozoss.factory.workflow.domain.runOwnerUnknown
import io.whozoss.factory.workflow.domain.workflowException
import io.whozoss.factory.workflow.persistence.EvidenceAppendResult
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.ProjectionPublishResult
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.sse.WorkflowProjectionEvents
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import io.whozoss.factory.workflow.web.UsageSummaryDto
import io.whozoss.factory.workflow.web.UsageFiguresDto
import io.whozoss.factory.workflow.web.WorkflowUsageDto
import io.whozoss.factory.workflow.web.WorkflowStateDto
import mu.KotlinLogging
import org.pf4j.PluginManager
import org.pf4j.PluginState
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClientException
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/** An HTTP-shaped service result: status + payload. */
data class WorkflowHttpResult(val status: Int, val data: Any?)

object RetryChannels {
    const val COCKPIT = "cockpit"
    const val WORKSTREAM = "factory-workstream"
}

/**
 * Application service of the Workflow aggregate (A6).
 *
 * Orchestrates the ports ([WorkflowRepository], [WorkflowEvidenceRepository],
 * [HumanInteractionRepository]) and the pure domain policies
 * ([WorkflowTransitionPolicy], [WorkflowDefinitionValidator],
 * [WorkflowProjectionValidator]). After every durably successful change it
 * publishes a best-effort SSE invalidation hint through [WorkflowSseHub].
 *
 * The interaction -> evidence -> transition path is a single
 * `@Transactional` method, so a failure at any step rolls the whole reply back.
 */
@Service
class WorkflowService(
    private val repository: WorkflowRepository,
    private val evidenceRepository: WorkflowEvidenceRepository,
    private val interactionRepository: HumanInteractionRepository,
    private val sseHub: WorkflowSseHub,
    /**
     * Optional DAG sequencer. When present, closing a `checkpoint` interaction
     * automatically resumes the session instead of requiring a manual
     * `POST /continue`.
     */
    private val sessionRunService: SessionRunService? = null,
    /**
     * Optional AgentOS proxy used to resolve the namespace repo root for the
     * automatic resumption (mirrors
     * [io.whozoss.factory.agentattempt.service.OutboxDrainWorker]).
     */
    private val agentOsProxyClient: AgentOsProxyClient? = null,
    /**
     * Optional transaction manager used to bracket the atomic reply writes in one
     * short, isolated transaction that commits BEFORE the session resumption
     * starts. Injected in production; pure unit tests may omit it.
     */
    private val transactionManager: PlatformTransactionManager? = null,
    private val durableAgentAttemptService: DurableAgentAttemptService? = null,
    private val agentOsExecutionAdapter: AgentOsExecutionAdapter? = null,
    /** Result capability rotation used only for standard AgentOS queryUser resume. */
    private val agentStepResultService: AgentStepResultService? = null,
    /** Durable runner submission used by start_workflow; absent only in narrow unit tests. */
    private val sessionRunSubmissionService: SessionRunSubmissionService? = null,
    /**
     * PF4J plugin manager used to resolve the execution plugin declared by a
     * definition (`execution.plugin`) before any external effect. Optional so a
     * narrow unit test can omit it; a definition that declares an execution
     * plugin is refused when the manager is unavailable.
     */
    private val pluginManager: PluginManager? = null,
    private val needsResearchRouter: NeedsResearchRouter? = null,
    private val idempotencyRepository: IdempotencyRepository? = null,
    private val objectMapper: ObjectMapper? = null,
    private val workEnvironmentRepository: WorkEnvironmentRepository? = null,
    private val outcomeTransitionService: OutcomeTransitionService? = null,
    private val worktreeExecutionOccupancyService: WorktreeExecutionOccupancyService? = null,
    /** Read-only view of the run continuation, used to tell a queued decision from one whose resume died. */
    private val outboxDrainService: io.whozoss.factory.agentattempt.service.OutboxDrainService? = null,
) {

    private val logger = KotlinLogging.logger {}

    /**
     * Short, isolated transaction boundary for the human reply. `REQUIRES_NEW`
     * guarantees the reply commits durably before [resumeCheckpointSession] runs, so
     * a failing resumption can never roll the human decision back.
     */
    private val replyTransaction: TransactionTemplate? = transactionManager?.let { manager ->
        TransactionTemplate(manager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }
    }

    /**
     * Replays a short write unit in a fresh transaction when Neo4j reports a transient error (lock contention,
     * deadlock). Only for units that are safe to replay and own their transaction; inline when no transaction
     * manager is configured (narrow unit tests).
     */
    private val transientRetry: Neo4jTransientRetry? = transactionManager?.let { Neo4jTransientRetry(it) }

    private fun <T> retryingTransient(block: () -> T): T = transientRetry?.inTransaction(block) ?: block()

    /** Runs [block] in a fresh short transaction, or inline when none is configured. */
    private fun <T : Any> inReplyTransaction(block: () -> T): T {
        val template = replyTransaction ?: return block()
        return template.execute { block() }!!
    }

    /** Durable outcome of the transactional part of a human reply. */
    private data class HumanReplyOutcome(val interaction: HumanInteractionRecord, val result: WorkflowHttpResult)

    // ------------------------------------------------------------------
    // Definitions
    // ------------------------------------------------------------------

    @Transactional
    fun registerDefinition(scope: TenantScope, record: WorkflowDefinitionRecord) {
        repository.saveDefinition(scope, record)
    }

    /**
     * Archives a definition idempotently; returns false if absent and refuses active pins.
     * Not `@Transactional`: the transient retry owns the transaction so a lost lock race is replayed, not a 500.
     */
    fun archiveDefinition(scope: TenantScope, workflowType: String, version: String): Boolean =
        retryingTransient { repository.archiveDefinition(scope, workflowType, version) }

    @Transactional(readOnly = true)
    fun listDefinitions(scope: TenantScope, includeDeprecated: Boolean = false): Map<String, Any?> =
        mapOf("items" to visibleDefinitions(repository.listDefinitions(scope), includeDeprecated).map { it.toDefinitionJson() })

    @Transactional(readOnly = true)
    fun getDefinition(scope: TenantScope, workflowType: String, version: String): Map<String, Any?>? =
        repository.findDefinition(scope, workflowType, version)?.toDefinitionJson()

    @Transactional
    fun registerDefinition(scope: OrganizationScope, record: WorkflowDefinitionRecord) {
        repository.saveDefinition(scope, record)
    }

    /**
     * Archives a definition idempotently; returns false if absent and refuses active pins.
     * Not `@Transactional`: the transient retry owns the transaction so a lost lock race is replayed, not a 500.
     */
    fun archiveDefinition(scope: OrganizationScope, workflowType: String, version: String): Boolean =
        retryingTransient { repository.archiveDefinition(scope, workflowType, version) }

    @Transactional(readOnly = true)
    fun listDefinitions(scope: OrganizationScope, includeDeprecated: Boolean = false): Map<String, Any?> =
        mapOf("items" to visibleDefinitions(repository.listDefinitions(scope), includeDeprecated).map { it.toDefinitionJson() })

    @Transactional(readOnly = true)
    fun getDefinition(scope: OrganizationScope, workflowType: String, version: String): Map<String, Any?>? =
        repository.findDefinition(scope, workflowType, version)?.toDefinitionJson()

    private fun visibleDefinitions(records: List<WorkflowDefinitionRecord>, includeDeprecated: Boolean): List<WorkflowDefinitionRecord> =
        if (includeDeprecated) records else records.filter { it.status == WorkflowDefinitionStatuses.ACTIVE }

    // ------------------------------------------------------------------
    // Projections (declarative store + governed instances)
    // ------------------------------------------------------------------

    /**
     * Lists workflow projections of the caller's tenant scope.
     *
     * [namespaceId] is an OPTIONAL filter: when it is `null`/blank every
     * namespace of the scope is listed; when it is supplied only that namespace
     * is returned. The tenant isolation always comes from [scope] — never from
     * the namespace filter.
     *
     * [workflowType] and [limit] are OPTIONAL read-only filters (Phase 6
     * Workstream Agent reads) applied over the already-projected snapshots:
     * the type filter keeps only items whose projected `projection.workflowType`
     * matches, and [limit] is coerced into `[1, MAX_LIST_LIMIT]`, reporting
     * `truncated` when items were dropped. Both are `null`-neutral: when they
     * are absent every snapshot is returned in the repository order.
     */
    @Transactional(readOnly = true)
    fun listProjections(
        scope: TenantScope,
        namespaceId: String?,
        state: String,
        workflowType: String? = null,
        limit: Int? = null,
    ): Map<String, Any?> {
        if (state !in setOf("active", "removed")) {
            throw workflowException(WorkflowErrorCodes.UNSUPPORTED_STATE, "state must be active or removed.")
        }
        val resolvedNamespace = namespaceId?.takeIf { it.isNotBlank() }
        var items = repository.listProjections(scope, resolvedNamespace, state).map { publicSnapshot(it) }
        val typeFilter = workflowType?.takeIf { it.isNotBlank() }
        if (typeFilter != null) {
            items = items.filter { (it["projection"] as? Map<*, *>)?.get("workflowType") == typeFilter }
        }
        val boundedLimit = limit?.coerceIn(1, MAX_LIST_LIMIT)
        val capped = boundedLimit?.let { items.take(it) } ?: items
        return mapOf(
            "namespaceId" to (resolvedNamespace ?: ""),
            "state" to state,
            "items" to capped,
            "truncated" to (capped.size < items.size),
        )
    }

    @Transactional(readOnly = true)
    fun getProjection(scope: TenantScope, namespaceId: String, workflowId: String): Map<String, Any?> {
        val projection = repository.findProjection(scope, namespaceId, workflowId)
        if (projection != null) {
            return when (projection.lifecycleState) {
                "active" -> mapOf("namespaceId" to namespaceId, "state" to "existing") + publicSnapshot(projection)
                "removed" -> mapOf("namespaceId" to namespaceId, "workflowId" to workflowId, "state" to "removed")
                else -> mapOf("namespaceId" to namespaceId, "workflowId" to workflowId, "state" to "purged")
            }
        }
        val instance = repository.findInstance(scope, namespaceId, workflowId)
        return if (instance != null && instance.status == "active") {
            mapOf("namespaceId" to namespaceId, "state" to "existing") + publicInstanceSnapshot(instance)
        } else {
            mapOf("namespaceId" to namespaceId, "workflowId" to workflowId, "state" to "absent")
        }
    }

    private fun publicSnapshot(record: WorkflowProjectionRecord): Map<String, Any?> = buildMap {
        put("workflowId", record.workflowId)
        // Namespace attribution of the row: required by the cockpit to route a
        // scope-wide list item to its namespace-scoped detail/timeline view.
        put("namespaceId", record.namespaceId)
        put("revision", record.revision)
        put("projectionHash", record.projectionHash)
        // Audit timestamp: when the projection was first written to Neo4j.
        // Preserved across all subsequent updates; absent for declarative
        // (non-governed) projections loaded via publicInstanceSnapshot.
        if (record.createdAt != null) put("createdAt", record.createdAt.toString())
        if (record.governanceMode != null) {
            put("governanceMode", record.governanceMode)
            put("definitionVersion", record.definitionVersion)
            put("definitionHash", record.definitionHash)
            put("relations", record.relations ?: mapOf("rootWorkflowId" to record.workflowId))
            put("instance", record.instance)
        } else {
            put("relations", mapOf("rootWorkflowId" to record.workflowId))
        }
        val controllerRequest = (record.instance?.get("controllerRequest") as? Map<*, *>)
            ?.entries
            ?.associate { it.key.toString() to it.value }
            ?: (record.projection["controllerRequest"] as? Map<*, *>)
                ?.entries
                ?.associate { it.key.toString() to it.value }
        if (controllerRequest != null) put("controllerRequest", controllerRequest)
        val activeController = (record.instance?.get("controllerExecution") as? Map<*, *>)
            ?.entries
            ?.associate { it.key.toString() to it.value }
        if (activeController != null) put("controllerExecution", activeController)
        else if (record.controllerExecution != null) put("controllerExecution", record.controllerExecution)
        put("projection", record.displayTitle?.let { record.projection + ("title" to it) } ?: record.projection)
    }

    private fun publicInstanceSnapshot(record: WorkflowInstanceRecord): Map<String, Any?> = buildMap {
        put("workflowId", record.workflowId)
        put("namespaceId", record.namespaceId)
        put("revision", record.revision)
        put("projectionHash", CanonicalHash.workflowProjectionHash(record.projection))
        put("governanceMode", record.instance["governanceMode"])
        put("definitionVersion", record.instance["definitionVersion"])
        put("definitionHash", record.instance["definitionHash"])
        put("relations", record.instance["relations"] ?: mapOf("rootWorkflowId" to record.workflowId))
        put("instance", record.instance)
        val controllerRequest = (record.instance["controllerRequest"] as? Map<*, *>)
            ?.entries
            ?.associate { it.key.toString() to it.value }
        if (controllerRequest != null) put("controllerRequest", controllerRequest)
        val activeController = (record.instance["controllerExecution"] as? Map<*, *>)
            ?.entries
            ?.associate { it.key.toString() to it.value }
        if (activeController != null) put("controllerExecution", activeController)
        put("projection", record.projection)
    }

    /**
     * Declarative publication (`PUT /workflows/{id}/projection`). `expectedRevision`
     * is the optional optimistic-locking command precondition: `0` creates,
     * `N >= 1` compare-and-swaps, `null` is unconditional.
     */
    @Transactional
    fun publishProjection(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        projection: Any?,
        expectedRevision: Int?,
        controllerExecution: Map<String, Any?>?,
    ): WorkflowHttpResult {
        val validation = WorkflowProjectionValidator.validate(projection, workflowId)
        if (validation is ProjectionValidation.Invalid) {
            throw workflowException(validation.error.code, "Workflow projection is invalid.", validation.error.details)
        }
        val normalized = (validation as ProjectionValidation.Valid).normalized
        val hash = CanonicalHash.workflowProjectionHash(normalized)
        val record = WorkflowProjectionRecord(
            namespaceId = namespaceId,
            workflowId = workflowId,
            schemaVersion = normalized["schemaVersion"] as String,
            revision = 0,
            projectionHash = hash,
            status = normalized["status"] as String,
            projection = normalized,
            instance = null,
            governanceMode = null,
            definitionVersion = null,
            definitionHash = null,
            relations = null,
            controllerExecution = controllerExecution,
            lifecycleState = "active",
        )
        return when (val result = repository.publishProjection(scope, record, expectedRevision)) {
            is ProjectionPublishResult.Changed -> {
                sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to result.record.revision))
                WorkflowHttpResult(
                    201.takeIf { result.record.revision == 1 } ?: 200,
                    mapOf("namespaceId" to namespaceId, "changed" to true) + publicSnapshot(result.record),
                )
            }
            is ProjectionPublishResult.Idempotent -> WorkflowHttpResult(
                200,
                mapOf("namespaceId" to namespaceId, "changed" to false) + publicSnapshot(result.record),
            )
            is ProjectionPublishResult.Conflict -> throw workflowException(
                result.code,
                if (result.code == WorkflowErrorCodes.REVISION_CONFLICT) "The expected revision is stale." else result.code,
            )
        }
    }

    // ------------------------------------------------------------------
    // Start
    // ------------------------------------------------------------------

    fun start(
        scope: TenantScope,
        namespaceId: String,
        command: WorkflowStartCommand,
        controllerExecution: ControllerExecutionInput,
        repoRoot: String? = null,
        /**
         * The AUTHENTICATED identity creating the run, recorded once as the run owner. It must come from the HTTP
         * boundary (`AuthenticatedUser`), never from a request body, nor from [controllerExecution]'s `actorId`
         * (a legacy `/start` caller supplies that one). A replay of an existing run never changes its owner.
         */
        ownerExternalUserId: String? = null,
    ): WorkflowHttpResult {
        // Resolve an existing run from its pinned identity, never from the registry's current candidates.
        val existing = repository.findInstance(scope, namespaceId, command.workflowId)
        val selectedVersion = command.definitionVersion
        val selectedHash = command.definitionHash
        if ((selectedVersion == null) != (selectedHash == null) ||
            (selectedVersion != null && (selectedVersion.isBlank() || selectedVersion.length > 128 ||
                selectedHash == null || !Regex("[0-9a-f]{64}").matches(selectedHash)))
        ) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "definitionVersion and a canonical definitionHash are required together.")
        }
        val pinnedVersion = existing?.instance?.get("definitionVersion") as? String
        val definitionRecord = when {
            selectedVersion != null -> repository.findDefinition(scope, command.workflowType, selectedVersion)
                ?: throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_NOT_FOUND)
            pinnedVersion != null -> repository.findDefinition(scope, command.workflowType, pinnedVersion)
                ?: throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_NOT_FOUND)
            else -> resolveUniqueDefinition(scope, command.workflowType)
        }
        // An archived definition cannot start a NEW run. An existing run replays its pinned identity untouched.
        if (existing == null && definitionRecord.status == WorkflowDefinitionStatuses.DEPRECATED) {
            throw workflowException(
                WorkflowErrorCodes.WORKFLOW_DEFINITION_DEPRECATED,
                "The workflow definition '${definitionRecord.workflowType}@${definitionRecord.version}' is archived and cannot be used for a new run.",
            )
        }
        if (selectedHash != null && definitionRecord.definitionHash != selectedHash) {
            throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_MISMATCH, "The selected definition changed. Reload and select it again.")
        }
        if (existing != null && (definitionRecord.version != pinnedVersion ||
                definitionRecord.definitionHash != existing.instance["definitionHash"])) {
            throw workflowException(WorkflowErrorCodes.WORKFLOW_IDENTITY_CONFLICT, "An existing run cannot change its pinned definition.")
        }
        // Create-run parameters are validated against the PINNED definition (new and replayed runs alike: the pin is
        // the same, so is the verdict). The normalized values replace the raw ones; `ticket` travels as `command.ticket`.
        val validatedCommand = command.launchInputs?.let { raw ->
            val declared = WorkflowLaunchInputs.declaredInputs(definitionRecord.definition)
            command.copy(launchInputs = WorkflowLaunchInputs.validate(declared, raw) - WorkflowLaunchInputs.TICKET)
        } ?: command
        // Resolve the declared execution plugin BEFORE any persistence or external
        // effect: an absent/unknown plugin must refuse the start explicitly.
        val executionPolicy = definitionRecord.executionPolicy ?: executionPolicyOf(definitionRecord.definition)
        executionPolicy?.let { resolveAndValidateExecutionPlugin(it.plugin) }
        val definitionInput = WorkflowDefinitionInput(
            workflowType = definitionRecord.workflowType,
            version = definitionRecord.version,
            definitionHash = definitionRecord.definitionHash,
            steps = definitionRecord.toPolicyDefinition().steps,
            executionPolicy = executionPolicy,
        )
        // A run launched with nothing to name it (blank title) is named after its entry step, once the pinned
        // definition is known, else after its type. Replays resolve the same pinned definition: same title, same hash.
        val effectiveCommand = if (validatedCommand.title.isBlank()) {
            validatedCommand.copy(
                title = entryAgentStepName(definitionInput.steps)?.let(::shortStepName)?.takeIf { it.isNotBlank() }
                    ?: readableFallbackTitle(definitionRecord.workflowType),
            )
        } else {
            validatedCommand
        }
        if (existing != null) {
            if (existing.status != "active") throw workflowException(WorkflowErrorCodes.WORKFLOW_REMOVED)
            // Historical instances have no explicit-title marker in their stored hash.
            val replayCommand = if (!existing.instance.containsKey("caseTitleExplicit")) {
                effectiveCommand.copy(caseTitleExplicit = null)
            } else {
                effectiveCommand
            }
            val hash = CanonicalHash.workflowStartCommandHash(replayCommand, definitionInput)
            if (existing.creationCommandHash != hash) {
                throw workflowException(WorkflowErrorCodes.WORKFLOW_IDENTITY_CONFLICT)
            }
            val submission = submitCreatedWorkflow(scope, namespaceId, effectiveCommand, repoRoot, existing.ownerExternalUserId)
            return WorkflowHttpResult(
                200,
                mapOf(
                    "namespaceId" to namespaceId,
                    "created" to false,
                    "queued" to submission.queued,
                    "idempotent" to true,
                    "submissionId" to submission.submissionId,
                    "submissionStatus" to submission.status,
                ) + publicInstanceSnapshot(existing),
            )
        }
        val created = createWorkflowInstance(effectiveCommand, definitionInput, controllerExecution)
        val record = WorkflowInstanceRecord(
            namespaceId = namespaceId,
            workflowId = command.workflowId,
            revision = 1,
            status = "active",
            creationCommandHash = created.creationCommandHash,
            instance = created.instance,
            projection = created.projection,
            ownerExternalUserId = ownerExternalUserId?.takeIf { it.isNotBlank() },
        )
        // Each write below is its own short transaction and is idempotent (existing instance, revision-0
        // projection, stable submission id), so a transient lock error replays it instead of failing the start.
        retryingTransient { repository.insertInstance(scope, record) }
        retryingTransient {
            publishProjectionRow(scope, namespaceId, command.workflowId, created.projection, command.workflowType, definitionRecord, controllerExecution)
        }
        val submission = retryingTransient {
            submitCreatedWorkflow(scope, namespaceId, effectiveCommand, repoRoot, record.ownerExternalUserId)
        }
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to command.workflowId, "namespaceId" to namespaceId, "revision" to 1))
        return WorkflowHttpResult(
            201,
            mapOf(
                "namespaceId" to namespaceId,
                "created" to true,
                "queued" to submission.queued,
                "idempotent" to submission.idempotent,
                "submissionId" to submission.submissionId,
                "submissionStatus" to submission.status,
            ) + publicInstanceSnapshot(record),
        )
    }

    /** Last-resort run title when nothing names the run and its definition has no entry step name. */
    private fun readableFallbackTitle(workflowType: String): String =
        workflowType.replace('-', ' ').replace('_', ' ').trim()
            .ifBlank { "workflow run" }
            .replaceFirstChar { it.uppercase() }

    private fun submitCreatedWorkflow(
        scope: TenantScope,
        namespaceId: String,
        command: WorkflowStartCommand,
        repoRoot: String?,
        ownerExternalUserId: String?,
    ): SessionRunSubmissionService.SubmissionResult {
        val submitter = sessionRunSubmissionService
            ?: throw workflowException(
                WorkflowErrorCodes.INVALID_REQUEST,
                "The durable workflow runner is unavailable; execution was not queued.",
            )
        val resolvedRoot = repoRoot?.takeIf { it.isNotBlank() }
            ?: agentOsProxyClient
                ?.let { client -> runCatching { client.resolveRepoRoot(namespaceId, ownerExternalUserId) }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
            ?: Path.of(".").toAbsolutePath().normalize().toString()
        return submitter.submit(scope, namespaceId, command.workflowId, resolvedRoot, "start", command.ticket)
    }

    @Suppress("UNCHECKED_CAST")
    private fun publishProjectionRow(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        projection: Map<String, Any?>,
        workflowType: String,
        definitionRecord: WorkflowDefinitionRecord,
        controllerExecution: ControllerExecutionInput,
    ) {
        val instanceRecord = repository.findInstance(scope, namespaceId, workflowId)
        val record = WorkflowProjectionRecord(
            namespaceId = namespaceId,
            workflowId = workflowId,
            schemaVersion = (projection["schemaVersion"] as? String) ?: "2",
            revision = 0,
            projectionHash = CanonicalHash.workflowProjectionHash(projection),
            status = (projection["status"] as? String) ?: "ready",
            projection = projection,
            instance = instanceRecord?.instance,
            governanceMode = "governed",
            definitionVersion = definitionRecord.version,
            definitionHash = definitionRecord.definitionHash,
            relations = (instanceRecord?.instance?.get("relations") as? Map<String, Any?>) ?: mapOf("rootWorkflowId" to workflowId),
            controllerExecution = controllerExecution.toJson(),
            lifecycleState = "active",
        )
        try {
            repository.publishProjection(scope, record, 0)
        } catch (_: WorkflowException) {
            // A projection already exists for this workflow (e.g. replayed start); keep it.
        }
    }

    /**
     * Resolves the only ACTIVE definition of [workflowType]. Archived versions are ignored, so archiving the old
     * version makes the type resolvable again. When only archived versions remain, the archived error is raised.
     */
    private fun resolveUniqueDefinition(scope: TenantScope, workflowType: String): WorkflowDefinitionRecord {
        val matches = repository.listDefinitions(scope).filter { it.workflowType == workflowType }
        if (matches.isEmpty()) throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_NOT_FOUND)
        val active = matches.filter { it.status == WorkflowDefinitionStatuses.ACTIVE }
        if (active.isEmpty()) {
            throw workflowException(
                WorkflowErrorCodes.WORKFLOW_DEFINITION_DEPRECATED,
                "Every version of '$workflowType' is archived and cannot be used for a new run.",
            )
        }
        if (active.size > 1) throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_AMBIGUOUS)
        return active.first()
    }

    /**
     * Ensures the execution plugin declared by a definition is present before any
     * external effect of a start command.
     *
     * The declared id is matched against the logical ids exposed by the
     * [FactoryWorkflowExecutionPolicy] extensions first (a plugin packaged as
     * `factory-forge-plugin` may declare `forge`), then against the literal PF4J
     * plugin id. A missing/unknown/disabled plugin is refused with an explicit
     * [WorkflowErrorCodes.WORKFLOW_EXECUTION_PLUGIN_NOT_FOUND] before anything is
     * persisted or submitted.
     */
    private fun resolveAndValidateExecutionPlugin(pluginId: String) {
        val manager = pluginManager
        val extensions = if (manager == null) {
            emptyList()
        } else {
            runCatching { manager.getExtensions(FactoryWorkflowExecutionPolicy::class.java) }.getOrDefault(emptyList())
        }
        if (extensions.any { it.getPluginId() == pluginId }) return

        val wrapper = manager?.let { runCatching { it.getPlugin(pluginId) }.getOrNull() }
        val disabled = wrapper != null && runCatching { wrapper.pluginState == PluginState.DISABLED }.getOrDefault(false)
        if (wrapper == null || disabled) {
            throw workflowException(
                WorkflowErrorCodes.WORKFLOW_EXECUTION_PLUGIN_NOT_FOUND,
                "Execution plugin '$pluginId' was not found or is disabled.",
                mapOf("plugin" to pluginId),
            )
        }
    }

    // ------------------------------------------------------------------
    // Transitions
    // ------------------------------------------------------------------

    @Transactional
    fun transition(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        requestInput: Any?,
        executionInput: WorkflowExecution,
    ): WorkflowHttpResult {
        val validation = WorkflowTransitionPolicy.validateRequest(requestInput, workflowId)
        if (validation is TransitionRequestValidation.Invalid) {
            throw workflowException(validation.code, "Transition request is invalid.")
        }
        val request = (validation as TransitionRequestValidation.Valid).request
        val instance = activeInstance(scope, namespaceId, workflowId)
        assertNotSealed(instance)
        val snapshot = instance.toSnapshot()
        val definition = resolveDefinition(scope, instance)
        val evidence = evidenceRepository.list(scope, namespaceId, workflowId).map { it.toPolicyEvidence() }
        val execution = executionInput.copy(namespaceId = namespaceId)
        val decision = WorkflowTransitionPolicy.evaluateTransition(request, snapshot, definition, evidence, execution)
        if (decision is TransitionDecision.Denied) throw decision.toException()
        val applied = WorkflowTransitionPolicy.applyTransition(snapshot, definition, request)
        if (!repository.updateInstance(scope, namespaceId, workflowId, request.expectedRevision, applied.toInstance(instance))) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        }
        repository.appendTransition(
            scope,
            namespaceId,
            workflowId,
            transitionId = request.requestId,
            request = request,
            fromStepId = snapshot.stepStatus(request.stepId)?.let { request.stepId },
            toStepId = request.stepId,
            payload = mapOf("expectedRevision" to request.expectedRevision, "requestedStatus" to request.requestedStatus),
        )
        syncProjection(scope, namespaceId, workflowId, applied)
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to applied.revision))
        return WorkflowHttpResult(
            200,
            mapOf(
                "workflowId" to workflowId,
                "requestId" to request.requestId,
                "revision" to applied.revision,
                "changed" to true,
                "idempotent" to false,
                "projection" to applied.projection,
            ),
        )
    }

    @Transactional
    fun codeTransition(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        requestInput: Any?,
    ): WorkflowHttpResult {
        val validation = WorkflowTransitionPolicy.validateRequest(requestInput, workflowId)
        if (validation is TransitionRequestValidation.Invalid) {
            throw workflowException(validation.code, "Transition request is invalid.")
        }
        val request = (validation as TransitionRequestValidation.Valid).request
        val instance = activeInstance(scope, namespaceId, workflowId)
        assertNotSealed(instance)
        val snapshot = instance.toSnapshot()
        val definition = resolveDefinition(scope, instance)
        val evidence = evidenceRepository.list(scope, namespaceId, workflowId).map { it.toPolicyEvidence() }
        val execution = WorkflowExecution(
            kind = "factory-oracle",
            runtimeId = "factory-dashboard",
            agentId = "factory-oracle",
            namespaceId = namespaceId,
        )
        val decision = WorkflowTransitionPolicy.evaluateTransition(request, snapshot, definition, evidence, execution)
        if (decision is TransitionDecision.Denied) throw decision.toException()
        val applied = WorkflowTransitionPolicy.applyTransition(snapshot, definition, request)
        if (!repository.updateInstance(scope, namespaceId, workflowId, request.expectedRevision, applied.toInstance(instance))) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        }
        repository.appendCodeTransition(
            scope,
            namespaceId,
            workflowId,
            WorkflowCodeTransitionRecord(
                codeTransitionId = request.requestId,
                stepId = request.stepId,
                outcome = request.requestedStatus,
                exitCode = null,
                payload = mapOf("requestedStatus" to request.requestedStatus),
                createdAt = null,
            ),
        )
        syncProjection(scope, namespaceId, workflowId, applied)
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to applied.revision))
        return WorkflowHttpResult(
            200,
            mapOf(
                "workflowId" to workflowId,
                "revision" to applied.revision,
                "changed" to true,
                "idempotent" to false,
                "projection" to applied.projection,
            ),
        )
    }

    /** Mirrors a governed transition to the published projection in the same transaction. */
    private fun syncProjection(scope: TenantScope, namespaceId: String, workflowId: String, applied: WorkflowSnapshot) {
        val previous = repository.findProjection(scope, namespaceId, workflowId) ?: return
        repository.publishProjection(
            scope,
            previous.copy(
                revision = 0,
                projectionHash = CanonicalHash.workflowProjectionHash(applied.projection),
                status = applied.projection["status"] as? String ?: previous.status,
                projection = applied.projection,
                instance = applied.instance,
            ),
            expectedRevision = null,
        )
    }

    // ------------------------------------------------------------------
    // Evidence
    // ------------------------------------------------------------------

    @Transactional
    fun listEvidence(scope: TenantScope, namespaceId: String, workflowId: String, stepId: String?): WorkflowHttpResult {
        activeInstance(scope, namespaceId, workflowId)
        val items = evidenceRepository.list(scope, namespaceId, workflowId, stepId).map { it.toJson() }
        return WorkflowHttpResult(200, mapOf("namespaceId" to namespaceId, "workflowId" to workflowId, "items" to items))
    }

    @Transactional
    fun appendEvidence(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        item: WorkflowEvidenceItem,
    ): WorkflowHttpResult {
        activeInstance(scope, namespaceId, workflowId)
        return when (val result = evidenceRepository.append(scope, namespaceId, workflowId, item)) {
            is EvidenceAppendResult.Created -> WorkflowHttpResult(
                201,
                mapOf(
                    "namespaceId" to namespaceId,
                    "workflowId" to workflowId,
                    "created" to true,
                    "idempotent" to false,
                    "evidence" to result.item.toJson(),
                ),
            )
            is EvidenceAppendResult.Idempotent -> WorkflowHttpResult(
                200,
                mapOf(
                    "namespaceId" to namespaceId,
                    "workflowId" to workflowId,
                    "created" to false,
                    "idempotent" to true,
                    "evidence" to result.item.toJson(),
                ),
            )
            is EvidenceAppendResult.Collision -> throw workflowException(
                result.code,
                "The idempotency key was already used for different evidence.",
            )
        }
    }

    // ------------------------------------------------------------------
    // AgentOS questions (authoritative durable projection + answers)
    // ------------------------------------------------------------------

    /**
     * Projects unresolved standard AgentOS QuestionEvents for reconnecting
     * Factory clients. Factory stores no duplicate question state: type,
     * options and closure are derived from AgentOS' durable event history.
     */
    fun listAgentQuestions(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        /** The authenticated reader: AgentOS answers the history read with HIS rights. */
        callerExternalUserId: String? = null,
    ): List<Map<String, Any?>> {
        val attemptsService = durableAgentAttemptService
            ?: throw workflowException("AGENT_QUESTIONS_UNAVAILABLE", "The durable AgentOS attempt store is unavailable.")
        val adapter = agentOsExecutionAdapter
            ?: throw workflowException("AGENT_QUESTIONS_UNAVAILABLE", "The AgentOS execution bridge is unavailable.")
        val attempts = attemptsService.findByWorkflow(scope, namespaceId, workflowId)
        return attempts
            .filter { it.status == AgentAttemptStatus.WAITING_HUMAN }
            .flatMap { attempt ->
                val events = adapter.persistedEvents(attempt.caseId, callerExternalUserId)
                val answeredIds = events
                    .filter { it.type == CaseEventView.ANSWER_EVENT }
                    .mapNotNull { it.answeredQuestionId }
                    .toSet()
                events.filter { it.type == CaseEventView.QUESTION_EVENT }.map { question ->
                    mapOf(
                        "questionEventId" to question.eventId,
                        "caseId" to attempt.caseId,
                        "attemptId" to attempt.attemptId,
                        "stepId" to attempt.stepId,
                        "question" to (question.questionText ?: ""),
                        "questionType" to (question.questionType ?: "FREE_TEXT"),
                        "options" to question.questionOptions,
                        "answered" to answeredIds.contains(question.eventId),
                        "case" to mapOf(
                            "id" to attempt.caseId,
                            "namespaceId" to attempt.namespaceId,
                            "workflowId" to attempt.workflowId,
                            "stepId" to attempt.stepId,
                        ),
                    )
                }
            }
    }

    fun submitAgentQuestionAnswer(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        questionEventId: String,
        answer: String,
        actorId: String,
    ): WorkflowHttpResult {
        val attempts = durableAgentAttemptService
            ?: throw workflowException("AGENT_ANSWER_UNAVAILABLE", "The AgentOS execution bridge is unavailable.")
        val adapter = agentOsExecutionAdapter
            ?: throw workflowException("AGENT_ANSWER_UNAVAILABLE", "The AgentOS execution bridge is unavailable.")
        val attempt = attempts.findLatestForStep(scope, namespaceId, workflowId, stepId)
            ?: throw workflowException("AGENT_ATTEMPT_NOT_FOUND", "No AgentOS attempt belongs to this workflow step.")
        val attemptId = attempt.attemptId
        if (attempt.status != AgentAttemptStatus.WAITING_HUMAN) {
            throw workflowException("AGENT_QUESTION_STALE", "The AgentOS attempt is not awaiting a human answer.")
        }
        val events = adapter.persistedEvents(attempt.caseId, actorId.takeIf { it.isNotBlank() })
        val question = events.lastOrNull { it.type == CaseEventView.QUESTION_EVENT && it.eventId == questionEventId }
            ?: throw workflowException("AGENT_QUESTION_NOT_FOUND", "The projected question is not present in persisted AgentOS history.")
        if (question.caseId != attempt.caseId) {
            throw workflowException("AGENT_QUESTION_MISMATCH", "The question does not belong to the authoritative AgentOS case.")
        }
        if (events.any { it.type == CaseEventView.ANSWER_EVENT && it.answeredQuestionId == questionEventId }) {
            throw workflowException("AGENT_QUESTION_ALREADY_ANSWERED", "The AgentOS question was already answered.")
        }
        val activeQuestion = events.lastOrNull { event ->
            event.type == CaseEventView.QUESTION_EVENT &&
                events.none { it.type == CaseEventView.ANSWER_EVENT && it.answeredQuestionId == event.eventId }
        }
        if (activeQuestion?.eventId != questionEventId) {
            throw workflowException("AGENT_QUESTION_STALE", "The AgentOS question is no longer active.")
        }
        // question.userId is an AgentOS-internal UUID while actorId is the
        // authenticated external identity resolved at the Factory boundary.
        // Comparing those two identity domains as strings rejects legitimate
        // users. Forward the trusted external identity and let AgentOS resolve
        // it to its internal user and enforce the QuestionEvent recipient.
        if (actorId.isBlank()) {
            throw workflowException("AGENT_ANSWER_IDENTITY_REQUIRED", "An authenticated user is required to answer this question.")
        }
        val normalized = answer.trim()
        if (normalized.isEmpty() || normalized.length > MAX_AGENT_ANSWER_LENGTH) {
            throw workflowException("INVALID_AGENT_ANSWER", "answer must contain 1 to $MAX_AGENT_ANSWER_LENGTH characters.")
        }
        when (question.questionType ?: "FREE_TEXT") {
            "FREE_TEXT", "OPEN_CHOICE" -> Unit
            "SINGLE_CHOICE" -> if (normalized !in question.questionOptions) {
                throw workflowException("INVALID_AGENT_ANSWER", "answer must be one of the persisted question options.")
            }
            "OAUTH_AUTHORIZE" -> throw workflowException(
                "UNSUPPORTED_AGENT_QUESTION_TYPE",
                "OAuth authorization questions cannot be answered from Factory.",
            )
            else -> throw workflowException("UNSUPPORTED_AGENT_QUESTION_TYPE", "Unsupported AgentOS question type.")
        }
        // Renew immediately before AgentOS resumes the same attempt. This closes
        // the race where the worker submits its result before the SSE answer
        // callback is observed. The durable question id is the refresh generation,
        // so an HTTP retry does not repeatedly extend the active-time budget.
        refreshResultCapabilityForAgentAnswer(scope, attempt, questionEventId)
        adapter.answerQuestion(attempt.caseId, questionEventId, normalized, attemptId, actorId)
        return WorkflowHttpResult(
            202,
            mapOf(
                "workflowId" to workflowId,
                "stepId" to stepId,
                "attemptId" to attemptId,
                "questionEventId" to questionEventId,
                "status" to "accepted",
            ),
        )
    }

    /**
     * Continues an agent paused at its iteration limit by posting a plain message to its AgentOS case.
     *
     * The command is authenticated ([actorId]), carries an `Idempotency-Key` and is fenced on [pauseEventId] and on
     * the attempt [expectedRevision]. It posts **at most one** Continue per pause: a process-local lock per step
     * serialises concurrent requests whatever their keys, and the durable AgentOS history (a resume of the pause)
     * catches a retry after a crash or a failed save. AgentOS persists the user message before answering the POST.
     *
     * Not `@Transactional`: it calls AgentOS, which must never run inside a Neo4j transaction.
     *
     * Answers: 202 `accepted`; 200 for an idempotent replay or for a pause already continued (`already_continued`);
     * 409 stale / not allowed / revision conflict; 503 when AgentOS cannot be reached (nothing is saved).
     */
    fun continueAgent(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        pauseEventId: String,
        expectedRevision: Int,
        message: String?,
        actorId: String,
        idempotencyKey: String,
    ): WorkflowHttpResult {
        val idempotency = idempotencyRepository
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Agent continuation idempotency store is unavailable.")
        val mapper = objectMapper
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Agent continuation serialization is unavailable.")
        val attempts = durableAgentAttemptService
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "The AgentOS execution bridge is unavailable.")
        val adapter = agentOsExecutionAdapter
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "The AgentOS execution bridge is unavailable.")
        if (actorId.isBlank()) {
            throw workflowException(WorkflowErrorCodes.AGENT_ACTOR_REQUIRED, "An authenticated user is required to continue an agent.")
        }
        val normalized = message?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_CONTINUATION_MESSAGE
        if (normalized.length > MAX_AGENT_ANSWER_LENGTH) {
            throw workflowException(
                WorkflowErrorCodes.INVALID_AGENT_CONTINUATION,
                "message must contain at most $MAX_AGENT_ANSWER_LENGTH characters.",
            )
        }
        val scopedKey = "agent-continuation:${scope.workstreamId}:$namespaceId:$workflowId:$stepId:$idempotencyKey"
        val requestHash = CanonicalHash.sha256Hex(
            mapper.writeValueAsString(
                linkedMapOf(
                    "workflowId" to workflowId,
                    "namespaceId" to namespaceId,
                    "stepId" to stepId,
                    "pauseEventId" to pauseEventId,
                    "expectedRevision" to expectedRevision,
                    "message" to normalized,
                    "actorId" to actorId,
                ),
            ),
        )
        val lockKey = "continuation|${scope.organizationId}|${scope.workstreamId}|$namespaceId|$workflowId|$stepId"
        val lock = continuationLocks.computeIfAbsent(lockKey) { ReentrantLock() }
        lock.lock()
        try {
            idempotency.find(scope, scopedKey)?.let { cached ->
                if (cached.requestHash != requestHash) throw IdempotencyKeyCollisionException()
                val response = mapper.readValue(cached.responsePayload, Map::class.java)
                    .entries.associate { it.key.toString() to it.value }
                return WorkflowHttpResult(200, response + ("idempotent" to true))
            }
            assertNotSealed(activeInstance(scope, namespaceId, workflowId))
            val attempt = attempts.findLatestForStep(scope, namespaceId, workflowId, stepId)
                ?: throw workflowException(
                    WorkflowErrorCodes.AGENT_ATTEMPT_NOT_FOUND,
                    "No AgentOS attempt belongs to this workflow step.",
                )
            if (attempt.status != AgentAttemptStatus.WAITING_HUMAN) {
                throw workflowException(WorkflowErrorCodes.AGENT_CONTINUATION_STALE, "The AgentOS attempt is not paused.")
            }
            if (attempt.revision != expectedRevision) {
                throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
            }
            val events = persistedTurnEventsOf(adapter, TurnToken.unbaselined(attempt.caseId, attempt.attemptId, scope))
                ?: throw workflowException(
                    WorkflowErrorCodes.AGENT_CONTINUATION_STALE,
                    "The agent pause cannot be verified for this attempt.",
                )
            val identity = linkedMapOf<String, Any?>(
                "workflowId" to workflowId,
                "stepId" to stepId,
                "attemptId" to attempt.attemptId,
                "pauseEventId" to pauseEventId,
            )
            // A Continue (from any key, from AgentOS, or from a request that crashed after its post) already resumed
            // this pause: never post a second one.
            if (VerdictDeriver.resumeOf(events, pauseEventId, VerdictDeriver.WAIT_KIND_MAX_ITERATIONS) != null) {
                val response = identity + mapOf("status" to ALREADY_CONTINUED, "idempotent" to true)
                idempotency.save(scope, scopedKey, requestHash, mapper.writeValueAsString(response))
                return WorkflowHttpResult(200, response)
            }
            val wait = VerdictDeriver.pendingHumanWait(events)
            if (wait == null || wait.ref != pauseEventId) {
                throw workflowException(WorkflowErrorCodes.AGENT_CONTINUATION_STALE, "The agent pause is no longer active.")
            }
            when (wait.waitKind) {
                VerdictDeriver.WAIT_KIND_MAX_ITERATIONS -> Unit
                VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION -> throw workflowException(
                    WorkflowErrorCodes.AGENT_CONTINUATION_NOT_ALLOWED,
                    "A pending tool confirmation must be reviewed in AgentOS.",
                )
                else -> throw workflowException(
                    WorkflowErrorCodes.AGENT_CONTINUATION_NOT_ALLOWED,
                    "Answer the agent question instead.",
                )
            }
            refreshResultCapabilityForAgentAnswer(scope, attempt, pauseEventId)
            try {
                adapter.postContinuation(attempt.caseId, normalized, actorId)
            } catch (error: RestClientException) {
                if (isThreadInterruption(error)) {
                    Thread.currentThread().interrupt()
                    throw error
                }
                throw continuationUnavailable(error)
            }
            val response = identity + mapOf("status" to "accepted", "idempotent" to false)
            idempotency.save(scope, scopedKey, requestHash, mapper.writeValueAsString(response))
            return WorkflowHttpResult(202, response)
        } finally {
            lock.unlock()
        }
    }

    /**
     * The events of the attempt's own turn, null when no baseline scopes it. AgentOS being unreachable is a 503
     * (`AGENT_CONTINUATION_UNAVAILABLE`), never a guess; an interruption keeps propagating.
     */
    private fun persistedTurnEventsOf(adapter: AgentOsExecutionAdapter, turn: TurnToken): List<CaseEventView>? =
        try {
            adapter.persistedTurnEvents(turn)
        } catch (error: RestClientException) {
            if (isThreadInterruption(error)) {
                Thread.currentThread().interrupt()
                throw error
            }
            throw continuationUnavailable(error)
        }

    private fun continuationUnavailable(error: RestClientException): WorkflowException {
        logger.warn { "AgentOS unavailable for an agent continuation (${error.javaClass.simpleName})" }
        return workflowException(
            WorkflowErrorCodes.AGENT_CONTINUATION_UNAVAILABLE,
            "AgentOS could not be reached; the agent was not continued. Retry later.",
        )
    }

    private fun refreshResultCapabilityForAgentAnswer(
        scope: TenantScope,
        attempt: DurableAgentAttempt,
        questionEventId: String,
    ) {
        val service = agentStepResultService ?: return
        val oldToken = attempt.capabilityToken?.takeIf { it.isNotBlank() } ?: return
        val refreshKey = "agentos-query-user:${attempt.attemptId}:$questionEventId"
        if (service.resolveCapability(scope, oldToken)?.refreshKey == refreshKey) return
        val issued = try {
            service.refresh(
                scope,
                AgentStepResultObservedIdentity(
                    attempt.attemptId, attempt.caseId, attempt.agentName, attempt.namespaceId,
                ),
                AGENTOS_RUNTIME_ID,
                refreshKey,
            )
        } catch (_: ResultAttemptNotRefreshableException) {
            return
        }
        durableAgentAttemptService?.replaceCapability(scope, attempt, oldToken, issued.token)
    }

    // ------------------------------------------------------------------
    // Human interactions (atomic reply)
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    fun listInteractions(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        openOnly: Boolean,
    ): WorkflowHttpResult {
        val items = interactionRepository.list(scope, namespaceId, workflowId, openOnly).map { it.toJson() }
        return WorkflowHttpResult(200, mapOf("namespaceId" to namespaceId, "workflowId" to workflowId, "items" to items))
    }

    @Transactional
    fun openInteraction(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        expectedRevision: Int,
        prompt: String,
        actions: List<Map<String, Any?>>,
        idempotencyKey: String,
    ): WorkflowHttpResult {
        val instance = activeInstance(scope, namespaceId, workflowId)
        val snapshot = instance.toSnapshot()
        val definition = resolveDefinition(scope, instance)
        val validation = WorkflowTransitionPolicy.validateRequest(
            mapOf(
                "workflowId" to workflowId,
                "stepId" to stepId,
                "expectedRevision" to expectedRevision,
                "requestedStatus" to "waiting_human",
                "evidenceIds" to emptyList<String>(),
                "idempotencyKey" to "human-open:$idempotencyKey",
            ),
            workflowId,
        )
        if (validation is TransitionRequestValidation.Invalid) throw workflowException(WorkflowErrorCodes.INVALID_INTERACTION)
        val request = (validation as TransitionRequestValidation.Valid).request
        val execution = WorkflowExecution(kind = "factory-human-gate", runtimeId = "factory-dashboard", agentId = "factory-runner")
        val decision = WorkflowTransitionPolicy.evaluateHumanCheckpointOpen(request, snapshot, definition, execution)
        if (decision is TransitionDecision.Denied) throw decision.toException()
        val applied = WorkflowTransitionPolicy.applyHumanCheckpointOpen(snapshot, request)
        if (!repository.updateInstance(scope, namespaceId, workflowId, expectedRevision, applied.toInstance(instance))) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        }
        repository.appendTransition(
            scope,
            namespaceId,
            workflowId,
            transitionId = request.requestId,
            request = request,
            fromStepId = stepId,
            toStepId = stepId,
            payload = mapOf("kind" to "human_checkpoint_open"),
        )
        val interactionId = UUID.randomUUID().toString()
        val interaction = interactionRepository.insert(
            scope,
            HumanInteractionRecord(
                interactionId = interactionId,
                namespaceId = namespaceId,
                workflowId = workflowId,
                stepId = stepId,
                interactionType = "approval",
                status = "waiting",
                revision = applied.revision,
                payload = linkedMapOf(
                    "stepId" to stepId,
                    "prompt" to prompt,
                    "actions" to actions,
                    "idempotencyKey" to idempotencyKey,
                ),
            ),
        )
        interactionRepository.appendEvent(
            scope,
            namespaceId,
            workflowId,
            HumanInteractionEventRecord(
                eventId = UUID.randomUUID().toString(),
                interactionId = interactionId,
                eventType = "interaction_opened",
                actorId = "factory-human-gate",
                payload = mapOf("revision" to applied.revision),
            ),
        )
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to applied.revision))
        return WorkflowHttpResult(
            201,
            mapOf(
                "workflowId" to workflowId,
                "interaction" to interaction.toJson(),
                "revision" to applied.revision,
                "idempotent" to false,
                "projection" to applied.projection,
            ),
        )
    }

    /**
     * Human reply: the interaction update, the audited `human-decision` evidence, the governed transition, the
     * interaction closure and, for a DAG `checkpoint`, the durable resume request all commit in ONE short, isolated
     * transaction. The HTTP reply returns right after that commit: the run itself is resumed later by the background
     * outbox worker (idempotency key `checkpoint-resume:<interactionId>`), so a slow or failing next step can never
     * delay or roll back the human decision. A failed enqueue rolls the whole reply back, so a decision is never
     * recorded without its resume being queued.
     *
     * Without a durable submission service (narrow unit tests only) the legacy behaviour is kept: the session is
     * resumed inline once the transaction has committed.
     */
    fun replyInteraction(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        interactionId: String,
        expectedRevision: Int,
        actionId: String,
        text: String?,
        actorId: String,
        repoRoot: Path? = null,
    ): WorkflowHttpResult {
        val submitter = sessionRunSubmissionService
        // The repo root is resolved BEFORE the transaction: it may call AgentOS, which must never run inside it.
        val queuedRoot = submitter?.let {
            interactionRepository.find(scope, namespaceId, workflowId, interactionId)
                ?.takeIf { interaction -> interaction.interactionType == CHECKPOINT_INTERACTION_TYPE }
                ?.let { (repoRoot ?: resolveRepoRoot(namespaceId, instanceActorId(scope, namespaceId, workflowId))).toAbsolutePath().normalize().toString() }
        }
        val outcome = inReplyTransaction {
            val replied = replyInteractionTransactional(scope, namespaceId, workflowId, interactionId, expectedRevision, actionId, text, actorId)
            if (submitter != null && queuedRoot != null && replied.interaction.interactionType == CHECKPOINT_INTERACTION_TYPE) {
                submitter.submit(scope, namespaceId, workflowId, queuedRoot, checkpointResumeOperation(interactionId), null)
            }
            replied
        }
        if (submitter == null) resumeCheckpointSession(scope, namespaceId, workflowId, outcome.interaction, repoRoot)
        return outcome.result
    }

    private fun instanceActorId(scope: TenantScope, namespaceId: String, workflowId: String): String? =
        (repository.findInstance(scope, namespaceId, workflowId)?.instance?.get("controllerRequest") as? Map<*, *>)
            ?.get("actorId") as? String

    private fun replyInteractionTransactional(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        interactionId: String,
        expectedRevision: Int,
        actionId: String,
        text: String?,
        actorId: String,
    ): HumanReplyOutcome {
        val interaction = interactionRepository.find(scope, namespaceId, workflowId, interactionId)
            ?: throw workflowException(WorkflowErrorCodes.INTERACTION_NOT_FOUND)
        if (interaction.interactionType == "correction_exhausted") {
            throw workflowException(WorkflowErrorCodes.ACTION_NOT_ALLOWED, "Use POST /workflows/{id}/correction-decisions for a correction budget decision.")
        }
        // A gate is answered once: a closed one is a 409 whatever the revision the caller holds.
        if (interaction.status == "closed") {
            throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "This decision was already recorded.")
        }
        val pinnedExecution = interaction.payload["executionId"]
        val currentExecution = repository.findStepStates(scope, namespaceId, workflowId)
            .firstOrNull { it.stepId == interaction.stepId }?.payload?.get("execution") as? Map<*, *>
        if (currentExecution != null && pinnedExecution != currentExecution["executionId"]) {
            throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "This approval belongs to a previous execution.")
        }
        val actions = (interaction.payload["actions"] as? List<*>).orEmpty().mapNotNull { entry ->
            (entry as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
        }
        val action = actions.firstOrNull { it["id"] == actionId }
            ?: throw workflowException(WorkflowErrorCodes.ACTION_NOT_ALLOWED)
        // The comment rule is the one pinned in the gate when it opened; a legacy gate has none (optional).
        val comment = text?.trim()?.takeIf { it.isNotEmpty() }
        when (CheckpointComment.fromWire(action["comment"]) ?: CheckpointComment.OPTIONAL) {
            CheckpointComment.REQUIRED -> if (comment == null) {
                throw workflowException(WorkflowErrorCodes.COMMENT_REQUIRED, "This decision requires a comment.")
            }
            CheckpointComment.NONE -> if (comment != null) {
                throw workflowException(WorkflowErrorCodes.COMMENT_NOT_ALLOWED, "This decision does not accept a comment.")
            }
            CheckpointComment.OPTIONAL -> Unit
        }
        val instance = activeInstance(scope, namespaceId, workflowId)
        assertNotSealed(instance)
        val snapshot = instance.toSnapshot()
        val definition = resolveDefinition(scope, instance)
        val isRetry = interaction.interactionType == "retry"
        val expectedStepStatus = if (isRetry) "blocked" else "waiting_human"
        val stepStateStatus = repository.findStepStates(scope, namespaceId, workflowId)
            .firstOrNull { it.stepId == interaction.stepId }
            ?.status
        val currentStepStatus = snapshot.stepStatus(interaction.stepId) ?: stepStateStatus
        if (currentStepStatus != expectedStepStatus && stepStateStatus != expectedStepStatus) {
            throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "The human step is not awaiting an answer.")
        }
        val interactionRevision = interaction.revision
        // The workflow revision is authoritative for the state-machine CAS; the
        // interaction revision is the caller's optimistic lock. The two are equal
        // in the governed frontend flow, but a DAG checkpoint can legitimately be
        // opened at `workflowRevision` and resolved after the sequencer persisted
        // further runs, so they must not be conflated.
        val workflowRevision = snapshot.revision
        // Force snapshot.instance["revision"] to match snapshot.revision and ensure
        // the step status in instance["steps"] reflects the authoritative stepState
        // so WorkflowTransitionPolicy does not reject a fragment checkpoint.
        val syncedSteps = (snapshot.instance["steps"] as? List<*>).orEmpty().mapNotNull { raw ->
            val m = (raw as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }?.toMutableMap() ?: return@mapNotNull null
            if (m["id"] == interaction.stepId) m["status"] = expectedStepStatus
            m
        }
        val synchronizedSnapshot = snapshot.copy(
            governanceMode = snapshot.governanceMode ?: "governed",
            instance = snapshot.instance + mapOf(
                "revision" to workflowRevision,
                "governanceMode" to (snapshot.instance["governanceMode"] ?: "governed"),
                "steps" to syncedSteps,
            ),
        )
        if (expectedRevision != interactionRevision) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        }
        val outcome = if (actionId == "approve") "pass" else "fail"
        val evidenceItem = WorkflowEvidenceItem(
            evidenceId = UUID.randomUUID().toString(),
            namespaceId = namespaceId,
            workflowId = workflowId,
            stepId = interaction.stepId,
            kind = "human-decision",
            outcome = outcome,
            source = mapOf("kind" to "factory-human", "runtimeId" to "factory-dashboard", "actorId" to actorId),
            facts = buildMap {
                put("interactionId", interactionId)
                put("actionId", actionId)
                if (comment != null) {
                    // The reviewer's words themselves, plus the historical hash kept for compatibility.
                    put("comment", comment)
                    put("decisionTextHash", "sha256:${CanonicalHash.sha256Hex(comment)}")
                }
            },
            idempotencyKey = "human:$interactionId",
            createdAt = null,
        )
        val recorded = when (val result = evidenceRepository.append(scope, namespaceId, workflowId, evidenceItem)) {
            is EvidenceAppendResult.Created -> result.item
            is EvidenceAppendResult.Idempotent -> result.item
            is EvidenceAppendResult.Collision -> throw workflowException(result.code)
        }
        val requestedStatus = if (actionId == "approve") "completed" else "failed"
        val validation = WorkflowTransitionPolicy.validateRequest(
            mapOf(
                "workflowId" to workflowId,
                "stepId" to interaction.stepId,
                "expectedRevision" to workflowRevision,
                "requestedStatus" to requestedStatus,
                "evidenceIds" to listOf(recorded.evidenceId),
                "idempotencyKey" to "human-transition:$interactionId:$actorId",
            ),
            workflowId,
        )
        if (validation is TransitionRequestValidation.Invalid) throw workflowException(WorkflowErrorCodes.INVALID_INTERACTION)
        val request = (validation as TransitionRequestValidation.Valid).request
        val evidence = evidenceRepository.list(scope, namespaceId, workflowId).map { it.toPolicyEvidence() }
        val execution = WorkflowExecution(
            kind = "factory-human",
            runtimeId = "factory-dashboard",
            actorId = actorId,
            namespaceId = namespaceId,
        )
        val decision = WorkflowTransitionPolicy.evaluateHumanResolutionTransition(request, synchronizedSnapshot, definition, evidence, execution)
        if (decision is TransitionDecision.Denied) throw decision.toException()
        val applied = WorkflowTransitionPolicy.applyTransition(synchronizedSnapshot, definition, request).let { next ->
            // A Reject that the definition sends back is not the end of the run: keep it running so it is not sealed
            // as failed before the router has replayed the declared region.
            val sendsBack = interaction.interactionType == CHECKPOINT_INTERACTION_TYPE && actionId == "reject" &&
                definition.steps.firstOrNull { it.id == interaction.stepId }?.outcomeTransitions?.fail?.action == "return"
            if (sendsBack) {
                next.copy(
                    instance = next.instance + ("status" to WorkflowStatuses.RUNNING),
                    projection = next.projection + ("status" to WorkflowStatuses.RUNNING),
                )
            } else {
                next
            }
        }
        if (!repository.updateInstance(scope, namespaceId, workflowId, workflowRevision, applied.toInstance(instance))) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        }
        repository.appendTransition(
            scope,
            namespaceId,
            workflowId,
            transitionId = request.requestId,
            request = request,
            fromStepId = interaction.stepId,
            toStepId = interaction.stepId,
            payload = mapOf("kind" to "human_resolution", "actionId" to actionId),
        )
        // Strict CAS verification: the interaction closure must win its
        // compare-and-swap. A stale revision means the interaction was answered
        // concurrently; silently ignoring it would close it twice.
        if (!interactionRepository.update(
                scope,
                namespaceId,
                workflowId,
                interactionId,
                interactionRevision,
                interaction.copy(
                    status = "closed",
                    revision = interactionRevision + 1,
                    payload = interaction.payload + (
                        "response" to buildMap<String, Any?> {
                            put("actionId", actionId)
                            put("actorId", actorId)
                            put("decidedAt", nowIso())
                            put("evidenceId", recorded.evidenceId)
                            if (comment != null) put("text", comment)
                        }
                        ),
                ),
            )
        ) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The interaction revision is stale.")
        }
        interactionRepository.appendEvent(
            scope,
            namespaceId,
            workflowId,
            HumanInteractionEventRecord(
                eventId = UUID.randomUUID().toString(),
                interactionId = interactionId,
                eventType = "interaction_transitioned",
                actorId = actorId,
                payload = mapOf("evidenceId" to recorded.evidenceId, "revision" to applied.revision),
            ),
        )
        // Only update stepState and projection directly for non-checkpoint interactions (`approval` / `retry`).
        // For DAG `checkpoint` interactions, `resumeCheckpointSession` runs `sessionRunService.runSession`
        // which observes the `WAITING_HUMAN` step state and transitions it via `resolveWaitingHuman`.
        if (interaction.interactionType != CHECKPOINT_INTERACTION_TYPE) {
            val targetState = repository.findStepStates(scope, namespaceId, workflowId)
                .firstOrNull { it.stepId == interaction.stepId }
            if (targetState != null) {
                repository.upsertStepState(
                    scope,
                    targetState.copy(
                        status = requestedStatus,
                        payload = targetState.payload + ("completedAt" to nowIso()),
                    ),
                )
            }
        }
        val prevProjection = repository.findProjection(scope, namespaceId, workflowId)
        if (prevProjection != null) {
            runCatching {
                repository.publishProjection(
                    scope,
                    prevProjection.copy(
                        revision = 0,
                        projectionHash = CanonicalHash.workflowProjectionHash(applied.projection),
                        status = applied.projection["status"] as? String ?: prevProjection.status,
                        projection = applied.projection,
                        instance = applied.instance,
                    ),
                    expectedRevision = null,
                )
            }
        }
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to applied.revision))
        return HumanReplyOutcome(
            interaction = interaction,
            result = WorkflowHttpResult(
                200,
                mapOf(
                    "workflowId" to workflowId,
                    "interactionId" to interactionId,
                    "actorId" to actorId,
                    "evidenceId" to recorded.evidenceId,
                    "revision" to applied.revision,
                    "projection" to applied.projection,
                    "runtimeNotification" to "not-configured",
                ),
            ),
        )
    }

    // ------------------------------------------------------------------
    // Automatic session resumption
    // ------------------------------------------------------------------

    /**
     * Re-runs the DAG after a human checkpoint is resolved.
     *
     * Only DAG-owned `checkpoint` interactions are resumed: the governed
     * frontend flow (`approval`) mutates the instance without per-step DAG
     * states, which the sequencer cannot resume. The repo root is the run-time
     * `repoRoot` when supplied, otherwise resolved from the namespace via AgentOS
     * (falling back to the process working directory) — the same convention as
     * [io.whozoss.factory.agentattempt.service.OutboxDrainWorker].
     */
    private fun resumeCheckpointSession(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        interaction: HumanInteractionRecord,
        repoRoot: Path?,
    ) {
        if (interaction.interactionType != CHECKPOINT_INTERACTION_TYPE) return
        val runner = sessionRunService ?: return
        // The run keeps acting as its recorded owner, whoever answered the checkpoint (see runSession);
        // runs recorded before owners existed fall back to the controller request actor.
        val instance = repository.findInstance(scope, namespaceId, workflowId)
        val actorId = instance?.runOwner()
        val root = repoRoot ?: resolveRepoRoot(namespaceId, actorId)
        logger.debug { "Auto-resuming session $workflowId after checkpoint ${interaction.interactionId}" }
        runner.runSession(scope, namespaceId, workflowId, root)
    }

    /** The namespace repo root, or the process working directory when AgentOS cannot resolve it. */
    private fun resolveRepoRoot(namespaceId: String, ownerExternalUserId: String?): Path =
        agentOsProxyClient
            ?.let { client ->
                runCatching { client.resolveRepoRoot(namespaceId, ownerExternalUserId) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let(Path::of)
            }
            ?: Path.of(".")

    // ------------------------------------------------------------------
    // Retries (frontend-run surfaces)
    // ------------------------------------------------------------------

    @Transactional
    fun openRetry(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        expectedRevision: Int,
        reasonCode: String,
    ): WorkflowHttpResult {
        val instance = activeInstance(scope, namespaceId, workflowId)
        val snapshot = instance.toSnapshot()
        if (instance.projection.containsKey("stepExecutions")) {
            throw workflowException(WorkflowErrorCodes.ACTION_NOT_ALLOWED, "Outcome-managed executions cannot use legacy step retry; create an explicitly authorized successor run.")
        }
        if (snapshot.stepStatus(stepId) != "blocked") {
            throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "Only a blocked step can be retried.")
        }
        if (snapshot.revision != expectedRevision) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        }
        val interactionId = UUID.randomUUID().toString()
        val interaction = interactionRepository.insert(
            scope,
            HumanInteractionRecord(
                interactionId = interactionId,
                namespaceId = namespaceId,
                workflowId = workflowId,
                stepId = stepId,
                interactionType = "retry",
                status = "waiting",
                revision = snapshot.revision,
                payload = linkedMapOf(
                    "stepId" to stepId,
                    "prompt" to "Retry step $stepId ($reasonCode)",
                    "actions" to listOf(
                        mapOf("id" to "approve", "label" to "Retry"),
                        mapOf("id" to "reject", "label" to "Keep blocked"),
                    ),
                ),
            ),
        )
        return WorkflowHttpResult(201, mapOf("workflowId" to workflowId, "interaction" to interaction.toJson()))
    }

    /**
     * Governed human decision on an exhausted correction budget: continue with one more cycle, stop the run, or
     * recheck CI. Idempotent on [idempotencyKey], fenced on the instance revision ([expectedRevision]) and audited
     * by the router's evidence.
     *
     * Every validation and the repository root resolution happen BEFORE the first write. A lost race inside the
     * router surfaces as a typed `409` [WorkflowException] and rolls the transaction back: nothing is saved in the
     * idempotency store, so the operator decides again on the refreshed state.
     */
    @Transactional
    fun decideCorrection(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        interactionId: String,
        expectedRevision: Int,
        decision: String,
        guidance: String?,
        actorId: String,
        idempotencyKey: String,
    ): WorkflowHttpResult {
        val normalized = guidance.orEmpty().trim()
        val idempotency = idempotencyRepository
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Correction decision idempotency store is unavailable.")
        val mapper = objectMapper
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Correction decision serialization is unavailable.")
        val scopedKey = "correction-decision:${scope.workstreamId}:$namespaceId:$workflowId:$interactionId:$idempotencyKey"
        val requestHash = CanonicalHash.sha256Hex(
            mapper.writeValueAsString(
                linkedMapOf(
                    "workflowId" to workflowId,
                    "namespaceId" to namespaceId,
                    "interactionId" to interactionId,
                    "expectedRevision" to expectedRevision,
                    "decision" to decision,
                    "guidance" to normalized,
                    "actorId" to actorId,
                ),
            ),
        )
        idempotency.find(scope, scopedKey)?.let { cached ->
            if (cached.requestHash != requestHash) throw IdempotencyKeyCollisionException()
            val response = mapper.readValue(cached.responsePayload, Map::class.java).entries.associate { it.key.toString() to it.value }
            return WorkflowHttpResult(200, response + ("idempotent" to true))
        }
        val choice = OutcomeTransitionService.CorrectionDecision.entries.firstOrNull { it.wire == decision }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Unknown correction decision.")
        if (normalized.length > MAX_CORRECTION_GUIDANCE_LENGTH) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "guidance must not exceed $MAX_CORRECTION_GUIDANCE_LENGTH characters.")
        }
        if (choice != OutcomeTransitionService.CorrectionDecision.CONTINUE && normalized.isNotEmpty()) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "guidance is only accepted with continue_correction.")
        }
        val instance = activeInstance(scope, namespaceId, workflowId)
        assertNotSealed(instance)
        // Fast path only: the router fences on the very revision it saves against.
        if (instance.revision != expectedRevision) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        }
        if (parentRunIdOf(instance) != null || !instance.projection.containsKey("stepExecutions")) {
            throw WorkflowException(
                WorkflowErrorCodes.ACTION_NOT_ALLOWED,
                "Only an outcome-managed run has a correction decision.",
                statusCode = 409,
            )
        }
        val interaction = interactionRepository.find(scope, namespaceId, workflowId, interactionId)
            ?: throw workflowException(WorkflowErrorCodes.INTERACTION_NOT_FOUND)
        val repoRoot = if (choice == OutcomeTransitionService.CorrectionDecision.STOP) {
            ""
        } else {
            requireRepoRoot(namespaceId, instance.runOwner() ?: actorId, "The namespace repository root could not be resolved; the decision was not queued.")
        }
        val ticket = (instance.instance["ticket"] as? String)
            ?: ((instance.instance["relations"] as? Map<*, *>)?.get("ticket") as? String)
        val router = outcomeTransitionService
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "The correction router is unavailable.")
        val outcome = router.decide(
            scope = scope,
            namespace = namespaceId,
            workflow = workflowId,
            steps = resolveDefinition(scope, instance).steps,
            interaction = interaction,
            expectedInstanceRevision = expectedRevision,
            decision = choice,
            guidance = normalized,
            actorId = actorId,
            repoRoot = repoRoot,
            ticket = ticket,
        )
        val response = mutableMapOf<String, Any?>(
            "workflowId" to workflowId,
            "interactionId" to interactionId,
            "decision" to decision,
            "evidenceId" to outcome.evidenceId,
            "revision" to outcome.revision,
            "status" to outcome.runStatus,
            "idempotent" to false,
        )
        outcome.submission?.let {
            response["submissionId"] = it.submissionId
            response["queued"] = it.queued
        }
        idempotency.save(scope, scopedKey, requestHash, mapper.writeValueAsString(response))
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to outcome.revision))
        return WorkflowHttpResult(200, response)
    }

    @Transactional
    fun resumeResearch(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        expectedRevision: Int,
        additionalContext: String,
        actorId: String,
        idempotencyKey: String,
    ): WorkflowHttpResult {
        val normalized = additionalContext.trim()
        val idempotency = idempotencyRepository ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Research resumption idempotency store is unavailable.")
        val mapper = objectMapper ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Research resumption serialization is unavailable.")
        // The key is scoped to the exact tenant/namespace/workflow/step so the same client key can never
        // alias another run; the request fingerprint is a structured JSON (no ambiguous delimiter).
        val scopedKey = "research-resumption:${scope.workstreamId}:$namespaceId:$workflowId:$stepId:$idempotencyKey"
        val requestHash = CanonicalHash.sha256Hex(
            mapper.writeValueAsString(
                linkedMapOf(
                    "workflowId" to workflowId,
                    "namespaceId" to namespaceId,
                    "stepId" to stepId,
                    "expectedRevision" to expectedRevision,
                    "additionalContext" to normalized,
                    "actorId" to actorId,
                ),
            ),
        )
        idempotency.find(scope, scopedKey)?.let { cached ->
            if (cached.requestHash != requestHash) throw IdempotencyKeyCollisionException()
            val response = mapper.readValue(cached.responsePayload, Map::class.java).entries.associate { it.key.toString() to it.value }
            return WorkflowHttpResult(200, response + ("idempotent" to true))
        }
        if (normalized.length !in 1..MAX_RESEARCH_CONTEXT_LENGTH) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "additionalContext must contain 1 to $MAX_RESEARCH_CONTEXT_LENGTH characters.")
        }
        val instance = activeInstance(scope, namespaceId, workflowId)
        assertNotSealed(instance)
        // The successor attempt acts on AgentOS as the run owner, never as whoever resumes it: a run without a
        // recorded owner cannot be resumed (it has to be created again).
        val runOwner = instance.runOwner() ?: throw runOwnerUnknown(workflowId)
        if (instance.revision != expectedRevision) throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        val definition = resolveDefinition(scope, instance)
        val step = definition.steps.firstOrNull { it.id == stepId }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Unknown stepId.")
        if (instance.toSnapshot().stepStatus(stepId) != WorkflowStatuses.NEEDS_RESEARCH) {
            throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "Only a NEEDS_RESEARCH step can be resumed.")
        }
        val predecessor = durableAgentAttemptService?.findLatestForStep(scope, namespaceId, workflowId, stepId)
            ?: throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "No durable predecessor attempt is available.")
        if (predecessor.failureCode != "AGENT_NEEDS_RESEARCH") {
            throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "The authoritative predecessor did not end with NEEDS_RESEARCH.")
        }
        // A resumed attempt replays its frozen brief/envelope pair (replay integrity). A legacy predecessor
        // without that pair cannot be resumed faithfully, and silently re-deriving it would collide at run time.
        if (predecessor.brief == null || predecessor.contextEnvelope == null) {
            throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "The predecessor attempt has no frozen context and cannot be resumed.")
        }
        val accepted = agentStepResultService?.acceptedResult(scope, namespaceId, workflowId, stepId, predecessor.attemptId)
            ?: throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "No accepted NEEDS_RESEARCH result is available for the authoritative predecessor.")
        if (accepted.status != AgentStepResultStatus.NEEDS_RESEARCH) {
            throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "The authoritative predecessor result is not NEEDS_RESEARCH.")
        }
        val result = evidenceRepository.list(scope, namespaceId, workflowId, stepId)
            .singleOrNull { it.kind == NeedsResearchRouter.NEEDS_RESEARCH_EVIDENCE_KIND && it.facts["attemptId"] == predecessor.attemptId && it.facts["resultId"] == accepted.resultId }
            ?: throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "The accepted NEEDS_RESEARCH proof is missing or ambiguous.")
        val facts = result.facts
        @Suppress("UNCHECKED_CAST")
        val persona = (result.source?.get("persona") as? String) ?: step.responsibility.name
        if (persona == null) throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "The research step has no assigned agent.")
        val outcome = CapabilityOutcome.AgentNeedsResearch(
            stepId = stepId,
            persona = persona,
            attemptId = facts["attemptId"] as? String,
            resultId = facts["resultId"] as? String,
            summary = facts["summary"] as? String
                ?: throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "The accepted NEEDS_RESEARCH result has no summary."),
            findings = facts["findings"] as? List<*> ?: emptyList(),
            artifacts = facts["artifacts"] as? List<*> ?: emptyList(),
            claims = (facts["claims"] as? Map<*, *>)?.toCheckedJsonObject() ?: emptyMap(),
        )
        val successorId = (needsResearchRouter ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Research resumption is unavailable."))
            .resume(scope, namespaceId, workflowId, step, outcome, normalized, actorId)
        val rearmed = rearmStepAndSubmit(
            scope, namespaceId, workflowId, instance, definition, stepId, expectedRevision,
            repoRoot = requireRepoRoot(namespaceId, runOwner, "The namespace repository root could not be resolved; the resumption was not queued."),
            operation = "resume-research:$successorId",
            missingStateMessage = "The NEEDS_RESEARCH step state is missing.",
        )
        val next = rearmed.next
        val submission = rearmed.submission
        val response = mapOf("workflowId" to workflowId, "stepId" to stepId, "attemptId" to successorId, "revision" to next.revision, "idempotent" to false, "submissionId" to submission.submissionId, "queued" to submission.queued)
        idempotency.save(scope, scopedKey, requestHash, mapper.writeValueAsString(response))
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to next.revision))
        return WorkflowHttpResult(201, response)
    }

    /** Instance after a governed re-arm of a step, and the durable runner submission queued for it. */
    private data class RearmedStep(
        val next: WorkflowInstanceRecord,
        val submission: SessionRunSubmissionService.SubmissionResult,
    )

    /**
     * Shared tail of the two governed commands that re-arm a step as a new attempt ([resumeResearch] and
     * [retryFailedStep]): the step goes back to `ready`, the dependants that were blocked ONLY because of it go
     * back to `pending`, the run becomes `pending`, the instance is compare-and-set at [expectedRevision], the
     * per-step states and the read model are published and a durable run is queued under [operation] for [repoRoot].
     *
     * The successor attempt must already be registered by the caller. Nothing else of the run is touched: a
     * dependant blocked by another real failure keeps its state.
     */
    private fun rearmStepAndSubmit(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        instance: WorkflowInstanceRecord,
        definition: WorkflowPolicyDefinition,
        stepId: String,
        expectedRevision: Int,
        repoRoot: String,
        operation: String,
        missingStateMessage: String,
        retryExecution: OutcomeExecutionLedger.RetryExecution? = null,
    ): RearmedStep {
        val nextInstanceMap = instance.instance.toMutableMap()
        // Transitive dependants of the resumed step (breadth-first over the reverse dependsOn edges).
        val descendants = LinkedHashSet<String>()
        val frontier = ArrayDeque(listOf(stepId))
        while (frontier.isNotEmpty()) {
            val parent = frontier.removeFirst()
            definition.steps.filter { parent in it.dependsOn }.forEach { child ->
                if (descendants.add(child.id)) frontier.addLast(child.id)
            }
        }
        val storedStates = repository.findStepStates(scope, namespaceId, workflowId).associateBy { it.stepId }
        val resetIds = descendants.filter { id ->
            val state = storedStates[id]
            state?.status == WorkflowStatuses.BLOCKED && state.payload["rootStepId"] == stepId && state.payload["cause"] == "dependency_non_success"
        }.toSet()
        fun replaceResumedStatuses(raw: Any?): List<Map<String, Any?>> = (raw as? List<*>).orEmpty().mapNotNull { item ->
            val map = (item as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }?.toMutableMap() ?: return@mapNotNull null
            when (map["id"]) {
                stepId -> map["status"] = WorkflowStatuses.READY
                in resetIds -> map["status"] = WorkflowStatuses.PENDING
            }
            map
        }
        nextInstanceMap["steps"] = replaceResumedStatuses(nextInstanceMap["steps"])
        nextInstanceMap["status"] = WorkflowStatuses.PENDING
        val nextProjection = instance.projection.toMutableMap()
        nextProjection["steps"] = replaceResumedStatuses(nextProjection["steps"]).map { item ->
            if (retryExecution != null && item["id"] == stepId) {
                (item - setOf("startedAt", "completedAt", "durationMs", "routeDecision", "activation", "executed", "waitingQuestion", "poll")) +
                    ("executionId" to retryExecution.executionId)
            } else if (item["id"] == stepId) item - "poll" else item
        }
        retryExecution?.let { nextProjection["stepExecutions"] = it.stepExecutions }
        nextProjection["status"] = WorkflowStatuses.PENDING
        val next = instance.copy(revision = instance.revision + 1, instance = nextInstanceMap, projection = nextProjection)
        nextInstanceMap["revision"] = next.revision
        if (!repository.updateInstance(scope, namespaceId, workflowId, expectedRevision, next)) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        }
        val targetState = storedStates[stepId] ?: throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, missingStateMessage)
        val targetPayload = retryExecution?.let { mapOf("execution" to it.execution) } ?: (targetState.payload - setOf("completedAt", "poll"))
        repository.upsertStepState(scope, targetState.copy(status = WorkflowStatuses.READY, payload = targetPayload))
        resetIds.forEach { id -> storedStates[id]?.let { state -> repository.upsertStepState(scope, state.copy(status = WorkflowStatuses.PENDING, payload = state.payload - "completedAt")) } }
        val previousProjection = repository.findProjection(scope, namespaceId, workflowId)
        repository.publishProjection(scope, WorkflowProjectionRecord(
            namespaceId, workflowId, (nextProjection["schemaVersion"] as? String) ?: "2", 0,
            CanonicalHash.workflowProjectionHash(nextProjection), WorkflowStatuses.PENDING, nextProjection,
            nextInstanceMap, previousProjection?.governanceMode ?: "governed", previousProjection?.definitionVersion,
            previousProjection?.definitionHash, previousProjection?.relations, previousProjection?.controllerExecution, "active",
        ), null)
        val submission = sessionRunSubmissionService?.submit(scope, namespaceId, workflowId, repoRoot, operation, null)
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "The durable workflow runner is unavailable.")
        return RearmedStep(next, submission)
    }

    /**
     * The repository root a re-armed run is queued for. Same resolution as the other runner submissions; no
     * root means the run cannot be queued faithfully, so the whole (transactional) command is refused rather
     * than guessed. Callers resolve it BEFORE any write when they can, so a refusal leaves nothing behind.
     */
    private fun requireRepoRoot(namespaceId: String, actorId: String, message: String): String =
        agentOsProxyClient?.let { runCatching { it.resolveRepoRoot(namespaceId, actorId) }.getOrNull() }?.takeIf { it.isNotBlank() }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, message)

    /**
     * Governed retry of a FAILED agent or code step. An agent reruns in the same case as a
     * new attempt `N+1` that carries the original brief, the previous attempt's result and the optional
     * [additionalContext] (0 to [MAX_RETRY_CONTEXT_LENGTH] characters). The rest of the run then continues normally.
     *
     * This is a governed exception to the terminal seal (see [assertNotSealed]): only a run whose status is
     * `failed` can be reopened (the sequencer only marks a run `failed` once nothing else can progress), never a
     * `completed` or `cancelled` one, and never a run that is still active. It is fenced on the instance revision,
     * idempotent on [idempotencyKey], audited by the router's `failed-step-retry` evidence, and refused for
     * human steps and parent-Run fragments. Code retries audit the prior failure and do not create an agent attempt.
     * Retained occupancies without trusted acquisition evidence are not released. Outcome-managed retries open a new execution in the same cycle,
     * without consuming correction budget. Context overflow requires a sub-case retry. The predecessor attempt
     * and its evidence are never rewritten.
     *
     * Every validation and the repository root resolution happen BEFORE the first write; the writes then run in
     * this single transaction (evidence, successor, occupation transfer, instance CAS), so any refusal rolls all of
     * them back.
     */
    @Transactional
    fun retryFailedStep(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        expectedRevision: Int,
        additionalContext: String?,
        actorId: String,
        idempotencyKey: String,
        channel: String = RetryChannels.COCKPIT,
    ): WorkflowHttpResult {
        val normalized = additionalContext.orEmpty().trim()
        val idempotency = idempotencyRepository ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Failed-step retry idempotency store is unavailable.")
        val mapper = objectMapper ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Failed-step retry serialization is unavailable.")
        // Scoped to the exact tenant/namespace/workflow/step so a client key can never alias another run.
        val scopedKey = "failed-step-retry:${scope.workstreamId}:$namespaceId:$workflowId:$stepId:$idempotencyKey"
        val requestHash = CanonicalHash.sha256Hex(
            mapper.writeValueAsString(
                linkedMapOf(
                    "workflowId" to workflowId,
                    "namespaceId" to namespaceId,
                    "stepId" to stepId,
                    "expectedRevision" to expectedRevision,
                    "additionalContext" to normalized,
                    "actorId" to actorId,
                ),
            ),
        )
        idempotency.find(scope, scopedKey)?.let { cached ->
            if (cached.requestHash != requestHash) throw IdempotencyKeyCollisionException()
            val response = mapper.readValue(cached.responsePayload, Map::class.java).entries.associate { it.key.toString() to it.value }
            return WorkflowHttpResult(200, response + ("idempotent" to true))
        }
        if (normalized.length > MAX_RETRY_CONTEXT_LENGTH) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "additionalContext must not exceed $MAX_RETRY_CONTEXT_LENGTH characters.")
        }
        val instance = activeInstance(scope, namespaceId, workflowId)
        requireNotSealedForRetry(instance)
        val (definition, step) = requireRetryableFailedStep(scope, stepId, expectedRevision, instance)
        if (step.responsibility.kind == ResponsibilityKind.CODE) {
            val response = retryFailedCodeStep(scope, namespaceId, workflowId, instance, definition, step, expectedRevision, normalized, actorId, channel)
            idempotency.save(scope, scopedKey, requestHash, mapper.writeValueAsString(response))
            sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to response["revision"]))
            return WorkflowHttpResult(201, response)
        }
        val predecessor = requireRetryableAgentAttempt(scope, namespaceId, workflowId, instance, step)
        if (predecessor.failureCode == VerdictDeriver.CONTEXT_TOO_LARGE) {
            throw WorkflowException(
                WorkflowErrorCodes.ACTION_NOT_ALLOWED,
                "A step that failed with CONTEXT_TOO_LARGE cannot be retried in the same case; use the sub-case retry.",
                statusCode = 409,
            )
        }
        val previousResult = previousResultOf(scope, namespaceId, workflowId, stepId, predecessor)
        // A pure read, resolved before any write: an unresolvable root refuses the retry with nothing to undo.
        // The rerun resolves its repository as the run owner when one is recorded, else as the requesting actor.
        val repoRoot = requireRepoRoot(namespaceId, instance.runOwner() ?: actorId, "The namespace repository root could not be resolved; the retry was not queued.")
        val retryExecution = OutcomeExecutionLedger.allocateRetry(instance.projection, workflowId, stepId)
        val successorId = (needsResearchRouter ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Failed-step retry is unavailable."))
            .retryFailed(
                scope, namespaceId, workflowId, step, predecessor, previousResult, normalized, actorId,
                stepExecutionId = retryExecution?.executionId,
            )
        val rearmed = rearmStepAndSubmit(
            scope, namespaceId, workflowId, instance, definition, stepId, expectedRevision, repoRoot,
            operation = "retry-failed-step:$successorId",
            missingStateMessage = "The failed step state is missing.",
            retryExecution = retryExecution,
        )
        val next = rearmed.next
        val submission = rearmed.submission
        val response = mapOf(
            "workflowId" to workflowId,
            "stepId" to stepId,
            "stepKind" to "agent",
            "attemptId" to successorId,
            "previousAttemptId" to predecessor.attemptId,
            "attemptNumber" to predecessor.attemptNumber + 1,
            "revision" to next.revision,
            "idempotent" to false,
            "submissionId" to submission.submissionId,
            "queued" to submission.queued,
        ) + (retryExecution?.let { mapOf("executionId" to it.executionId) } ?: emptyMap())
        idempotency.save(scope, scopedKey, requestHash, mapper.writeValueAsString(response))
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to next.revision))
        return WorkflowHttpResult(201, response)
    }

    private fun durableExecutionId(stepStates: List<WorkflowStepStateRecord>, stepId: String): Any? =
        (stepStates.firstOrNull { it.stepId == stepId }?.payload?.get("execution") as? Map<*, *>)?.get("executionId")

    private fun latestFailure(evidence: List<WorkflowEvidenceItem>, stepId: String, executionId: Any?): WorkflowEvidenceItem? =
        evidence.lastOrNull {
            it.stepId == stepId && it.kind == "session-step" && it.outcome == WorkflowStatuses.FAILED &&
                it.source?.get("kind") == "factory-session-sequencer" && (executionId == null || it.facts["executionId"] == executionId)
        }

    private fun retryFailureCode(failure: WorkflowEvidenceItem?): String? =
        (failure?.facts?.get("code") as? String)?.takeUnless { it in ORACLE_GATED_CODES }

    private fun codeRetryRefusal(
        instance: WorkflowInstanceRecord,
        step: WorkflowStepDefinition,
        stepStates: List<WorkflowStepStateRecord>,
        evidence: List<WorkflowEvidenceItem>,
    ): Pair<String, String>? {
        correctionHalt(instance)?.let { return WorkflowErrorCodes.ACTION_NOT_ALLOWED to it }
        if (step.responsibility.name == PREPARE_WORK_BRANCH) {
            return WorkflowErrorCodes.ACTION_NOT_ALLOWED to "Branch preparation cannot be retried on its own."
        }
        if (stepStates.none { it.stepId == step.id && it.status == WorkflowStatuses.FAILED }) {
            return WorkflowErrorCodes.INTERACTION_STALE to "The failed step state is missing or stale."
        }
        val durable = if (instance.projection.containsKey("stepExecutions")) {
            val current = durableExecutionId(stepStates, step.id)
            val ledger = OutcomeExecutionLedger.history(instance.projection).lastOrNull { it["stepId"] == step.id }?.get("executionId")
            if (current == null || current != ledger) {
                return WorkflowErrorCodes.INTERACTION_STALE to "The execution ledger of the step is inconsistent."
            }
            current
        } else null
        val failure = latestFailure(evidence, step.id, durable)
            ?: return WorkflowErrorCodes.INTERACTION_STALE to "No failure of the current execution of the step is recorded."
        val code = retryFailureCode(failure)
        return when {
            code == null -> WorkflowErrorCodes.ACTION_NOT_ALLOWED to "A step failed by an automatic oracle cannot be retried on its own."
            (code == "CI_CHECKS_FAILED" || code == "PR_MERGE_CONFLICT") && step.outcomeTransitions?.fail?.action == "return" ->
                WorkflowErrorCodes.ACTION_NOT_ALLOWED to "A red CI or conflict verdict routed by fail.return is never retried manually."
            else -> null
        }
    }

    private fun trustedOccupancy(item: WorkflowEvidenceItem): Boolean =
        item.kind == CapabilityExecutionService.WORKTREE_OCCUPANCY_EVIDENCE_KIND && item.outcome == "acquired" &&
            item.source?.get("kind") == "factory-code-occupancy" && item.facts["ownerKind"] == "code" &&
            (item.facts["ownerId"] as? String)?.startsWith("code:") == true &&
            item.facts["generation"] is Number && item.facts["resourceIdentity"] is String

    private fun retryFailedCodeStep(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        instance: WorkflowInstanceRecord,
        definition: WorkflowPolicyDefinition,
        step: WorkflowStepDefinition,
        expectedRevision: Int,
        normalized: String,
        actorId: String,
        channel: String,
    ): Map<String, Any?> {
        if (normalized.isNotEmpty()) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "additionalContext is not accepted for a code step.")
        }
        val stepId = step.id
        val stepStates = repository.findStepStates(scope, namespaceId, workflowId)
        val evidence = evidenceRepository.list(scope, namespaceId, workflowId, stepId)
        codeRetryRefusal(instance, step, stepStates, evidence)?.let { (code, message) ->
            throw WorkflowException(code, message, statusCode = 409)
        }
        val repoRoot = requireRepoRoot(namespaceId, instance.runOwner() ?: actorId, "The namespace repository root could not be resolved; the retry was not queued.")
        val retryExecution = OutcomeExecutionLedger.allocateRetry(instance.projection, workflowId, stepId)
        val durable = retryExecution?.execution?.get("retryOfExecutionId")
        val failure = checkNotNull(latestFailure(evidence, stepId, durable))
        val failureCode = checkNotNull(retryFailureCode(failure))
        val auditKind = NeedsResearchRouter.FAILED_STEP_RETRY_EVIDENCE_KIND
        val auditSource = "factory-failed-step-retry"
        val ordinal = retryExecution?.executionId ?: (1 + evidence.count {
            it.stepId == stepId && it.kind == auditKind && it.source?.get("kind") == auditSource && it.facts["stepKind"] == "code"
        })
        val occupancy = evidence.lastOrNull {
            it.stepId == stepId && trustedOccupancy(it) && (durable == null || it.facts["executionId"] == durable)
        }
        val reconciliation = occupancy?.let {
            val service = worktreeExecutionOccupancyService
                ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "The worktree occupancy service is unavailable.")
            val ownerId = it.facts["ownerId"] as String
            val identity = it.facts["resourceIdentity"] as String
            val generation = (it.facts["generation"] as Number).toLong()
            mapOf(
                "ownerId" to ownerId, "generation" to generation, "resourceIdentity" to identity,
                "released" to service.releaseCodeOwnerInCurrentTransaction(scope, identity, ownerId, generation),
                "authorizedBy" to actorId, "channel" to channel, "reason" to "RETRY_AUTHORIZED_BY_CALLER",
                "humanAttested" to false, "quiescenceProven" to false,
            )
        }
        val audit = WorkflowEvidenceItem(
            evidenceId = UUID.randomUUID().toString(), namespaceId = namespaceId, workflowId = workflowId,
            stepId = stepId, kind = auditKind, outcome = "accepted",
            source = mapOf("kind" to auditSource, "actorId" to actorId, "channel" to channel),
            facts = mapOf(
                "stepKind" to "code", "previousFailureCode" to failureCode, "previousFailureEvidenceId" to failure.evidenceId,
                "stepExecutionId" to retryExecution?.executionId, "retryOfExecutionId" to durable,
                "occupancyReconciliation" to reconciliation,
            ).filterValues { it != null },
            idempotencyKey = "failed-step-retry:code:$workflowId:$stepId:$ordinal", createdAt = null,
        )
        val recorded = when (val result = evidenceRepository.append(scope, namespaceId, workflowId, audit)) {
            is EvidenceAppendResult.Created -> result.item
            is EvidenceAppendResult.Idempotent -> result.item
            is EvidenceAppendResult.Collision -> throw IdempotencyKeyCollisionException()
        }
        val rearmed = rearmStepAndSubmit(
            scope, namespaceId, workflowId, instance, definition, stepId, expectedRevision, repoRoot,
            operation = "retry-failed-code-step:${recorded.evidenceId}",
            missingStateMessage = "The failed step state is missing.", retryExecution = retryExecution,
        )
        return mapOf(
            "workflowId" to workflowId, "stepId" to stepId, "stepKind" to "code", "previousFailureCode" to failureCode,
            "revision" to rearmed.next.revision, "idempotent" to false, "submissionId" to rearmed.submission.submissionId,
            "queued" to rearmed.submission.queued, "executionId" to retryExecution?.executionId,
        ).filterValues { it != null }
    }

    private fun pinnedExecutionOf(attempt: DurableAgentAttempt): Any? = attempt.contextEnvelope?.let {
        runCatching { AttemptContextEnvelope.fromJson(it).inputs["stepExecutionId"] }.getOrNull()
    }

    /** The reason a human correction decision halted the run, or null when the correction is neither exhausted nor stopped. */
    private fun correctionHalt(instance: WorkflowInstanceRecord): String? =
        when ((instance.projection["correction"] as? Map<*, *>)?.get("status")) {
            "waiting_human" -> CORRECTION_BUDGET_EXHAUSTED
            "stopped" -> CORRECTION_STOPPED
            else -> null
        }

    private fun outcomeRetryRefusal(
        instance: WorkflowInstanceRecord,
        step: WorkflowStepDefinition,
        attempt: DurableAgentAttempt,
        stepStates: List<WorkflowStepStateRecord>,
    ): Pair<String, String>? {
        correctionHalt(instance)?.let { return WorkflowErrorCodes.ACTION_NOT_ALLOWED to it }
        if (attempt.brief == null || attempt.contextEnvelope == null) {
            return WorkflowErrorCodes.INTERACTION_STALE to "The predecessor attempt has no frozen context and cannot be retried."
        }
        val durable = (stepStates.firstOrNull { it.stepId == step.id }?.payload?.get("execution") as? Map<*, *>)?.get("executionId")
        val ledger = OutcomeExecutionLedger.history(instance.projection).lastOrNull { it["stepId"] == step.id }?.get("executionId")
        return when {
            durable == null || durable != ledger -> WorkflowErrorCodes.INTERACTION_STALE to "The execution ledger of the step is inconsistent."
            attempt.status != AgentAttemptStatus.FAILED && attempt.status != AgentAttemptStatus.INDETERMINATE ->
                WorkflowErrorCodes.ACTION_NOT_ALLOWED to "Only a failed or indeterminate attempt can be retried on an outcome-managed run."
            pinnedExecutionOf(attempt) != durable ->
                WorkflowErrorCodes.INTERACTION_STALE to "The latest attempt does not belong to the current execution of the step."
            attempt.failureCode == "FACTORY_STEP_RESULT_FAILED" && step.outcomeTransitions?.fail?.action == "return" ->
                WorkflowErrorCodes.ACTION_NOT_ALLOWED to "A business FAIL routed by fail.return is never retried manually."
            else -> null
        }
    }

    private fun requireNotSealedForRetry(instance: WorkflowInstanceRecord) {
        val status = instance.instance["status"]
        if (status == WorkflowStatuses.COMPLETED || status == WorkflowStatuses.CANCELLED) assertNotSealed(instance)
    }

    private fun requireRetryableFailedStep(
        scope: TenantScope,
        stepId: String,
        expectedRevision: Int,
        instance: WorkflowInstanceRecord,
    ): Pair<WorkflowPolicyDefinition, WorkflowStepDefinition> {
        // The governed exception: ONLY a `failed` run is reopened by this command. `completed` and `cancelled`
        // stay sealed (WORKFLOW_SEALED); a run that is still active is refused, because re-arming a step in the
        // middle of a live run would overwrite its status and queue a second concurrent execution.
        val runStatus = instance.instance["status"] as? String
        val outcomeManaged = instance.projection.containsKey("stepExecutions")
        if (outcomeManaged && runStatus !in setOf(WorkflowStatuses.COMPLETED, WorkflowStatuses.CANCELLED)) {
            correctionHalt(instance)?.let { throw WorkflowException(WorkflowErrorCodes.ACTION_NOT_ALLOWED, it, statusCode = 409) }
        }
        when {
            runStatus == WorkflowStatuses.FAILED -> Unit
            WorkflowStatuses.isTerminal(runStatus) -> assertNotSealed(instance)
            else -> throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "Only a failed run can have a step retried.")
        }
        if (instance.revision != expectedRevision) throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        val definition = resolveDefinition(scope, instance)
        val step = definition.steps.firstOrNull { it.id == stepId }
            ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Unknown stepId.")
        if (parentRunIdOf(instance) != null) {
            throw workflowException(WorkflowErrorCodes.ACTION_NOT_ALLOWED, "A step of a parent Run fragment cannot be retried on its own.")
        }
        if (instance.toSnapshot().stepStatus(stepId) != WorkflowStatuses.FAILED) {
            throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "Only a failed step can be retried.")
        }
        if (step.responsibility.kind == ResponsibilityKind.HUMAN) {
            throw workflowException(WorkflowErrorCodes.ACTION_NOT_ALLOWED, "Only a failed agent or code step can be retried.")
        }
        return definition to step
    }

    private fun requireRetryableFailedAgentStep(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        expectedRevision: Int,
        instance: WorkflowInstanceRecord,
    ): Triple<WorkflowPolicyDefinition, WorkflowStepDefinition, DurableAgentAttempt> {
        val (definition, step) = requireRetryableFailedStep(scope, stepId, expectedRevision, instance)
        if (step.responsibility.kind != ResponsibilityKind.AGENT) {
            throw workflowException(WorkflowErrorCodes.ACTION_NOT_ALLOWED, "Only a failed agent step can be retried.")
        }
        return Triple(definition, step, requireRetryableAgentAttempt(scope, namespaceId, workflowId, instance, step))
    }

    private fun requireRetryableAgentAttempt(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        instance: WorkflowInstanceRecord,
        step: WorkflowStepDefinition,
    ): DurableAgentAttempt {
        val predecessor = durableAgentAttemptService?.findLatestForStep(scope, namespaceId, workflowId, step.id)
            ?: throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "No durable predecessor attempt is available.")
        if (!predecessor.status.terminal || predecessor.status == AgentAttemptStatus.SUPERSEDED) {
            throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "The latest attempt of the step is not finished.")
        }
        // The retry replays the frozen brief/envelope pair of its predecessor (replay integrity); a legacy attempt
        // without that pair cannot be retried faithfully and is never silently re-derived.
        if (instance.projection.containsKey("stepExecutions")) {
            outcomeRetryRefusal(instance, step, predecessor, repository.findStepStates(scope, namespaceId, workflowId))?.let { (code, message) ->
                throw WorkflowException(code, message, statusCode = 409)
            }
        } else if (predecessor.brief == null || predecessor.contextEnvelope == null) {
            throw workflowException(WorkflowErrorCodes.INTERACTION_STALE, "The predecessor attempt has no frozen context and cannot be retried.")
        }
        return predecessor
    }

    private fun trustedSubCaseRetryMarker(evidence: List<WorkflowEvidenceItem>, stepId: String): WorkflowEvidenceItem? =
        evidence.firstOrNull {
            it.stepId == stepId && it.kind == NeedsResearchRouter.SUB_CASE_RETRY_EVIDENCE_KIND &&
                it.source?.get("kind") == NeedsResearchRouter.SUB_CASE_RETRY_SOURCE_KIND
        }

    /** Rearms a context-overflow failure once, with a fresh conversation in a child of the existing root case. */
    @Transactional
    fun retryFailedStepInSubCase(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        expectedRevision: Int,
        additionalContext: String?,
        actorId: String,
        idempotencyKey: String,
        @Suppress("UNUSED_PARAMETER") channel: String = RetryChannels.COCKPIT,
    ): WorkflowHttpResult {
        val normalized = additionalContext.orEmpty().trim()
        val idempotency = idempotencyRepository ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Sub-case retry idempotency store is unavailable.")
        val mapper = objectMapper ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Sub-case retry serialization is unavailable.")
        val scopedKey = "sub-case-retry:${scope.workstreamId}:$namespaceId:$workflowId:$stepId:$idempotencyKey"
        val requestHash = CanonicalHash.sha256Hex(
            mapper.writeValueAsString(
                linkedMapOf(
                    "workflowId" to workflowId,
                    "namespaceId" to namespaceId,
                    "stepId" to stepId,
                    "expectedRevision" to expectedRevision,
                    "additionalContext" to normalized,
                    "actorId" to actorId,
                ),
            ),
        )
        idempotency.find(scope, scopedKey)?.let { cached ->
            if (cached.requestHash != requestHash) throw IdempotencyKeyCollisionException()
            val response = mapper.readValue(cached.responsePayload, Map::class.java).entries.associate { it.key.toString() to it.value }
            return WorkflowHttpResult(200, response + ("idempotent" to true))
        }
        if (normalized.length > MAX_RETRY_CONTEXT_LENGTH) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "additionalContext must not exceed $MAX_RETRY_CONTEXT_LENGTH characters.")
        }
        val instance = activeInstance(scope, namespaceId, workflowId)
        requireNotSealedForRetry(instance)
        fun refuse(reason: String, attemptId: String?, rootStatus: String? = null): Nothing {
            logger.warn { "Sub-case recovery refused: workflow=$workflowId step=$stepId attempt=$attemptId reason=$reason" }
            val details = if (rootStatus == null) mapOf("reason" to reason) else mapOf("reason" to reason, "rootStatus" to rootStatus)
            throw workflowException(WorkflowErrorCodes.SUB_CASE_RECOVERY_REFUSED, "Sub-case recovery refused; manual intervention is required.", details)
        }
        trustedSubCaseRetryMarker(evidenceRepository.list(scope, namespaceId, workflowId, stepId), stepId)?.let {
            refuse("ALREADY_RECOVERED", it.facts["attemptId"] as? String)
        }
        val (definition, step, predecessor) = requireRetryableFailedAgentStep(scope, namespaceId, workflowId, stepId, expectedRevision, instance)
        if (predecessor.status != AgentAttemptStatus.FAILED || predecessor.failureCode != VerdictDeriver.CONTEXT_TOO_LARGE) {
            // The request is valid, but the predecessor's state conflicts with sub-case retry.
            throw WorkflowException(
                WorkflowErrorCodes.ACTION_NOT_ALLOWED,
                "Only a step that failed with CONTEXT_TOO_LARGE can be retried in a new sub-case.",
                statusCode = 409,
            )
        }
        val root = predecessor.rootCaseId?.takeIf { it.isNotBlank() } ?: refuse("NO_ROOT_CASE", predecessor.attemptId)
        predecessor.environmentRef?.let { ref ->
            val environments = workEnvironmentRepository ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "The work environment repository is unavailable.")
            val environment = environments.findByEnvironmentId(scope, ref)
            if (environment == null || environment.lifecycleState != WorkEnvironmentState.READY) {
                refuse("ENVIRONMENT_NOT_READY", predecessor.attemptId)
            }
            if (environment.revision != predecessor.expectedEnvironmentRevision) {
                refuse("ENVIRONMENT_REVISION_MISMATCH", predecessor.attemptId)
            }
        }
        // A pure read, resolved before any write: an unresolvable root refuses the retry with nothing to undo.
        // The rerun resolves its repository as the run owner when one is recorded, else as the requesting actor.
        val runOwner = instance.runOwner() ?: actorId
        val repoRoot = requireRepoRoot(namespaceId, runOwner, "The namespace repository root could not be resolved; the retry was not queued.")
        val rootStatus = agentOsExecutionAdapter?.caseStatus(root, runOwner) ?: refuse("ROOT_STATUS_UNAVAILABLE", predecessor.attemptId)
        if (rootStatus != "IDLE") refuse("ROOT_NOT_IDLE", predecessor.attemptId, rootStatus)
        val retryExecution = OutcomeExecutionLedger.allocateRetry(instance.projection, workflowId, stepId)
        val previousResult = previousResultOf(scope, namespaceId, workflowId, stepId, predecessor)
        val retry = (needsResearchRouter ?: throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "Sub-case retry is unavailable."))
            .retryFailedInSubCase(
                scope, namespaceId, workflowId, step, predecessor, previousResult, normalized, actorId,
                stepExecutionId = retryExecution?.executionId,
            )
        val rearmed = rearmStepAndSubmit(
            scope, namespaceId, workflowId, instance, definition, stepId, expectedRevision, repoRoot,
            operation = "retry-sub-case:${retry.attemptId}",
            missingStateMessage = "The failed step state is missing.",
            retryExecution = retryExecution,
        )
        val response = mapOf(
            "workflowId" to workflowId,
            "stepId" to stepId,
            "attemptId" to retry.attemptId,
            "previousAttemptId" to predecessor.attemptId,
            "attemptNumber" to predecessor.attemptNumber + 1,
            "caseId" to retry.caseId,
            "previousCaseId" to retry.previousCaseId,
            "rootCaseId" to retry.rootCaseId,
            "revision" to rearmed.next.revision,
            "idempotent" to false,
            "submissionId" to rearmed.submission.submissionId,
            "queued" to rearmed.submission.queued,
        ) + (retryExecution?.let { mapOf("executionId" to it.executionId) } ?: emptyMap())
        idempotency.save(scope, scopedKey, requestHash, mapper.writeValueAsString(response))
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to rearmed.next.revision))
        return WorkflowHttpResult(201, response)
    }

    /**
     * What can be said about the result of the failed [predecessor]: the accepted structured result first, then
     * the failure code and message of its last `agent-result` evidence, else nothing (the brief then says that the
     * previous result could not be retrieved). Read-only: nothing is rewritten.
     */
    private fun previousResultOf(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        predecessor: DurableAgentAttempt,
    ): FailedAttemptSummary {
        val accepted = agentStepResultService?.acceptedResult(scope, namespaceId, workflowId, stepId, predecessor.attemptId)
        if (accepted != null) {
            return FailedAttemptSummary(accepted.resultId, predecessor.failureCode, accepted.summary, accepted.findings)
        }
        val evidence = evidenceRepository.list(scope, namespaceId, workflowId, stepId)
            .lastOrNull { it.kind == CapabilityExecutionService.AGENT_RESULT_EVIDENCE_KIND && it.facts["attemptId"] == predecessor.attemptId }
        val code = (evidence?.facts?.get("code") as? String) ?: predecessor.failureCode
        val message = (evidence?.facts?.get("message") as? String) ?: (evidence?.facts?.get("reason") as? String)
        val summary = listOfNotNull(code, message).joinToString(": ").takeIf { it.isNotBlank() }
        return FailedAttemptSummary(resultId = null, failureCode = code, summary = summary)
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    /**
     * Recovers a soft-deleted (`removed`) projection/instance back to the
     * `active` LIFECYCLE state.
     *
     * This is strictly a lifecycle (soft-delete recovery) operation, ORTHOGONAL
     * to the run-status seal (Phase 10): it never reopens a terminal run. A
     * restored workflow whose overall run status is `completed` / `failed` /
     * `cancelled` stays sealed — any subsequent transition is still rejected
     * with `WORKFLOW_SEALED` by [assertNotSealed]. Resuming the requirement
     * requires a NEW workflow linked to the sealed predecessor.
     */
    @Transactional
    fun restore(scope: TenantScope, namespaceId: String, workflowId: String): WorkflowHttpResult {
        val projection = repository.findProjection(scope, namespaceId, workflowId)
        if (projection == null) {
            val instance = repository.findInstance(scope, namespaceId, workflowId) ?: throw workflowException(WorkflowErrorCodes.WORKFLOW_NOT_FOUND)
            if (!repository.setInstanceStatus(scope, namespaceId, workflowId, "removed", "active")) {
                throw workflowException(WorkflowErrorCodes.INVALID_LIFECYCLE_TRANSITION)
            }
            sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to instance.revision), WorkflowProjectionEvents.RESTORED)
            return WorkflowHttpResult(200, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "state" to "active", "revision" to instance.revision))
        }
        if (projection.lifecycleState != "removed") throw workflowException(WorkflowErrorCodes.INVALID_LIFECYCLE_TRANSITION)
        if (!repository.setProjectionLifecycle(scope, namespaceId, workflowId, listOf("removed"), "active")) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The projection lifecycle was changed concurrently.")
        }
        sseHub.publish(
            scope,
            namespaceId,
            mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to projection.revision),
            WorkflowProjectionEvents.RESTORED,
        )
        return WorkflowHttpResult(
            200,
            mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "state" to "active", "revision" to projection.revision),
        )
    }

    /**
     * Renames a run: sets the display title of its projection. Pure display metadata: it never touches the governed
     * instance (so the sequencer's optimistic locking and the terminal seal are unaffected) and is allowed on a
     * terminal run. A removed or purged run cannot be renamed.
     */
    @Transactional
    fun renameWorkflow(scope: TenantScope, namespaceId: String, workflowId: String, title: String): WorkflowHttpResult {
        val normalized = title.trim()
        if (normalized.isEmpty() || normalized.length > MAX_RUN_TITLE_LENGTH) {
            throw workflowException(WorkflowErrorCodes.INVALID_REQUEST, "title must contain 1 to $MAX_RUN_TITLE_LENGTH characters.")
        }
        val projection = repository.findProjection(scope, namespaceId, workflowId)
            ?: throw workflowException(WorkflowErrorCodes.WORKFLOW_NOT_FOUND)
        if (projection.lifecycleState != "active") throw workflowException(WorkflowErrorCodes.INVALID_LIFECYCLE_TRANSITION)
        if (!repository.setProjectionDisplayTitle(scope, namespaceId, workflowId, normalized)) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The projection lifecycle was changed concurrently.")
        }
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to projection.revision))
        return WorkflowHttpResult(200, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "title" to normalized))
    }

    @Transactional
    fun remove(scope: TenantScope, namespaceId: String, workflowId: String): WorkflowHttpResult {
        val projection = repository.findProjection(scope, namespaceId, workflowId)
            ?: throw workflowException(WorkflowErrorCodes.WORKFLOW_NOT_FOUND)
        if (projection.lifecycleState != "active") throw workflowException(WorkflowErrorCodes.INVALID_LIFECYCLE_TRANSITION)
        if (!repository.setProjectionLifecycle(scope, namespaceId, workflowId, listOf("active"), "removed")) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The projection lifecycle was changed concurrently.")
        }
        repository.setInstanceStatus(scope, namespaceId, workflowId, "active", "removed")
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to projection.revision), WorkflowProjectionEvents.REMOVED)
        return WorkflowHttpResult(200, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "state" to "removed"))
    }

    @Transactional
    fun purge(scope: TenantScope, namespaceId: String, workflowId: String): WorkflowHttpResult {
        val projection = repository.findProjection(scope, namespaceId, workflowId)
            ?: throw workflowException(WorkflowErrorCodes.WORKFLOW_NOT_FOUND)
        if (projection.lifecycleState != "removed") throw workflowException(WorkflowErrorCodes.INVALID_LIFECYCLE_TRANSITION)
        if (!repository.setProjectionLifecycle(scope, namespaceId, workflowId, listOf("removed"), "purged")) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The projection lifecycle was changed concurrently.")
        }
        repository.deleteInstance(scope, namespaceId, workflowId)
        sseHub.publish(scope, namespaceId, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "revision" to projection.revision), WorkflowProjectionEvents.PURGED)
        return WorkflowHttpResult(200, mapOf("workflowId" to workflowId, "namespaceId" to namespaceId, "state" to "purged"))
    }

    // ------------------------------------------------------------------
    // Metrics
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    fun timing(scope: TenantScope, namespaceId: String, workflowId: String): Map<String, Any?> {
        val instance = repository.findInstance(scope, namespaceId, workflowId)
        if (instance == null && repository.findProjection(scope, namespaceId, workflowId) == null) {
            throw workflowException(WorkflowErrorCodes.WORKFLOW_NOT_FOUND)
        }
        val timestamps = repository.listTransitionTimestamps(scope, namespaceId, workflowId)
        val startedAt = timestamps.firstOrNull()
        val complete = timestamps.isNotEmpty()
        return mapOf(
            "workflowId" to workflowId,
            "namespaceId" to namespaceId,
            "activeMs" to 0L,
            "waitingHumanMs" to 0L,
            "blockedMs" to 0L,
            "attempts" to timestamps.size,
            "startedAt" to startedAt,
            "firstCompletedAt" to null,
            "lastCompletedAt" to null,
            "complete" to complete,
            "incompleteReasons" to if (complete) emptyList<String>() else listOf("no_transitions"),
        )
    }

    @Transactional(readOnly = true)
    fun retries(scope: TenantScope, namespaceId: String, workflowId: String): Map<String, Any?> {
        activeInstance(scope, namespaceId, workflowId)
        val interactions = interactionRepository.list(scope, namespaceId, workflowId, openOnly = false)
        val retryInteractions = interactions.filter { it.interactionType == "retry" }
        return mapOf(
            "workflowId" to workflowId,
            "namespaceId" to namespaceId,
            "retries" to retryInteractions.size,
            "blockedSteps" to emptyList<String>(),
            "openRetryInteractions" to retryInteractions.count { it.status == "waiting" },
        )
    }

    @Transactional(readOnly = true)
    fun metrics(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        scopeName: String,
        actorId: String,
        includeCaseCosts: Boolean = false,
    ): Map<String, Any?> {
        val timing = timing(scope, namespaceId, workflowId)
        val retries = retries(scope, namespaceId, workflowId)
        val evidence = evidenceRepository.list(scope, namespaceId, workflowId)
        val interactions = interactionRepository.list(scope, namespaceId, workflowId, openOnly = false)
        val realCost = aggregateRealCost(scope, namespaceId, workflowId, actorId)
        val usage = when (val cases = resolveUsageCases(scope, namespaceId, workflowId)) {
            is UsageCases.Cases -> runCatching {
                agentOsProxyClient?.getCumulativeUsage(cases.ids, actorId, includeCaseCosts)
            }.getOrNull()
            UsageCases.Unavailable -> null
            UsageCases.NoCase -> CumulativeUsageDto(
                cost = 0.0,
                unknownCostCount = 0L,
                totalTokens = 0L,
                inputTokens = 0L,
                outputTokens = 0L,
                cacheReadTokens = 0L,
                cacheWriteTokens = 0L,
                liveTokens = 0L,
                byCaseId = if (includeCaseCosts) emptyMap() else null,
            )
        }
        val cumulativeCost = realCost.toJson() + mapOf(
            "cost" to usage?.cost,
            "liveTokens" to usage?.liveTokens,
            "unknownCostCount" to usage?.unknownCostCount,
            "totalTokens" to usage?.totalTokens,
            "inputTokens" to usage?.inputTokens,
            "outputTokens" to usage?.outputTokens,
            "cacheReadTokens" to usage?.cacheReadTokens,
            "cacheWriteTokens" to usage?.cacheWriteTokens,
        )
        return mapOf(
            "namespaceId" to namespaceId,
            "workflowId" to workflowId,
            "scope" to scopeName,
            "observedAt" to nowIso(),
            "timing" to timing,
            "retries" to retries,
            "evidenceCount" to evidence.size,
            "interactionCount" to interactions.size,
            "realCost" to cumulativeCost,
        ) + if (includeCaseCosts) {
            mapOf("caseCosts" to usage?.byCaseId?.mapValues { (_, entry) ->
                mapOf(
                    "cost" to entry.cost,
                    "unknownCostCount" to entry.unknownCostCount,
                    "totalTokens" to entry.totalTokens,
                    "inputTokens" to entry.inputTokens,
                    "outputTokens" to entry.outputTokens,
                    "cacheReadTokens" to entry.cacheReadTokens,
                    "cacheWriteTokens" to entry.cacheWriteTokens,
                    "liveTokens" to entry.liveTokens,
                )
            })
        } else {
            emptyMap()
        }
    }

    private sealed interface UsageCases {
        data class Cases(val ids: List<String>, val familyKeys: Set<String>) : UsageCases
        data object NoCase : UsageCases
        data object Unavailable : UsageCases
    }

    /**
     * Case ids whose AgentOS trees make up the lifetime usage of THIS workflow only, shared by [metrics] and
     * [usageSummary].
     *
     * Unlike [resolveWorkflowCaseIds] (cost controls, which may legitimately act on the shared
     * controller case), analytics must not include a case the workflow does not own: AgentOS aggregates
     * the whole descendant tree of every id it receives and drops ids that have an ancestor in the set.
     * The controller case is therefore unsafe here:
     *  - a fragment of a parent Run has the Run's shared root case as controller case, and every fragment's
     *    step case is a child of that root, so including it would count every sibling fragment;
     *  - a caller-supplied controller case (create-run `caseId`) is not workflow-owned either.
     *
     * Family semantics (see CapabilityExecutionService.resolveCaseFamily): the entry step of a standalone
     * workflow runs in the root case (which parents the other step cases), and a Run fragment's steps each
     * run in their own case. The durable attempts' own case ids are thus exactly the workflow-owned roots;
     * retries share their predecessor's case and are deduplicated, except sub-case recovery, whose new case is
     * a child of the root and is aggregated through it. The controller case is used only when no
     * durable attempt exists yet (legacy/polling path) and the workflow is not a Run fragment.
     *
     * Results: [UsageCases.Cases] with the case ids and their family keys (the attempts' `rootCaseId`, else the
     * case id itself, used by [usageSummary] to keep overlapping case trees in one AgentOS request and as the unit
     * that failure isolation never splits);
     * [UsageCases.Unavailable] for a Run fragment without attempts; [UsageCases.NoCase] for a true zero.
     */
    private fun resolveUsageCases(scope: TenantScope, namespaceId: String, workflowId: String): UsageCases {
        val attempts = durableAgentAttemptService?.findByWorkflow(scope, namespaceId, workflowId).orEmpty()
        val ids = attempts.map { it.caseId }.filter { it.isNotBlank() }.distinct()
        if (ids.isNotEmpty()) return UsageCases.Cases(ids, attempts.mapNotNull { a ->
            a.caseId.takeIf { it.isNotBlank() }?.let { a.rootCaseId?.takeIf(String::isNotBlank) ?: it }
        }.toSet())
        val instance = repository.findInstance(scope, namespaceId, workflowId)
        if (instance?.let(::isParentRunFragment) == true) return UsageCases.Unavailable
        val id = ((instance?.instance?.get("controllerExecution") as? Map<*, *>)?.get("caseId") as? String)?.takeIf { it.isNotBlank() }
        return if (id == null) UsageCases.NoCase else UsageCases.Cases(listOf(id), setOf(id))
    }

    /**
     * Lifetime usage of every workflow of a namespace (active and removed), read from AgentOS in chunks of at most
     * 200 distinct case ids. Workflows whose case trees overlap form a family, and a family is always sent whole
     * in one call: it is never cut, whatever the error. The nominal path is one call per chunk.
     *
     * Fault isolation: AgentOS rejects a whole batch with HTTP 404 (a requested case or one of its ancestors is
     * missing) or 403 (one requested case is not readable). When a chunk of at least 2 families is rejected with one
     * of those two statuses, its list of families is split in two halves BY FAMILY COUNT and each half is read
     * again, recursively. A chunk of F families costs at most 2F-1 calls. Healthy families keep their real cost; a
     * family that is still rejected alone is listed in `unavailableWorkflowIds`, never in `byWorkflow`, and no zero
     * is ever made up. Any other failure (5xx, transport, empty body) and a missing breakdown entry do not trigger a
     * split: the families of that call are unavailable at once.
     *
     * Circuit guard, per request only: when the isolation of a chunk gets no successful response at all, the later
     * chunks of the same summary make a single call each, as the pattern suggests a missing AgentOS endpoint or a
     * wrong AgentOS base URL, which isolation cannot repair. Nothing is stored between requests and nothing is
     * retried.
     */
    @Transactional(readOnly = true)
    fun usageSummary(scope: TenantScope, namespaceId: String, actorId: String): UsageSummaryDto {
        val workflows = repository.listProjections(scope, namespaceId, "active").map { it to false } +
            repository.listProjections(scope, namespaceId, "removed").map { it to true }
        val states = linkedMapOf<String, WorkflowStateDto>()
        val entries = linkedMapOf<String, WorkflowUsageDto>()
        val unavailable = linkedSetOf<String>()
        val cases = linkedMapOf<String, UsageCases.Cases>()
        fun add(workflow: WorkflowProjectionRecord, removed: Boolean, figures: List<CumulativeUsageDto>) {
            entries[workflow.workflowId] = WorkflowUsageDto(figures.sumOf { it.cost }, figures.sumOf { it.unknownCostCount },
                figures.sumOf { it.totalTokens }, figures.sumOf { it.inputTokens }, figures.sumOf { it.outputTokens }, removed, workflow.status)
        }
        for ((workflow, removed) in workflows) {
            val id = workflow.workflowId
            states[id] = WorkflowStateDto(workflow.status, if (removed) "removed" else "active")
            when (val resolved = resolveUsageCases(scope, namespaceId, id)) {
                UsageCases.NoCase -> add(workflow, removed, emptyList())
                UsageCases.Unavailable -> unavailable.add(id)
                is UsageCases.Cases -> cases[id] = resolved
            }
        }
        val duplicateIds = cases.values.flatMap { it.ids }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        val families = mutableListOf<MutableList<String>>()
        for ((id, current) in cases) {
            val keys = current.ids.toSet() + current.familyKeys
            val related = families.filter { family -> family.any { member ->
                val other = cases.getValue(member)
                (other.ids.toSet() + other.familyKeys).any { it in keys }
            } }
            if (related.isEmpty()) families.add(mutableListOf(id)) else {
                related.first().add(id)
                related.drop(1).forEach { other -> related.first().addAll(other); families.remove(other) }
            }
        }
        // Each chunk is a list of whole families, each family being its eligible workflow ids.
        val chunks = mutableListOf<MutableList<List<String>>>()
        for (family in families) {
            val allIds = family.flatMap { cases.getValue(it).ids }.distinct()
            if (allIds.size > 200) { unavailable.addAll(family); continue }
            val eligible = family.filter { id -> cases.getValue(id).ids.none { it in duplicateIds } }
            unavailable.addAll(family - eligible.toSet())
            if (eligible.isEmpty()) continue
            val last = chunks.lastOrNull()
            if (last == null || (last.flatten().flatMap { cases.getValue(it).ids } + eligible.flatMap { cases.getValue(it).ids }).distinct().size > 200) {
                chunks.add(mutableListOf(eligible))
            } else last.add(eligible)
        }
        val byId = workflows.associate { it.first.workflowId to it }
        var calls = 0
        var splits = 0

        /** Reads whole [group] families in one call; returns whether at least one call of its subtree succeeded. */
        fun readFamilies(group: List<List<String>>, isolate: Boolean): Boolean {
            val workflowIds = group.flatten()
            val ids = workflowIds.flatMap { cases.getValue(it).ids }.distinct()
            calls++
            val read = runCatching { agentOsProxyClient?.readCumulativeUsage(ids, actorId, includeBreakdown = true) ?: CumulativeUsageRead.Failed("NO_CLIENT") }
                .getOrElse { CumulativeUsageRead.Failed("EXCEPTION") }
            return when (read) {
                is CumulativeUsageRead.Available -> {
                    val breakdown = read.usage.byCaseId
                    val missing = mutableListOf<String>()
                    for (id in workflowIds) {
                        val pieces = cases.getValue(id).ids.mapNotNull { breakdown?.get(it) }
                        if (pieces.size != cases.getValue(id).ids.size) { unavailable.add(id); missing.add(id) } else {
                            val (workflow, removed) = byId.getValue(id)
                            add(workflow, removed, pieces)
                        }
                    }
                    if (missing.isNotEmpty()) logger.warn { "Usage summary: AgentOS response lacks breakdown entries for workflows $missing of namespace $namespaceId" }
                    true
                }
                is CumulativeUsageRead.Rejected -> when {
                    isolate && group.size >= 2 -> {
                        splits++
                        logger.warn { "Usage summary: AgentOS rejected cumulative usage (HTTP ${read.status}) for ${ids.size} case ids / ${group.size} families of namespace $namespaceId; isolating families" }
                        val half = (group.size + 1) / 2
                        val first = readFamilies(group.subList(0, half), true)
                        val second = readFamilies(group.subList(half, group.size), true)
                        first || second
                    }
                    else -> {
                        unavailable.addAll(workflowIds)
                        when (group.size) {
                            1 -> {
                                logger.warn { "Usage summary: family of workflows $workflowIds (${ids.size} case ids) unavailable (HTTP ${read.status})" }
                                logger.debug { "Usage summary: unavailable family case ids $ids" }
                            }
                            else -> logger.warn { "Usage summary: AgentOS cumulative usage failed (HTTP ${read.status}) for ${ids.size} case ids / ${group.size} families of namespace $namespaceId" }
                        }
                        false
                    }
                }
                is CumulativeUsageRead.Failed -> {
                    unavailable.addAll(workflowIds)
                    logger.warn { "Usage summary: AgentOS cumulative usage failed (${read.reason}) for ${ids.size} case ids / ${group.size} families of namespace $namespaceId" }
                    false
                }
            }
        }

        var isolate = true
        for (chunk in chunks) {
            val splitsBefore = splits
            val ok = readFamilies(chunk, isolate)
            if (isolate && !ok && splits > splitsBefore) {
                isolate = false
                logger.warn { "Usage summary: every family of a chunk failed individually for namespace $namespaceId; the AgentOS cumulative-usage endpoint may be missing on the deployed version or the AgentOS base URL may be wrong, deployment or configuration needs checking; later chunks are not isolated" }
            }
        }
        if (splits > 0) logger.info { "Usage summary: $calls AgentOS calls for ${chunks.size} chunks of namespace $namespaceId" }
        val ordered = linkedMapOf<String, WorkflowUsageDto>()
        workflows.forEach { (workflow, _) -> entries[workflow.workflowId]?.let { ordered[workflow.workflowId] = it } }
        val values = ordered.values
        return UsageSummaryDto(namespaceId, nowIso(), UsageFiguresDto(values.sumOf { it.cost }, values.sumOf { it.unknownCostCount },
            values.sumOf { it.totalTokens }, values.sumOf { it.inputTokens }, values.sumOf { it.outputTokens }), ordered,
            workflows.map { it.first.workflowId }.filter { it in unavailable }, states)
    }

    /** Aggregated real run cost of a workflow, as exposed under `realCost` in [metrics]. */
    private data class RealCostAggregate(
        val cost: Double = 0.0,
        val unknownCostCount: Long = 0L,
        val liveTokens: Long = 0L,
        val paused: Boolean = false,
        val active: Boolean = false,
        val runCostThreshold: Double? = null,
        /** Cases (or blocking ancestors) currently held at a threshold. */
        val pausedCaseIds: List<String> = emptyList(),
    ) {
        fun toJson(): Map<String, Any?> = mapOf(
            "cost" to cost,
            "unknownCostCount" to unknownCostCount,
            "liveTokens" to liveTokens,
            "paused" to paused,
            "active" to active,
            "runCostThreshold" to runCostThreshold,
        )
    }

    /**
     * Whether the persisted workflow is a fragment of a parent Run (its instance carries a non-blank `runId`,
     * directly or through its relations). Its controller case is the Run's shared root, so it never owns usage.
     */
    private fun isParentRunFragment(record: WorkflowInstanceRecord): Boolean =
        ((record.instance["runId"] as? String) ?: (
            (record.instance["relations"] as? Map<*, *>)?.get("runId") as? String
            )).orEmpty().isNotBlank()

    /**
     * Root-case resolution of a workflow (trusted boundary only — persisted
     * state, never client input):
     * 1. `controllerExecution.caseId` of the persisted workflow instance,
     * 2. the `caseId` of every persisted durable agent attempt of the workflow.
     *
     * Ids are deduped by exact value for controls. Cumulative analytics uses [resolveUsageCases]
     * instead and sends its set to AgentOS, which reduces ancestry before aggregating its union.
     * Never sum per-case tree totals here: a parent and child can overlap. A requested
     * case id is honoured only when it belongs to the workflow.
     */
    private fun resolveWorkflowCaseIds(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        requestedCaseId: String?,
    ): List<String> {
        val caseIds = LinkedHashSet<String>()
        repository.findInstance(scope, namespaceId, workflowId)?.let { record ->
            ((record.instance["controllerExecution"] as? Map<*, *>)?.get("caseId") as? String)
                ?.takeIf { it.isNotBlank() }
                ?.let(caseIds::add)
        }
        durableAgentAttemptService
            ?.findByWorkflow(scope, namespaceId, workflowId)
            ?.forEach { attempt -> attempt.caseId.takeIf { it.isNotBlank() }?.let(caseIds::add) }
        val requested = requestedCaseId?.takeIf { it.isNotBlank() } ?: return caseIds.toList()
        return if (caseIds.contains(requested)) listOf(requested) else emptyList()
    }

    /**
     * Aggregates the real run cost of the workflow over its distinct case ids,
     * read from AgentOS `GET /api/cases/{caseId}/run-cost` as the authenticated
     * reader [actorId], never as the persisted workflow creator.
     *
     * Degradation is total: a disabled proxy, an unreachable AgentOS, an unknown
     * case or any unexpected error yields the zero aggregate and never breaks
     * `metrics`. `unknownCostCount` is summed verbatim — an unpriced cost is
     * never folded into `cost` as 0.
     */
    @Suppress("UNCHECKED_CAST")
    private fun aggregateRealCost(scope: TenantScope, namespaceId: String, workflowId: String, actorId: String): RealCostAggregate {
        val proxy = agentOsProxyClient ?: return RealCostAggregate()
        return try {
            var aggregate = RealCostAggregate()
            for (caseId in resolveWorkflowCaseIds(scope, namespaceId, workflowId, null)) {
                val runCost = proxy.getRunCost(caseId, actorId) ?: continue
                val pausedCases = if (runCost.paused) {
                    runCost.pausedCaseIds.ifEmpty { listOf(runCost.caseId) }
                } else {
                    emptyList()
                }
                aggregate = RealCostAggregate(
                    cost = aggregate.cost + runCost.cost,
                    unknownCostCount = aggregate.unknownCostCount + runCost.unknownCostCount,
                    liveTokens = aggregate.liveTokens + runCost.liveTokens,
                    paused = aggregate.paused || runCost.paused,
                    active = aggregate.active || runCost.active,
                    runCostThreshold = maxThreshold(aggregate.runCostThreshold, runCost.runCostThreshold),
                    pausedCaseIds = (aggregate.pausedCaseIds + pausedCases).distinct(),
                )
            }
            aggregate
        } catch (error: Exception) {
            logger.warn(error) { "real-cost aggregation failed for workflow $workflowId; degrading to zero" }
            RealCostAggregate()
        }
    }

    // ------------------------------------------------------------------
    // Governed actions & blockers (single authority)
    // ------------------------------------------------------------------

    /**
     * Authoritative read of what a workflow permits right now.
     *
     * [canReply] reflects the trusted caller's authorization to close a human
     * gate; every other action is gated purely on state. The computation is
     * derived from existing state only (projection steps, open human
     * interactions, durable agent attempts, the real-cost aggregate and audit
     * evidence) — no state is duplicated or recomputed.
     */
    @Transactional(readOnly = true)
    fun workflowActions(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        canReply: Boolean,
        actorId: String,
    ): WorkflowActionsResponseDto {
        val projectionState = getProjection(scope, namespaceId, workflowId)
        requireExistingWorkflow(projectionState)
        val revision = (projectionState["revision"] as? Number)?.toInt() ?: 0
        // resume_research is fenced on the INSTANCE revision (the one resumeResearch compares). The projection
        // row revision advances independently on DAG runs, so it must not be exposed for this action.
        val governedInstance = repository.findInstance(scope, namespaceId, workflowId)
        val instanceRevision = governedInstance?.revision ?: revision
        val runStatus = governedInstance?.instance?.get("status") as? String
        val runSealed = WorkflowStatuses.isTerminal(runStatus)
        val retryRunEligible = governedInstance != null && runStatus == WorkflowStatuses.FAILED && parentRunIdOf(governedInstance) == null
        val outcomeManaged = governedInstance?.projection?.containsKey("stepExecutions") == true
        val definitionSteps = governedInstance?.let { current ->
            runCatching { resolveDefinition(scope, current) }.getOrNull()?.steps?.associateBy { it.id }
        }
        val stepStates by lazy { repository.findStepStates(scope, namespaceId, workflowId) }
        fun outcomeAllowed(stepId: String, attempt: DurableAgentAttempt): Boolean {
            if (governedInstance == null || !outcomeManaged) return true
            val step = definitionSteps?.get(stepId) ?: return false
            return outcomeRetryRefusal(governedInstance, step, attempt, stepStates) == null
        }
        // Factory routes or escalates needsResearch.return itself; no manual resume is offered.
        val needsResearchReturnStepIds = definitionSteps.orEmpty().values.filter {
            it.outcomeTransitions?.needsResearch?.action == "return"
        }.map { it.id }.toSet()
        val steps = ((projectionState["projection"] as? Map<*, *>)?.get("steps") as? List<*>)
            .orEmpty()
            .mapNotNull { entry -> (entry as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value } }
        val interactions = interactionRepository.list(scope, namespaceId, workflowId, openOnly = true)
        val attempts = durableAgentAttemptService?.findByWorkflow(scope, namespaceId, workflowId).orEmpty()
        val evidence = evidenceRepository.list(scope, namespaceId, workflowId)
        val realCost = aggregateRealCost(scope, namespaceId, workflowId, actorId)

        val actions = mutableListOf<AllowedActionDto>()
        val blockers = mutableListOf<WorkflowBlockerDto>()
        val seenBlockers = mutableSetOf<Pair<String, String?>>()
        fun blocker(code: String, stepId: String?, message: String, details: String? = null, decision: BlockerDecisionDto? = null) {
            if (seenBlockers.add(code to stepId)) blockers.add(WorkflowBlockerDto(code, stepId, message, details, decision))
        }

        // Open human interactions -> reply action (authorized callers only).
        val correction = governedInstance?.projection?.get("correction") as? Map<*, *>
        interactions.forEach { interaction ->
            if (interaction.interactionType == "correction_exhausted") {
                val trigger = correction?.get("triggeringStepId")
                val target = correction?.get("returnTargetStepId")
                val ciRecheckable = (trigger as? String)?.let { definitionSteps?.get(it) }
                    ?.let { OutcomeTransitionService.isCiRecheckable(it) } == true
                blocker(
                    WorkflowBlockerCodes.WAITING_HUMAN_INTERACTION,
                    interaction.stepId,
                    "Correction budget exhausted (${correction?.get("cycleNumber")}/${correction?.get("maxCycles")} cycles) " +
                        "on step '$trigger', which returns to '$target'. " +
                        "Decide: continue one more cycle, stop the run" + if (ciRecheckable) " or re-check CI" else "",
                    "CORRECTION_EXHAUSTED",
                )
                val decidable = canReply && !runSealed && correction?.get("status") == "waiting_human" &&
                    correction["cycleId"] == (interaction.payload["correction"] as? Map<*, *>)?.get("cycleId")
                if (decidable) {
                    OutcomeTransitionService.exhaustionDecisions(ciRecheckable).forEach { choice ->
                        actions.add(
                            AllowedActionDto(
                                type = choice.wire,
                                interactionId = interaction.interactionId,
                                stepId = interaction.stepId,
                                expectedRevision = instanceRevision,
                                label = OutcomeTransitionService.CORRECTION_ACTION_LABELS.getValue(choice),
                            ),
                        )
                    }
                }
                return@forEach
            }
            blocker(
                WorkflowBlockerCodes.WAITING_HUMAN_INTERACTION,
                interaction.stepId,
                "Waiting for a human decision on step '${interaction.stepId}'.",
            )
            if (canReply) {
                actions.add(
                    AllowedActionDto(
                        type = WorkflowActionTypes.REPLY,
                        interactionId = interaction.interactionId,
                        stepId = interaction.stepId,
                        questionEventId = interaction.payload["questionEventId"] as? String,
                        expectedRevision = interaction.revision,
                        label = interaction.payload["prompt"] as? String,
                    ),
                )
            }
        }

        // A checkpoint answered but not yet applied: its gate is closed while the persisted step STATE is still
        // `waiting_human` (the sequencer resolves it on the queued resume). Read-only: no reply action is offered.
        val openStepIds = interactions.map { it.stepId }.toSet()
        val processingStepIds = mutableSetOf<String>()
        // Only a definition with a human step can have such a gate, and only a step whose state is still
        // `waiting_human` without an open gate can hold a decision being applied. The step states and the closed
        // gates are read only then, so most runs pay no extra read.
        val hasHumanStep = definitionSteps?.values?.any { it.responsibility.kind == ResponsibilityKind.HUMAN } == true
        val undecidedStates = if (hasHumanStep) {
            stepStates.filter { it.status == WorkflowStatuses.WAITING_HUMAN && it.stepId !in openStepIds }
        } else {
            emptyList()
        }
        val closedGates = if (undecidedStates.isEmpty()) {
            emptyList()
        } else {
            interactionRepository.list(scope, namespaceId, workflowId, openOnly = false)
                .filter { it.interactionType == CHECKPOINT_INTERACTION_TYPE && it.status == "closed" }
        }
        undecidedStates.forEach { state ->
            val execution = (state.payload["execution"] as? Map<*, *>)?.get("executionId")
            val gate = closedGates
                .filter { it.stepId == state.stepId && (execution == null || it.payload["executionId"] == execution) }
                .maxByOrNull { it.revision } ?: return@forEach
            val response = gate.payload["response"] as? Map<*, *> ?: return@forEach
            val actionId = response["actionId"] as? String ?: return@forEach
            val target = definitionSteps?.get(state.stepId)?.outcomeTransitions?.fail
                ?.takeIf { actionId == "reject" && it.action == "return" }?.target
            val decided = BlockerDecisionDto(actionId, response["actorId"] as? String, response["decidedAt"] as? String, target)
            processingStepIds += state.stepId
            // A resume that died is shown as a failure the operator can act on, never as "processing" forever.
            if (outboxDrainService?.continuationSnapshot(scope, namespaceId, workflowId)?.status == "dead") {
                blocker(
                    WorkflowBlockerCodes.ATTEMPT_FAILED,
                    state.stepId,
                    "The decision on step '${state.stepId}' is recorded, but the run could not be resumed. Continue the run to retry.",
                    "CHECKPOINT_RESUME_FAILED",
                )
            } else {
                blocker(
                    WorkflowBlockerCodes.PROCESSING_HUMAN_DECISION,
                    state.stepId,
                    "Decision recorded on step '${state.stepId}'. The run is applying it.",
                    decision = decided,
                )
            }
        }

        val latestAttempts = attempts.groupBy { it.stepId }.mapValues { (_, values) -> values.maxByOrNull { it.attemptNumber } }
        val failureDetails = latestAttempts.mapNotNull { (stepId, attempt) ->
            val code = attempt?.failureCode
            if (attempt != null && (attempt.status == AgentAttemptStatus.FAILED || attempt.status == AgentAttemptStatus.INDETERMINATE) &&
                code != null && code !in setOf("FACTORY_STEP_RESULT_FAILED", "AGENT_NEEDS_RESEARCH", CapabilityExecutionService.AGENT_IN_PROGRESS_CODE)
            ) {
                val facts = evidence.firstOrNull { it.evidenceId == attempt.resultEvidenceId }?.facts
                val message = (facts?.get("message") as? String ?: facts?.get("reason") as? String)?.take(1_000)
                stepId to (code to message)
            } else null
        }.toMap()

        // A blocked descendant is consequence, not a retry target. Retry belongs
        // only to authoritative root failures; blocked descendants stay blockers.
        steps.forEach { step ->
            val stepId = step["id"] as? String ?: return@forEach
            // A step whose decision is being applied reports it through its own read-only blocker above.
            if (stepId in processingStepIds) return@forEach
            when (step["status"] as? String) {
                WorkflowStatuses.BLOCKED ->
                    blocker(WorkflowBlockerCodes.STEP_BLOCKED, stepId, "Step '$stepId' is blocked by a dependency.")

                WorkflowStatuses.WAITING_HUMAN -> {
                    val waiting = step["waitingQuestion"] as? Map<*, *>
                    val kind = waiting?.get("waitKind") as? String
                    val name = waiting?.get("agentName") as? String ?: "agent"
                    val message = when (kind) {
                        VerdictDeriver.WAIT_KIND_MAX_ITERATIONS -> {
                            val count = waiting["maxIterationsReached"]?.let { " ($it iterations)" } ?: ""
                            "Agent '$name' reached its tool-call limit$count on step '$stepId'. Continue execution to let it finish."
                        }
                        VerdictDeriver.WAIT_KIND_TOOL_CONFIRMATION -> "Agent '$name' is waiting for confirmation to run tool '${waiting["toolName"] ?: "tool"}' on step '$stepId'. Open the AgentOS case to review and confirm or decline."
                        else -> "Waiting for a human decision on step '$stepId'."
                    }
                    blocker(WorkflowBlockerCodes.WAITING_HUMAN_INTERACTION, stepId, message, kind)
                }

                WorkflowStatuses.NEEDS_RESEARCH -> {
                    blocker(WorkflowBlockerCodes.NEEDS_RESEARCH, stepId, "Step '$stepId' needs additional research or repository access.")
                    // A sealed (terminal) run is never reopened: the blocker stays visible, the action does not.
                    // A step that declares `needsResearch.return` is routed (or escalated) by Factory itself.
                    if (!runSealed && stepId !in needsResearchReturnStepIds) {
                        actions.add(
                            AllowedActionDto(
                                type = WorkflowActionTypes.RESUME_RESEARCH,
                                stepId = stepId,
                                expectedRevision = instanceRevision,
                                label = "Resume research for step '$stepId'",
                            ),
                        )
                    }
                }

                WorkflowStatuses.FAILED -> {
                    val definedStep = definitionSteps?.get(stepId)
                    val isCodeStep = definedStep?.responsibility?.kind?.let { it == ResponsibilityKind.CODE }
                        ?: ((step["responsibility"] as? Map<*, *>)?.get("kind") == ResponsibilityKind.CODE.wire)
                    val codeFailure = if (isCodeStep) {
                        val executionId = if (outcomeManaged) durableExecutionId(stepStates, stepId) else null
                        if (!outcomeManaged || executionId != null) latestFailure(evidence, stepId, executionId) else null
                    } else null
                    val failure = failureDetails[stepId]
                    val codeFailureCode = retryFailureCode(codeFailure)
                    if (failure != null) {
                        val (code, message) = failure
                        blocker(WorkflowBlockerCodes.ATTEMPT_FAILED, stepId, "Step '$stepId' failed ($code)" + (message?.let { ": $it" } ?: ""), code)
                    } else if (codeFailureCode != null) {
                        val message = (codeFailure?.facts?.get("message") as? String)?.let { ": $it" }.orEmpty()
                        blocker(WorkflowBlockerCodes.ATTEMPT_FAILED, stepId, "Step '$stepId' failed ($codeFailureCode)$message".take(1000), codeFailureCode)
                    } else {
                        blocker(WorkflowBlockerCodes.ATTEMPT_FAILED, stepId, "Step '$stepId' failed.")
                    }
                    // The retry command compares the INSTANCE revision (like resume_research), never the projection
                    // row revision. It needs an agent step whose latest durable attempt is finished.
                    if (retryRunEligible && isCodeStep && governedInstance != null && definedStep != null &&
                        governedInstance.toSnapshot().stepStatus(stepId) == WorkflowStatuses.FAILED &&
                        codeRetryRefusal(governedInstance, definedStep, stepStates, evidence) == null
                    ) {
                        actions.add(AllowedActionDto(
                            type = WorkflowActionTypes.RETRY, stepId = stepId, expectedRevision = instanceRevision,
                            label = "Retry failed step '$stepId'", stepKind = "code",
                        ))
                    }
                    val latestAttempt = latestAttempts[stepId]
                    val isAgentStep = definitionSteps?.let { it[stepId]?.responsibility?.kind == ResponsibilityKind.AGENT }
                        ?: ((step["responsibility"] as? Map<*, *>)?.get("kind") == ResponsibilityKind.AGENT.wire)
                    if (retryRunEligible && isAgentStep && latestAttempt != null &&
                        latestAttempt.status.terminal && latestAttempt.status != AgentAttemptStatus.SUPERSEDED &&
                        latestAttempt.failureCode != VerdictDeriver.CONTEXT_TOO_LARGE && outcomeAllowed(stepId, latestAttempt)
                    ) {
                        actions.add(
                            AllowedActionDto(
                                type = WorkflowActionTypes.RETRY,
                                stepId = stepId,
                                expectedRevision = instanceRevision,
                                label = "Retry failed step '$stepId'",
                                stepKind = "agent",
                            ),
                        )
                    }
                    if (retryRunEligible && isAgentStep && latestAttempt?.status == AgentAttemptStatus.FAILED &&
                        latestAttempt.failureCode == VerdictDeriver.CONTEXT_TOO_LARGE && !latestAttempt.rootCaseId.isNullOrBlank() &&
                        latestAttempt.brief != null && latestAttempt.contextEnvelope != null &&
                        trustedSubCaseRetryMarker(evidence, stepId) == null && outcomeAllowed(stepId, latestAttempt)
                    ) {
                        actions.add(
                            AllowedActionDto(
                                type = WorkflowActionTypes.RETRY_IN_SUB_CASE,
                                stepId = stepId,
                                attemptId = latestAttempt.attemptId,
                                caseId = latestAttempt.caseId,
                                expectedRevision = instanceRevision,
                                label = "Retry step '$stepId' in a new sub-case",
                                stepKind = "agent",
                            ),
                        )
                    }
                }

                else -> Unit
            }
        }

        // Durable attempts -> active attempts are cancellable, terminal ones are blockers.
        val currentExecutionIds = steps.mapNotNull { step ->
            (step["id"] as? String)?.let { id -> (step["executionId"] as? String)?.let { id to it } }
        }.toMap()
        // Outcome-managed runs replay a region after an accepted FAIL: the rejected attempt stays the latest one
        // until the replayed step is claimed again, but it belongs to a previous execution and is history, not a blocker.
        fun pinnedToPreviousExecution(attempt: DurableAgentAttempt): Boolean {
            val current = currentExecutionIds[attempt.stepId]
            val pinned = pinnedExecutionOf(attempt)
            return outcomeManaged && current != null && pinned != null && pinned != current
        }
        attempts.forEach { attempt ->
            if (latestAttempts[attempt.stepId]?.attemptId != attempt.attemptId) return@forEach
            if (!attempt.status.terminal) {
                actions.add(
                    AllowedActionDto(
                        type = WorkflowActionTypes.CANCEL_ATTEMPT,
                        stepId = attempt.stepId,
                        attemptId = attempt.attemptId,
                        caseId = attempt.caseId,
                        expectedRevision = attempt.revision,
                        label = "Cancel attempt '${attempt.attemptId}'",
                    ),
                )
            }
            // A user Stop whose kill AgentOS has not been proven to have carried out: the run is sealed, but the
            // agents may still run. Stop stays available, as a retry that sends the kill again.
            val stopUnconfirmed = attempt.status == AgentAttemptStatus.INTERRUPTED &&
                attempt.failureCode == CapabilityExecutionService.USER_CANCELLED &&
                evidence.lastOrNull {
                    it.kind == BridgeCancellationService.AGENT_STOP_EVIDENCE_KIND && it.facts["attemptId"] == attempt.attemptId
                }?.facts?.get("killProven") == false
            if (stopUnconfirmed) {
                blocker(
                    WorkflowBlockerCodes.AGENT_KILL_UNCONFIRMED,
                    attempt.stepId,
                    "The run was stopped but AgentOS has not confirmed that its agents stopped. Retry the stop.",
                )
                actions.add(
                    AllowedActionDto(
                        type = WorkflowActionTypes.CANCEL_ATTEMPT,
                        stepId = attempt.stepId,
                        attemptId = attempt.attemptId,
                        caseId = attempt.caseId,
                        expectedRevision = attempt.revision,
                        label = "Retry stop",
                    ),
                )
            }
            val waiting = (steps.firstOrNull { it["id"] == attempt.stepId }?.get("waitingQuestion") as? Map<*, *>)
            val pauseRef = (waiting?.get("questionRef") as? String)?.takeIf { it.isNotBlank() }
            if (!runSealed && attempt.status == AgentAttemptStatus.WAITING_HUMAN &&
                waiting?.get("waitKind") == VerdictDeriver.WAIT_KIND_MAX_ITERATIONS && pauseRef != null
            ) {
                actions.add(
                    AllowedActionDto(
                        type = WorkflowActionTypes.CONTINUE_AGENT,
                        stepId = attempt.stepId,
                        attemptId = attempt.attemptId,
                        caseId = attempt.caseId,
                        pauseEventId = pauseRef,
                        expectedRevision = attempt.revision,
                        label = "Continue agent '${waiting["agentName"] ?: "agent"}'",
                    ),
                )
            }
            when (attempt.status) {
                AgentAttemptStatus.WAITING_HUMAN -> blocker(
                    WorkflowBlockerCodes.WAITING_HUMAN_INTERACTION,
                    attempt.stepId,
                    "The agent is waiting for a human answer on step '${attempt.stepId}'.",
                )

                AgentAttemptStatus.FAILED -> if (!pinnedToPreviousExecution(attempt)) {
                    val failure = failureDetails[attempt.stepId]
                    if (failure != null) {
                        val (code, message) = failure
                        blocker(WorkflowBlockerCodes.ATTEMPT_FAILED, attempt.stepId,
                            "Execution attempt '${attempt.attemptId}' failed ($code)" + (message?.let { ": $it" } ?: ""), code)
                    } else {
                        blocker(WorkflowBlockerCodes.ATTEMPT_FAILED, attempt.stepId,
                            "Execution attempt '${attempt.attemptId}' failed (${attempt.failureCode ?: "unknown"}).")
                    }
                }

                AgentAttemptStatus.INDETERMINATE -> if (attempt.failureCode == "AGENT_NEEDS_RESEARCH") {
                    // After a `needsResearch.return` replay, the rejected attempt stays the latest one until the
                    // replayed step is claimed again: it is history, not a blocker.
                    if (!pinnedToPreviousExecution(attempt)) blocker(
                        WorkflowBlockerCodes.NEEDS_RESEARCH,
                        attempt.stepId,
                        "Execution attempt '${attempt.attemptId}' needs additional research or corrected repository access.",
                    )
                } else if (attempt.failureCode == "AGENT_IN_PROGRESS") {
                    // An accepted IN_PROGRESS is history while the step polls an external condition: not a blocker.
                    Unit
                } else if (!pinnedToPreviousExecution(attempt)) blocker(
                    WorkflowBlockerCodes.UNKNOWN_RUNTIME,
                    attempt.stepId,
                    "Execution attempt '${attempt.attemptId}' has an indeterminate outcome.",
                )

                else -> Unit
            }
        }

        // Real-cost pause -> continue/stop actions and a blocker.
        if (realCost.paused) {
            blocker(WorkflowBlockerCodes.REAL_COST_PAUSED, null, "The run is paused: real cost reached its threshold.")
            val pausedCases = realCost.pausedCaseIds.distinct()
            if (pausedCases.isEmpty()) {
                actions.add(
                    AllowedActionDto(WorkflowActionTypes.CONTINUE_COST, expectedRevision = revision, label = "Continue run"),
                )
                actions.add(
                    AllowedActionDto(WorkflowActionTypes.STOP_COST, expectedRevision = revision, label = "Stop run"),
                )
            } else {
                pausedCases.forEach { caseId ->
                    actions.add(
                        AllowedActionDto(
                            type = WorkflowActionTypes.CONTINUE_COST,
                            caseId = caseId,
                            expectedRevision = revision,
                            label = "Continue run",
                        ),
                    )
                    actions.add(
                        AllowedActionDto(
                            type = WorkflowActionTypes.STOP_COST,
                            caseId = caseId,
                            expectedRevision = revision,
                            label = "Stop run",
                        ),
                    )
                }
            }
        }

        // Failed verification evidence -> a verification blocker.
        evidence
            .filter { it.kind == "oracle-result" && it.outcome?.lowercase() in setOf("fail", "failed") }
            .forEach { item ->
                blocker(
                    WorkflowBlockerCodes.VERIFICATION_FAILED,
                    item.stepId,
                    "Verification failed for step '${item.stepId ?: "unknown"}'.",
                )
            }

        // Workspace pre-check refusal (WZ-36423): the run never started, so its reason is the only blocker to surface.
        evidence
            .lastOrNull { it.kind == "workspace-precheck" && it.outcome == "failed" }
            ?.takeIf { runStatus != WorkflowStatuses.COMPLETED }
            ?.let { item ->
                val facts = item.facts
                val message = (facts["message"] as? String ?: "The workspace pre-check refused the run.") +
                    ((facts["remedy"] as? String)?.let { " Remedy: $it" } ?: "")
                blocker(WorkflowBlockerCodes.WORKSPACE_PRECHECK_FAILED, null, message, facts["code"] as? String)
            }

        return WorkflowActionsResponseDto(allowedActions = actions, blockers = blockers)
    }

    /**
     * Relay a run-cost continuation to AgentOS for every case bound to the
     * workflow, using the trusted caller identity. Fails cleanly with a 503 when
     * usage tracking is disabled/unavailable, a 409 on a stale revision and a
     * 400 when a continuation threshold cannot be resolved.
     */
    fun continueRunCost(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        actorId: String?,
        requestedCaseId: String? = null,
        expectedThreshold: Double? = null,
        expectedRevision: Int? = null,
    ): Map<String, Any?> {
        val proxy = agentOsProxyClient ?: throw UsageTrackingUnavailableException()
        fenceWorkflowRevision(scope, namespaceId, workflowId, expectedRevision)
        val caseIds = resolveWorkflowCaseIds(scope, namespaceId, workflowId, requestedCaseId)
        if (caseIds.isEmpty()) throw workflowException("NO_RUN_CASE", "No AgentOS case is bound to this workflow.")
        var updated = 0
        for (caseId in caseIds) {
            val threshold = expectedThreshold
                ?: proxy.getRunCost(caseId, actorId)?.runCostThreshold
                ?: throw workflowException(
                    WorkflowErrorCodes.INVALID_REQUEST,
                    "expectedThreshold is required to continue a paused run.",
                )
            try {
                if (proxy.continueRunCost(caseId, threshold, actorId)) updated++
            } catch (error: AgentOsUnavailableException) {
                throw UsageTrackingUnavailableException("Usage tracking is disabled", error)
            }
        }
        return mapOf(
            "workflowId" to workflowId,
            "namespaceId" to namespaceId,
            "operation" to "continue",
            "caseIds" to caseIds,
            "updated" to updated,
            "runtimeNotification" to "agentos",
        )
    }

    /**
     * Relay a run-cost stop to AgentOS for every case bound to the workflow.
     * Fails cleanly with a 503 when usage tracking is disabled/unavailable and a
     * 409 on a stale revision.
     */
    fun stopRunCost(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        actorId: String?,
        requestedCaseId: String? = null,
        expectedRevision: Int? = null,
    ): Map<String, Any?> {
        val proxy = agentOsProxyClient ?: throw UsageTrackingUnavailableException()
        fenceWorkflowRevision(scope, namespaceId, workflowId, expectedRevision)
        val caseIds = resolveWorkflowCaseIds(scope, namespaceId, workflowId, requestedCaseId)
        if (caseIds.isEmpty()) throw workflowException("NO_RUN_CASE", "No AgentOS case is bound to this workflow.")
        var updated = 0
        for (caseId in caseIds) {
            try {
                if (proxy.stopRunCost(caseId, actorId)) updated++
            } catch (error: AgentOsUnavailableException) {
                throw UsageTrackingUnavailableException("Usage tracking is disabled", error)
            }
        }
        return mapOf(
            "workflowId" to workflowId,
            "namespaceId" to namespaceId,
            "operation" to "stop",
            "caseIds" to caseIds,
            "updated" to updated,
            "runtimeNotification" to "agentos",
        )
    }

    /** Greatest of two nullable thresholds, ignoring nulls (null when both are). */
    private fun maxThreshold(a: Double?, b: Double?): Double? = when {
        a == null -> b
        b == null -> a
        else -> maxOf(a, b)
    }

    /** Throws the canonical error when [state] is not an existing workflow. */
    private fun requireExistingWorkflow(state: Map<String, Any?>) {
        when (state["state"]) {
            "existing" -> Unit
            "removed" -> throw workflowException(WorkflowErrorCodes.WORKFLOW_REMOVED)
            "purged" -> throw workflowException(WorkflowErrorCodes.WORKFLOW_PURGED)
            else -> throw workflowException(WorkflowErrorCodes.WORKFLOW_NOT_FOUND)
        }
    }

    /** Revision-fences a cost-control command against the current workflow revision. */
    private fun fenceWorkflowRevision(scope: TenantScope, namespaceId: String, workflowId: String, expectedRevision: Int?) {
        val state = getProjection(scope, namespaceId, workflowId)
        requireExistingWorkflow(state)
        if (expectedRevision == null) return
        val current = (state["revision"] as? Number)?.toInt() ?: 0
        if (expectedRevision != current) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun activeInstance(scope: TenantScope, namespaceId: String, workflowId: String): WorkflowInstanceRecord {
        val instance = repository.findInstance(scope, namespaceId, workflowId)
        if (instance == null) throw workflowException(WorkflowErrorCodes.WORKFLOW_NOT_FOUND)
        if (instance.status != "active") throw workflowException(WorkflowErrorCodes.WORKFLOW_REMOVED)
        return instance
    }

    /**
     * Phase 10 terminal governance: rejects any mutation of a workflow whose
     * overall RUN status is terminal (`completed` / `failed` / `cancelled`).
     *
     * This is the explicit, uniform top-level seal of the governed instance —
     * a dedicated machine code ([WorkflowErrorCodes.WORKFLOW_SEALED]) that
     * fires before the per-step state machine, so a sealed workflow stays
     * sealed even if a future definition change made per-step bookkeeping
     * ambiguous. Reopening a terminal workflow is strictly forbidden: to
     * resume or re-run the requirement, the control plane starts a NEW
     * workflow linked to the sealed predecessor (see
     * [io.whozoss.factory.workflow.domain.linkedWorkflowRelations]).
     *
     * The run status is a DIFFERENT axis from the lifecycle state checked by
     * [activeInstance] (`active` vs `removed`/`purged`): [restore] recovers a
     * soft-deleted projection, it never reopens a terminal run — this guard
     * keeps rejecting transitions after any lifecycle recovery.
     *
     * Governed exception: [retryFailedStep] and [retryFailedStepInSubCase] reopen a run whose status is
     * `failed`, and never one that is `completed`, `cancelled` or still active. These authenticated commands
     * are revision-fenced, idempotent and audited, and only re-arm failed agent or code steps. An outcome-managed
     * retry opens a new execution in the same cycle without consuming correction budget. Context overflow
     * requires the sub-case command. Every other mutation of a `failed` run is still rejected here.
     */
    private fun assertNotSealed(instance: WorkflowInstanceRecord) {
        val runStatus = instance.instance["status"] as? String
        if (WorkflowStatuses.isTerminal(runStatus)) {
            throw workflowException(
                WorkflowErrorCodes.WORKFLOW_SEALED,
                "The workflow run is terminal ('$runStatus') and sealed: it cannot be reopened or mutated.",
                mapOf("workflowId" to instance.workflowId, "status" to runStatus),
            )
        }
    }

    private fun resolveDefinition(scope: TenantScope, instance: WorkflowInstanceRecord): WorkflowPolicyDefinition {
        val workflowType = instance.instance["workflowType"] as? String
        val version = instance.instance["definitionVersion"] as? String
        val record = if (workflowType != null && version != null) {
            repository.findDefinition(scope, workflowType, version)
        } else {
            null
        } ?: throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_NOT_FOUND)
        if (record.definitionHash != instance.instance["definitionHash"]) {
            throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_MISMATCH)
        }
        return record.toPolicyDefinition()
    }

    private companion object {
        val ORACLE_GATED_CODES = setOf("VERIFICATION_PASSED", "CI_CHECKS_PASSED")

        /** Interaction type of a DAG-owned human checkpoint (opened by the capability resolver). */
        const val CHECKPOINT_INTERACTION_TYPE = "checkpoint"

        /** Idempotency key (runner submission operation) of the resume that follows a checkpoint decision. */
        fun checkpointResumeOperation(interactionId: String): String = "checkpoint-resume:$interactionId"
        const val MAX_AGENT_ANSWER_LENGTH = 2_000
        const val DEFAULT_CONTINUATION_MESSAGE = "Continue"
        const val ALREADY_CONTINUED = "already_continued"

        /**
         * Process-local locks serialising the continuation of one agent step. Factory runs as a single process, as
         * the reservation and run locks of the sequencer already assume.
         */
        val continuationLocks = ConcurrentHashMap<String, ReentrantLock>()
        const val MAX_RESEARCH_CONTEXT_LENGTH = 4_000
        const val MAX_RETRY_CONTEXT_LENGTH = 4_000
        const val MAX_CORRECTION_GUIDANCE_LENGTH = 4_000
        const val CORRECTION_BUDGET_EXHAUSTED = "Correction budget exhausted; inspect evidence and create an explicitly authorized successor run. No automatic budget reset."
        const val CORRECTION_STOPPED = "The run was stopped by a human correction decision; create an explicitly authorized successor run."
        const val MAX_RUN_TITLE_LENGTH = 200
        const val AGENTOS_RUNTIME_ID = "agentos-primary"

        /** Upper bound of the read-only `limit` filter of [listProjections] (contract §6.1). */
        const val MAX_LIST_LIMIT = 200
    }
}

/** The parent Run id of a fragment workflow instance, or null for a standalone workflow. */
internal fun parentRunIdOf(instance: WorkflowInstanceRecord): String? {
    (instance.instance["runId"] as? String)?.takeIf { it.isNotBlank() }?.let { return it }
    val relations = instance.instance["relations"] as? Map<*, *>
    return (relations?.get("runId") as? String)?.takeIf { it.isNotBlank() }
}

/** The public JSON view of a definition, shared by the registry reads and the repository-aware catalog. */
internal fun WorkflowDefinitionRecord.toDefinitionJson(): Map<String, Any?> = buildMap {
    put("workflowType", workflowType)
    put("version", version)
    put("definitionHash", definitionHash)
    put("definition", definition)
    put("legacyContracts", toPolicyDefinition().steps.filter { it.contract == null }
        .associate { it.id to LegacyStepContract.metadata(it) })
    put("status", status)
    deprecatedAt?.let { put("deprecatedAt", it.toString()) }
}

/** Parses a persisted definition into its policy projection. */
@Suppress("UNCHECKED_CAST")
fun WorkflowDefinitionRecord.toPolicyDefinition(): WorkflowPolicyDefinition {
    val rawSteps = definition["steps"] as? List<*> ?: emptyList<Any?>()
    val steps = rawSteps.mapNotNull { entry ->
        val step = (entry as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value } ?: return@mapNotNull null
        val responsibility = (step["responsibility"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
        if (ResponsibilityKind.fromWire(responsibility?.get("kind") as? String) == null) return@mapNotNull null
        WorkflowStepDefinition(
            id = step["id"] as String,
            name = step["name"] as String,
            responsibility = WorkflowStepResponsibility.fromJson(responsibility)!!,
            dependsOn = (step["dependsOn"] as? List<*>)?.map { it as String } ?: emptyList(),
            contract = WorkflowStepContract.fromJson(step),
            decision = WorkflowDecision.parse(step["decision"]),
            join = step["join"] as? String,
            outcomeTransitions = io.whozoss.factory.workflow.domain.OutcomeTransitions.parse(step["outcomeTransitions"]),
            checkpoint = io.whozoss.factory.workflow.domain.CheckpointSettings.parse(step["checkpoint"]),
        )
    }
    return WorkflowPolicyDefinition(workflowType = workflowType, version = version, definitionHash = definitionHash, steps = steps)
}

private fun WorkflowInstanceRecord.toSnapshot(): WorkflowSnapshot = WorkflowSnapshot(
    revision = revision,
    governanceMode = instance["governanceMode"] as? String,
    definitionVersion = instance["definitionVersion"] as? String,
    definitionHash = instance["definitionHash"] as? String,
    controllerExecution = (instance["controllerExecution"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value },
    instance = instance,
    projection = projection,
)

@Suppress("UNCHECKED_CAST")
private fun WorkflowSnapshot.stepStatus(stepId: String): String? =
    (instance["steps"] as? List<*>)?.mapNotNull { entry ->
        (entry as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
    }?.firstOrNull { it["id"] == stepId }?.get("status") as? String

private fun WorkflowSnapshot.toInstance(previous: WorkflowInstanceRecord): WorkflowInstanceRecord = WorkflowInstanceRecord(
    namespaceId = previous.namespaceId,
    workflowId = previous.workflowId,
    revision = revision,
    status = previous.status,
    creationCommandHash = previous.creationCommandHash,
    instance = instance,
    projection = projection,
    rootCaseId = previous.rootCaseId,
    ownerExternalUserId = previous.ownerExternalUserId,
)

private fun TransitionDecision.Denied.toException() = workflowException(code, reason, missingEvidence?.let { mapOf("missingEvidence" to it) })

private fun WorkflowEvidenceItem.toPolicyEvidence(): WorkflowPolicyEvidence = WorkflowPolicyEvidence(
    evidenceId = evidenceId,
    namespaceId = namespaceId,
    workflowId = workflowId,
    stepId = stepId,
    kind = kind,
    outcome = outcome,
    source = source,
    facts = facts,
)

private fun WorkflowEvidenceItem.toJson(): Map<String, Any?> = buildMap {
    put("evidenceId", evidenceId)
    put("namespaceId", namespaceId)
    put("workflowId", workflowId)
    if (stepId != null) put("stepId", stepId)
    put("kind", kind)
    if (outcome != null) put("outcome", outcome)
    if (source != null) put("source", source)
    put("facts", facts)
    if (idempotencyKey != null) put("idempotencyKey", idempotencyKey)
    if (createdAt != null) put("createdAt", createdAt)
}

private fun HumanInteractionRecord.toJson(): Map<String, Any?> = buildMap {
    put("interactionId", interactionId)
    put("workflowId", workflowId)
    put("stepId", stepId)
    put("interactionType", interactionType)
    put("status", status)
    put("revision", revision)
    put("actions", payload["actions"])
    put("prompt", payload["prompt"])
    payload["submission"]?.let { put("submission", it) }
    (payload["response"] as? Map<*, *>)?.let { put("response", it) }
    // Phase 4 ask-step-question: surface the full Q&A and the attempt N -> N+1
    // link so Cockpit can display the question, the audited human answer and
    // the successor attempt of an `agent_question` interaction. Bounded — the
    // payload only carries schema-validated question fields, never secrets.
    if (interactionType == "agent_question") {
        put("namespaceId", namespaceId)
        listOf(
            "attemptId",
            "caseId",
            "questionType",
            "options",
            "recipientRole",
            "contextHash",
            "expiresAt",
            "answer",
            "actorId",
            "answeredAt",
            "successorAttemptId",
        ).forEach { key -> payload[key]?.let { put(key, it) } }
    }
}

