package io.whozoss.factory.workflow.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.factory.persistence.OrganizationScope
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.WorkflowCodeTransitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionStatuses
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowProjectionRecord
import io.whozoss.factory.workflow.domain.WorkflowStatuses
import io.whozoss.factory.workflow.domain.WorkflowStepStateRecord
import io.whozoss.factory.workflow.domain.WorkflowTransitionRequest
import io.whozoss.factory.workflow.domain.workflowException
import io.whozoss.factory.workflow.sse.WorkflowRunFinished
import io.whozoss.factory.workflow.sse.WorkflowRunFinishedNotifier
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Neo4j implementation of [WorkflowRepository].
 *
 * Replaces the retired `JdbcWorkflowRepository` for every definition, instance,
 * transition, step-state and projection call. The durable surface is one node
 * label per former table, the composite tenant key is the node id, and optimistic
 * locking is enforced by graph-native compare-and-swap statements. This adapter is
 * the authoritative bean for [WorkflowRepository].
 */
@Repository
@Primary
class Neo4jWorkflowRepository(
    private val definitions: SpringDataNeo4jWorkflowDefinitionRepository,
    private val instances: SpringDataNeo4jWorkflowInstanceRepository,
    private val projections: SpringDataNeo4jWorkflowProjectionRepository,
    private val stepStates: SpringDataNeo4jWorkflowStepStateRepository,
    private val transitions: SpringDataNeo4jWorkflowTransitionRepository,
    private val transitionAppender: WorkflowTransitionAppender,
    private val codeTransitions: SpringDataNeo4jWorkflowCodeTransitionRepository,
    private val objectMapper: ObjectMapper,
    private val archiveGuard: WorkflowDefinitionArchiveGuard,
    private val definitionCreator: WorkflowDefinitionCreator,
    private val runFinishedNotifier: WorkflowRunFinishedNotifier? = null,
) : WorkflowRepository {

    // ------------------------------------------------------------------
    // Definitions
    // ------------------------------------------------------------------

    override fun findDefinition(scope: OrganizationScope, workflowType: String, version: String): WorkflowDefinitionRecord? =
        definitions
            .findById(WorkflowDefinitionNode.compositeId(scope.organizationId, workflowType, version))
            .orElse(null)
            ?.toDomain(objectMapper)

    override fun listDefinitions(scope: OrganizationScope): List<WorkflowDefinitionRecord> =
        definitions.findAllByOrganization(scope.organizationId).map { it.toDomain(objectMapper) }

    @Transactional
    override fun saveDefinition(scope: OrganizationScope, record: WorkflowDefinitionRecord) {
        if (!definitionCreator.createIfAbsent(scope, record)) {
            val stored = findDefinition(scope, record.workflowType, record.version)
            if (stored?.status == WorkflowDefinitionStatuses.DEPRECATED) {
                throw workflowException(
                    WorkflowErrorCodes.WORKFLOW_DEFINITION_DEPRECATED,
                    "This version is archived. Register a new version; an archived version is never reactivated.",
                )
            }
            if (stored?.definitionHash != record.definitionHash) {
                throw workflowException(
                    "WORKFLOW_DEFINITION_ALREADY_EXISTS",
                    "This version already exists with different content. Register a new version; pinned definitions cannot be overwritten.",
                )
            }
        }
    }

    /**
     * Archives (soft-deletes) the definition: it is never removed from the store. Refused while a non-terminal run
     * pins it; idempotent on an already archived definition.
     */
    @Transactional
    override fun archiveDefinition(scope: OrganizationScope, workflowType: String, version: String): Boolean {
        val state = archiveGuard.lockState(scope.organizationId, workflowType, version) ?: return false
        if (state.status == WorkflowDefinitionStatuses.DEPRECATED) return true
        archiveGuard.assertNoActiveRuns(scope.organizationId, workflowType, version)
        archiveGuard.markDeprecated(scope.organizationId, workflowType, version, Instant.now())
        return true
    }

    override fun lockDefinitionPins(scope: TenantScope, versions: Map<String, String>, hashes: Map<String, String>) {
        archiveGuard.assertPinsAvailable(scope.organizationId, versions, hashes)
    }

    // ------------------------------------------------------------------
    // Governed instances
    // ------------------------------------------------------------------

    override fun findInstance(scope: TenantScope, namespaceId: String, workflowId: String): WorkflowInstanceRecord? =
        readInstance(scope, namespaceId, workflowId)

    override fun listInstances(scope: TenantScope, namespaceId: String): List<WorkflowInstanceRecord> =
        instances
            .findAllByScopeAndNamespaceAndStatus(scope.organizationId, scope.workstreamId, namespaceId, "active")
            .map { it.toDomain(objectMapper) }

    @Transactional
    override fun insertInstance(scope: TenantScope, record: WorkflowInstanceRecord): WorkflowInstanceRecord {
        val id = instanceId(scope, record.namespaceId, record.workflowId)
        val type = record.instance["workflowType"] as? String
        val version = record.instance["definitionVersion"] as? String
        // The definition pin lock is the FIRST write of the transaction, as in archiveDefinition: both sides
        // serialize on the same lock before touching anything else, so they wait for each other instead of
        // interleaving. Taking the lock does not refuse anything: an idempotent replay stays allowed below.
        if (type != null && version != null) archiveGuard.lock(scope.organizationId, type, version)
        val existing = instances.findById(id).orElse(null)
        if (existing != null) {
            if (existing.creationCommandHash != record.creationCommandHash) {
                throw workflowException(WorkflowErrorCodes.WORKFLOW_IDENTITY_CONFLICT)
            }
            return existing.toDomain(objectMapper)
        }
        if (type != null && version != null) {
            archiveGuard.assertPinsAvailable(scope.organizationId, mapOf(type to version),
                (record.instance["definitionHash"] as? String)?.let { mapOf(type to it) }.orEmpty())
        }
        instances.save(WorkflowInstanceNode.fromDomain(scope, record, objectMapper))
        return readInstance(scope, record.namespaceId, record.workflowId) ?: record
    }

    override fun updateInstance(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        expectedRevision: Int,
        next: WorkflowInstanceRecord,
    ): Boolean {
        val updated = instances.casUpdateInstance(
            id = instanceId(scope, namespaceId, workflowId),
            expectedRevision = expectedRevision,
            revision = next.revision,
            status = next.status,
            instance = objectMapper.writeJson(next.instance),
            projection = objectMapper.writeJson(next.projection),
            updatedAt = Instant.now(),
        )
        return updated > 0
    }

    override fun setInstanceStatus(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        from: String,
        to: String,
    ): Boolean =
        instances.casUpdateInstanceStatus(
            id = instanceId(scope, namespaceId, workflowId),
            fromStatus = from,
            toStatus = to,
            updatedAt = Instant.now(),
        ) > 0

    override fun reserveRootCase(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        candidateRootCaseId: String,
    ): String? {
        // The atomic CAS (WHERE rootCaseId IS NULL) decides the winner; either
        // way, re-reading the instance returns the effective, unique root case.
        instances.reserveRootCase(
            id = instanceId(scope, namespaceId, workflowId),
            rootCaseId = candidateRootCaseId,
            updatedAt = Instant.now(),
        )
        return readInstance(scope, namespaceId, workflowId)?.rootCaseId
    }

    override fun incrementAmendmentSeq(scope: TenantScope, namespaceId: String, workflowId: String): Long =
        instances.incrementAmendmentSeq(instanceId(scope, namespaceId, workflowId), Instant.now()) ?: 0L

    override fun deleteInstance(scope: TenantScope, namespaceId: String, workflowId: String): Boolean {
        val id = instanceId(scope, namespaceId, workflowId)
        if (!instances.existsById(id)) return false
        instances.deleteById(id)
        return true
    }

    private fun readInstance(scope: TenantScope, namespaceId: String, workflowId: String): WorkflowInstanceRecord? =
        instances
            .findById(instanceId(scope, namespaceId, workflowId))
            .orElse(null)
            ?.takeIf { it.organizationId == scope.organizationId && it.workstreamId == scope.workstreamId }
            ?.toDomain(objectMapper)

    private fun instanceId(scope: TenantScope, namespaceId: String, workflowId: String): String =
        WorkflowInstanceNode.compositeId(scope.organizationId, scope.workstreamId, namespaceId, workflowId)

    // ------------------------------------------------------------------
    // Transition logs
    // ------------------------------------------------------------------

    override fun appendTransition(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        transitionId: String,
        request: WorkflowTransitionRequest,
        fromStepId: String?,
        toStepId: String,
        payload: Map<String, Any?>,
    ) {
        val id = WorkflowTransitionNode.compositeId(
            scope.organizationId,
            scope.workstreamId,
            namespaceId,
            workflowId,
            transitionId,
        )
        val node = WorkflowTransitionNode.fromDomain(
            scope = scope,
            namespaceId = namespaceId,
            workflowId = workflowId,
            transitionId = transitionId,
            fromStepId = fromStepId,
            toStepId = toStepId,
            eventName = request.requestedStatus,
            payload = payload,
            objectMapper = objectMapper,
        )
        transitionAppender.appendIfAbsent(node)
    }

    override fun listTransitionTimestamps(scope: TenantScope, namespaceId: String, workflowId: String): List<String> =
        transitions
            .findAllByInstance(scope.organizationId, scope.workstreamId, namespaceId, workflowId)
            .map { it.createdAt.toString() }

    // ------------------------------------------------------------------
    // Per-step DAG state
    // ------------------------------------------------------------------

    override fun findStepStates(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
    ): List<WorkflowStepStateRecord> =
        stepStates
            .findAllByInstance(scope.organizationId, scope.workstreamId, namespaceId, workflowId)
            .map { it.toDomain(objectMapper) }

    override fun findStepStatesByStatus(status: String, limit: Int): List<ScopedStepState> =
        stepStates.findAllByStatus(status, limit.coerceIn(1, 1_000)).map {
            ScopedStepState(TenantScope(it.organizationId, it.workstreamId), it.toDomain(objectMapper))
        }

    override fun upsertStepState(scope: TenantScope, record: WorkflowStepStateRecord): WorkflowStepStateRecord {
        val id = WorkflowStepStateNode.compositeId(
            scope.organizationId,
            scope.workstreamId,
            record.namespaceId,
            record.workflowId,
            record.stepId,
        )
        val existing = stepStates.findById(id).orElse(null)
        val now = Instant.now()
        val node = if (existing == null) {
            WorkflowStepStateNode.fromDomain(scope, record, revision = 1, objectMapper = objectMapper)
        } else {
            existing.copy(
                status = record.status,
                payload = objectMapper.writeJson(record.payload),
                revision = existing.revision + 1,
                updatedAt = now,
            )
        }
        stepStates.save(node)
        return node.toDomain(objectMapper)
    }

    override fun replaceStepStateIfUnchanged(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        expectedRevision: Int,
        expectedStatuses: List<String>,
        status: String,
        payload: Map<String, Any?>,
    ): Boolean =
        stepStates.replaceIfUnchanged(
            id = WorkflowStepStateNode.compositeId(
                scope.organizationId,
                scope.workstreamId,
                namespaceId,
                workflowId,
                stepId,
            ),
            expectedRevision = expectedRevision,
            expectedStatuses = expectedStatuses,
            status = status,
            payload = objectMapper.writeJson(payload),
            updatedAt = Instant.now(),
        ) > 0

    override fun blockStepIfUnchanged(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        expectedRevision: Int,
        fromStatuses: List<String>,
        payload: Map<String, Any?>,
    ): Boolean =
        replaceStepStateIfUnchanged(
            scope = scope,
            namespaceId = namespaceId,
            workflowId = workflowId,
            stepId = stepId,
            expectedRevision = expectedRevision,
            expectedStatuses = fromStatuses,
            status = WorkflowStatuses.BLOCKED,
            payload = payload,
        )

    override fun updateStepStatus(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        expectedRevision: Int,
        nextStatus: String,
        payload: Map<String, Any?>,
    ): Boolean =
        stepStates.casUpdateStatus(
            id = WorkflowStepStateNode.compositeId(
                scope.organizationId,
                scope.workstreamId,
                namespaceId,
                workflowId,
                stepId,
            ),
            expectedRevision = expectedRevision,
            status = nextStatus,
            payload = objectMapper.writeJson(payload),
            updatedAt = Instant.now(),
        ) > 0

    override fun claimStep(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        fromStatuses: List<String>,
        payload: Map<String, Any?>,
    ): Boolean =
        stepStates.casClaimStep(
            id = WorkflowStepStateNode.compositeId(
                scope.organizationId,
                scope.workstreamId,
                namespaceId,
                workflowId,
                stepId,
            ),
            fromStatuses = fromStatuses,
            status = "running",
            payload = objectMapper.writeJson(payload),
            updatedAt = Instant.now(),
        ) > 0

    override fun appendCodeTransition(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        record: WorkflowCodeTransitionRecord,
    ) {
        val id = WorkflowCodeTransitionNode.compositeId(
            scope.organizationId,
            scope.workstreamId,
            namespaceId,
            workflowId,
            record.codeTransitionId,
        )
        if (codeTransitions.existsById(id)) return
        codeTransitions.save(
            WorkflowCodeTransitionNode.fromDomain(scope, namespaceId, workflowId, record, objectMapper),
        )
    }

    override fun listCodeTransitions(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
    ): List<WorkflowCodeTransitionRecord> =
        codeTransitions
            .findAllByInstance(scope.organizationId, scope.workstreamId, namespaceId, workflowId)
            .map { it.toDomain(objectMapper) }

    // ------------------------------------------------------------------
    // Declarative projection store
    // ------------------------------------------------------------------

    override fun findProjection(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
    ): WorkflowProjectionRecord? =
        readProjection(scope, namespaceId, workflowId)

    override fun listProjections(
        scope: TenantScope,
        namespaceId: String?,
        lifecycleState: String,
    ): List<WorkflowProjectionRecord> =
        projections
            .findAllByScopeAndLifecycle(
                scope.organizationId,
                scope.workstreamId,
                namespaceId?.takeIf { it.isNotBlank() },
                lifecycleState,
            )
            .map { it.toDomain(objectMapper) }

    @Transactional
    override fun publishProjection(
        scope: TenantScope,
        record: WorkflowProjectionRecord,
        expectedRevision: Int?,
    ): ProjectionPublishResult {
        val id = projectionId(scope, record.namespaceId, record.workflowId)
        if (projections.findById(id).orElse(null) == null) {
            if (expectedRevision != null && expectedRevision != 0) {
                return ProjectionPublishResult.Conflict(WorkflowErrorCodes.REVISION_CONFLICT)
            }
            projections.save(
                WorkflowProjectionNode.fromDomain(
                    scope = scope,
                    record = record,
                    revision = 1,
                    lifecycleState = "active",
                    objectMapper = objectMapper,
                ),
            )
            return ProjectionPublishResult.Changed(record.copy(revision = 1, lifecycleState = "active"))
        }
        projections.lockForUpdate(id)
        val existing = projections.findById(id).orElse(null)
            ?: return ProjectionPublishResult.Conflict(WorkflowErrorCodes.WORKFLOW_NOT_FOUND)
        val current = existing.toDomain(objectMapper)
        if (current.lifecycleState == "purged") {
            return ProjectionPublishResult.Conflict(WorkflowErrorCodes.WORKFLOW_PURGED)
        }
        if (expectedRevision != null && expectedRevision != current.revision) {
            return ProjectionPublishResult.Conflict(WorkflowErrorCodes.REVISION_CONFLICT)
        }
        val incomingRevision = (record.instance?.get("revision") as? Number)?.toLong()
        val storedRevision = (current.instance?.get("revision") as? Number)?.toLong()
        if (incomingRevision != null && storedRevision != null && incomingRevision < storedRevision) {
            return ProjectionPublishResult.Idempotent(current)
        }
        if (current.projectionHash == record.projectionHash && current.status == record.status) {
            return ProjectionPublishResult.Idempotent(current)
        }
        val transitioned = !WorkflowStatuses.isTerminal(current.status) && WorkflowStatuses.isTerminal(record.status)
        val nextRevision = current.revision + 1
        // Known, accepted window: `existing.displayTitle` is read above and the whole node is saved below, so a
        // rename landing in between can be overwritten. A rename is a retryable display action; a Cypher-level
        // merge of the title is a follow-up.
        projections.save(
            WorkflowProjectionNode.fromDomain(
                scope = scope,
                record = record,
                revision = nextRevision,
                lifecycleState = current.lifecycleState,
                objectMapper = objectMapper,
                createdAt = existing.createdAt,
                // A re-publication (sequencer, transition) never wipes a rename.
                displayTitle = existing.displayTitle,
            ),
        )
        if (transitioned) {
            runFinishedNotifier?.notify(WorkflowRunFinished(scope, record.namespaceId, record.workflowId, record.status))
        }
        return ProjectionPublishResult.Changed(record.copy(revision = nextRevision, displayTitle = existing.displayTitle))
    }

    override fun setProjectionLifecycle(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        from: List<String>,
        to: String,
    ): Boolean =
        projections.casUpdateLifecycle(
            id = projectionId(scope, namespaceId, workflowId),
            fromStates = from,
            toState = to,
            updatedAt = Instant.now(),
        ) > 0

    override fun setProjectionDisplayTitle(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        title: String,
    ): Boolean =
        projections.casUpdateDisplayTitle(
            id = projectionId(scope, namespaceId, workflowId),
            title = title,
            updatedAt = Instant.now(),
        ) > 0

    override fun deleteProjectionLifecycle(scope: TenantScope, namespaceId: String, workflowId: String): Boolean {
        val id = projectionId(scope, namespaceId, workflowId)
        if (!projections.existsById(id)) return false
        projections.deleteById(id)
        return true
    }

    private fun readProjection(scope: TenantScope, namespaceId: String, workflowId: String): WorkflowProjectionRecord? =
        projections
            .findById(projectionId(scope, namespaceId, workflowId))
            .orElse(null)
            ?.takeIf { it.organizationId == scope.organizationId && it.workstreamId == scope.workstreamId }
            ?.toDomain(objectMapper)

    private fun projectionId(scope: TenantScope, namespaceId: String, workflowId: String): String =
        WorkflowProjectionNode.compositeId(scope.organizationId, scope.workstreamId, namespaceId, workflowId)
}
