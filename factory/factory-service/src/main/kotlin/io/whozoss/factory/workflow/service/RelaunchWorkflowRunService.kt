package io.whozoss.factory.workflow.service

import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.CanonicalHash
import io.whozoss.factory.workflow.domain.WorkflowDefinitionStatuses
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowException
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowLaunchInputs
import io.whozoss.factory.workflow.domain.WorkflowTicket
import io.whozoss.factory.workflow.domain.workflowException
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import org.springframework.stereotype.Service

@Service
class RelaunchWorkflowRunService(
    private val repository: WorkflowRepository,
    private val createWorkflowRunService: CreateWorkflowRunService,
) {
    data class Inherited(
        val workflowType: String,
        val definitionVersion: String,
        val definitionHash: String,
        val ticket: String?,
        val launchInputs: Map<String, Any?>,
        val explicitTitle: String?,
        val initialRequest: String?,
    )

    data class RelaunchOverrides(
        val titleSet: Boolean = false,
        val title: String? = null,
        val initialRequestSet: Boolean = false,
        val initialRequest: String? = null,
    ) {
        fun validate() {
            if ((title?.trim()?.length ?: 0) > CreateWorkflowRunService.TITLE_MAX) {
                throw workflowException(
                    WorkflowErrorCodes.INVALID_START_REQUEST,
                    "title must not exceed ${CreateWorkflowRunService.TITLE_MAX} characters.",
                )
            }
            if ((initialRequest?.trim()?.length ?: 0) > CreateWorkflowRunService.INITIAL_REQUEST_MAX) {
                throw workflowException(
                    WorkflowErrorCodes.INVALID_START_REQUEST,
                    "initialRequest must not exceed ${CreateWorkflowRunService.INITIAL_REQUEST_MAX} characters.",
                )
            }
        }
    }

    data class RelaunchPlan(
        val sourceWorkflowId: String,
        val targetWorkflowId: String,
        val replay: Boolean,
        val workflowType: String,
        val command: CreateWorkflowRunService.Command,
    )

    /**
     * Read-only preparation. Concurrent first attempts use the existing create-run insert fence.
     * A remove followed by purge between this read and start's lookup can still recreate the id;
     * closing that existing create-run race requires a common start/purge fence.
     */
    fun prepare(
        scope: TenantScope,
        namespaceId: String,
        sourceWorkflowId: String,
        overrides: RelaunchOverrides,
        idempotencyKey: String,
    ): RelaunchPlan {
        overrides.validate()
        val identity = RunIdentity.Relaunch(sourceWorkflowId)
        val target = createWorkflowRunService.workflowIdFor(scope, namespaceId, identity, idempotencyKey)
        val fingerprint = buildMap<String, Any?> {
            put("sourceWorkflowId", sourceWorkflowId)
            if (overrides.titleSet) put("title", overrides.title?.trim())
            if (overrides.initialRequestSet) put("initialRequest", overrides.initialRequest?.trim())
        }
        val requestHash = CanonicalHash.canonicalHash(fingerprint)
        val origin = mapOf("sourceWorkflowId" to sourceWorkflowId, "requestHash" to requestHash)
        val existing = repository.findInstance(scope, namespaceId, target)
        val inherited = if (existing != null) {
            if (existing.instance["relaunchOrigin"] != origin) {
                throw workflowException(WorkflowErrorCodes.WORKFLOW_IDENTITY_CONFLICT)
            }
            if (existing.status != "active") {
                throw WorkflowException(
                    WorkflowErrorCodes.WORKFLOW_REMOVED,
                    "The run created by this relaunch was removed.",
                    409,
                    mapOf("workflowId" to target),
                )
            }
            readInherited(existing, null, false)
        } else {
            repository.findProjection(scope, namespaceId, target)?.let { projection ->
                val code = when (projection.lifecycleState) {
                    "purged" -> WorkflowErrorCodes.WORKFLOW_PURGED
                    "removed" -> WorkflowErrorCodes.WORKFLOW_REMOVED
                    else -> throw workflowException(WorkflowErrorCodes.WORKFLOW_IDENTITY_CONFLICT)
                }
                throw WorkflowException(
                    code,
                    "The run created by this relaunch was removed or purged; use a new Idempotency-Key to relaunch again.",
                    409,
                    mapOf("workflowId" to target),
                )
            }
            val source = loadSource(scope, namespaceId, sourceWorkflowId)
            source.copy(
                explicitTitle = if (overrides.titleSet) {
                    overrides.title?.trim()?.takeIf { it.isNotEmpty() }
                } else source.explicitTitle,
                initialRequest = if (overrides.initialRequestSet) {
                    overrides.initialRequest?.trim()?.takeIf { it.isNotEmpty() }
                } else source.initialRequest,
            )
        }
        val command = CreateWorkflowRunService.Command(
            workflowType = inherited.workflowType,
            title = inherited.explicitTitle,
            initialRequest = inherited.initialRequest,
            parameters = parameters(inherited),
            idempotencyKey = idempotencyKey,
            definitionVersion = inherited.definitionVersion,
            definitionHash = inherited.definitionHash,
            identity = identity,
            relaunchOrigin = origin,
        )
        return RelaunchPlan(sourceWorkflowId, target, existing != null, inherited.workflowType, command)
    }

    fun execute(
        scope: TenantScope,
        namespaceId: String,
        actorId: String,
        plan: RelaunchPlan,
        repoRoot: String?,
    ): WorkflowHttpResult {
        val result = createWorkflowRunService.create(scope, namespaceId, actorId, null, plan.command, repoRoot)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        return WorkflowHttpResult(result.status, data + ("sourceWorkflowId" to plan.sourceWorkflowId))
    }

    private fun parameters(inherited: Inherited): Map<String, Any?> =
        inherited.launchInputs + (inherited.ticket?.let { mapOf("ticket" to it) } ?: emptyMap())

    private fun loadSource(scope: TenantScope, namespaceId: String, sourceId: String): Inherited {
        val projection = repository.findProjection(scope, namespaceId, sourceId)
        val instance = repository.findInstance(scope, namespaceId, sourceId)
        if (projection?.lifecycleState == "purged") {
            throw WorkflowException(WorkflowErrorCodes.WORKFLOW_PURGED, "The source run was purged.", 409)
        }
        if (projection?.lifecycleState == "removed" || instance?.status == "removed") {
            throw WorkflowException(WorkflowErrorCodes.WORKFLOW_REMOVED, "The source run was removed.", 409)
        }
        if (instance == null) {
            if (projection != null && projection.governanceMode == null) {
                throw WorkflowException(
                    WorkflowErrorCodes.ACTION_NOT_ALLOWED,
                    "Only a governed workflow run can be relaunched.",
                    409,
                )
            }
            throw workflowException(WorkflowErrorCodes.WORKFLOW_NOT_FOUND)
        }
        if (parentRunIdOf(instance) != null) {
            throw WorkflowException(
                WorkflowErrorCodes.ACTION_NOT_ALLOWED,
                "A parent Run fragment cannot be relaunched on its own.",
                409,
            )
        }
        val inherited = readInherited(instance, projection?.displayTitle, true)
        val definition = repository.findDefinition(scope, inherited.workflowType, inherited.definitionVersion)
            ?: throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_NOT_FOUND)
        if (definition.definitionHash != inherited.definitionHash) {
            throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_MISMATCH)
        }
        if (definition.status == WorkflowDefinitionStatuses.DEPRECATED) {
            throw workflowException(
                WorkflowErrorCodes.WORKFLOW_DEFINITION_DEPRECATED,
                "The workflow definition '${inherited.workflowType}@${inherited.definitionVersion}' is archived " +
                    "and cannot be used for a new run.",
            )
        }
        try {
            WorkflowLaunchInputs.validate(WorkflowLaunchInputs.declaredInputs(definition.definition), parameters(inherited))
        } catch (error: WorkflowException) {
            if (error.errorCode != WorkflowErrorCodes.INVALID_START_REQUEST) throw error
            throw WorkflowException(
                WorkflowErrorCodes.RELAUNCH_INPUTS_INCOMPATIBLE,
                "The source run cannot be relaunched: its recorded inputs do not satisfy its pinned definition " +
                    "(${error.message}).",
                409,
                mapOf("sourceWorkflowId" to sourceId, "definitionVersion" to inherited.definitionVersion),
            )
        }
        return inherited
    }

    /**
     * A renamed source title is shown as `<reference> <title>`. The relaunched run prefixes the ticket reference to
     * its explicit title again, so a leading reference is removed here to appear exactly once. A title that is the
     * reference alone yields `null` (regenerated). Only applied to a source display title: a replay re-reads the
     * stored title of its own target, which must stay byte-identical to keep the creation hash.
     */
    private fun withoutTicketReference(title: String, ticket: String?): String? {
        val reference = WorkflowTicket.displayReference(ticket)
        val trimmed = title.trim()
        return when {
            reference == null -> trimmed
            trimmed == reference -> null
            trimmed.startsWith("$reference ") -> trimmed.removePrefix(reference).trim().takeIf { it.isNotEmpty() }
            else -> trimmed
        }
    }

    private fun readInherited(
        record: WorkflowInstanceRecord,
        displayTitle: String?,
        useDisplayTitle: Boolean,
    ): Inherited {
        val instance = record.instance
        fun required(key: String) = (instance[key] as? String)?.takeIf { it.isNotBlank() }
            ?: throw WorkflowException(WorkflowErrorCodes.ACTION_NOT_ALLOWED, "The source run has no $key.", 409)
        val relations = instance["relations"] as? Map<*, *>
        val ticket = (instance["ticket"] as? String)?.takeIf { it.isNotBlank() }
            ?: (relations?.get("ticket") as? String)?.takeIf { it.isNotBlank() }
        val inputs = (instance["launchInputs"] as? Map<*, *>)?.entries
            ?.associate { it.key.toString() to it.value } ?: emptyMap()
        val title = when {
            useDisplayTitle && !displayTitle.isNullOrBlank() -> withoutTicketReference(displayTitle, ticket)
            instance["caseTitleExplicit"] == false -> null
            // A source created before explicit-title tracking shows its stored title, possibly prefixed with the
            // reference by the former rule: strip it on the source path only. A replay (useDisplayTitle == false)
            // re-reads the stored title of its own target, which must stay byte-identical to keep the creation hash.
            useDisplayTitle && !instance.containsKey("caseTitleExplicit") ->
                (instance["title"] as? String)?.let { withoutTicketReference(it, ticket) }
            else -> instance["title"] as? String
        }
        val text = ((instance["controllerRequest"] as? Map<*, *>)?.get("text") as? String)
            ?.trim()?.takeIf { it.isNotEmpty() }
        return Inherited(
            required("workflowType"),
            required("definitionVersion"),
            required("definitionHash"),
            ticket,
            inputs,
            title,
            text,
        )
    }
}
