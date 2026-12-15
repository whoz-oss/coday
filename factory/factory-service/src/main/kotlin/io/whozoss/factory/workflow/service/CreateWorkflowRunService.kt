package io.whozoss.factory.workflow.service

import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.adapter.agentos.rootCaseTitle
import io.whozoss.factory.workflow.domain.ControllerExecutionInput
import io.whozoss.factory.workflow.domain.ControllerRequestInput
import io.whozoss.factory.workflow.domain.WorkflowStartCommand
import io.whozoss.factory.workflow.domain.WorkflowLaunchInputs
import io.whozoss.factory.workflow.domain.workflowException
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowIdentifiers
import org.springframework.stereotype.Service
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

sealed interface RunIdentity {
    data object Create : RunIdentity
    data class Relaunch(val sourceWorkflowId: String) : RunIdentity
}

/** Single application use case used by every trusted create-run boundary. */
@Service
class CreateWorkflowRunService(
    private val workflowService: WorkflowService,
    /**
     * Resolves the definition to run from the registry and the destination repository files, and enforces the
     * workstream `allowedWorkflowTypes` on every create path. Optional so narrow unit tests can omit it.
     */
    private val catalog: WorkflowDefinitionCatalog? = null,
) {
    data class Command(
        val workflowType: String,
        val title: String?,
        val initialRequest: String?,
        val parameters: Map<String, Any?> = emptyMap(),
        val idempotencyKey: String,
        /**
         * Amendment sequence this run's context is frozen against (Lot D schema
         * field). Carried through for completeness; amendment logic is Lot E.
         */
        val expectedAmendmentSeq: Long? = null,
        val definitionVersion: String? = null,
        val definitionHash: String? = null,
        val identity: RunIdentity = RunIdentity.Create,
        val relaunchOrigin: Map<String, Any?>? = null,
    )

    fun workflowIdFor(scope: TenantScope, namespaceId: String, identity: RunIdentity, idempotencyKey: String): String {
        val scopeSeed = "${scope.organizationId}|${scope.workstreamId}|$namespaceId"
        val seed = when (identity) {
            RunIdentity.Create -> "create-workflow-run|$scopeSeed|$idempotencyKey"
            is RunIdentity.Relaunch -> {
                if (!WorkflowIdentifiers.WORKFLOW_ID_PATTERN.matches(identity.sourceWorkflowId)) {
                    throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
                }
                "relaunch-workflow-run|$scopeSeed|${identity.sourceWorkflowId}|$idempotencyKey"
            }
        }
        return UUID.nameUUIDFromBytes(seed.toByteArray(StandardCharsets.UTF_8)).toString()
    }

    fun create(
        scope: TenantScope,
        namespaceId: String,
        actorId: String,
        caseId: String?,
        command: Command,
        repoRoot: String?,
    ): WorkflowHttpResult {
        val workflowType = command.workflowType.trim()
        if (workflowType.isEmpty() || workflowType.length > 128 || command.idempotencyKey.isBlank() || command.idempotencyKey.length > 256) {
            throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST)
        }
        val workflowId = workflowIdFor(scope, namespaceId, command.identity, command.idempotencyKey)
        val explicitTitle = command.title?.trim()?.takeIf { it.isNotEmpty() }?.also {
            if (it.length > TITLE_MAX) throw workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, "title must not exceed $TITLE_MAX characters.")
        }
        // Parameters are validated against the pinned definition by WorkflowService.start; only the run ticket is
        // needed here, to build the generated title.
        val ticket = WorkflowLaunchInputs.ticketOf(command.parameters)
        val initialRequest = command.initialRequest?.trim()?.takeIf { it.isNotEmpty() }?.also {
            if (it.length > INITIAL_REQUEST_MAX) {
                throw workflowException(
                    WorkflowErrorCodes.INVALID_START_REQUEST,
                    "initialRequest must not exceed $INITIAL_REQUEST_MAX characters.",
                )
            }
        }
        // Without an explicit title: ticket reference first, then an excerpt of the instruction. When there is nothing
        // at all the title stays blank here and WorkflowService.start names the run after its entry step (or its type)
        // once the pinned definition is known.
        val title = explicitTitle ?: rootCaseTitle(ticket, null, initialRequest).orEmpty()
        // Boundary check, conflict refusal and, for a repository-file definition, its copy into the registry (the pin).
        val pinned = catalog?.prepareLaunch(
            scope, namespaceId, actorId, workflowId, workflowType, command.definitionVersion, command.definitionHash,
        )
        val result = workflowService.start(
            scope,
            namespaceId,
            WorkflowStartCommand(
                workflowId,
                workflowType,
                title,
                ticket = ticket,
                controllerRequest = (initialRequest ?: "").let {
                    ControllerRequestInput(
                        text = it,
                        namespaceId = namespaceId,
                        observedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString(),
                        actorId = actorId,
                        source = INITIAL_REQUEST_SOURCE,
                    )
                },
                expectedAmendmentSeq = command.expectedAmendmentSeq,
                definitionVersion = pinned?.first ?: command.definitionVersion,
                definitionHash = pinned?.second ?: command.definitionHash,
                caseTitleExplicit = !command.title.isNullOrBlank(),
                launchInputs = command.parameters,
                relaunchOrigin = command.relaunchOrigin,
            ),
            ControllerExecutionInput(
                runtimeId = "factory-control-plane",
                kind = "agentos",
                agentId = "factory-runner",
                caseId = caseId,
                actorId = actorId,
                namespaceId = namespaceId,
            ),
            repoRoot,
            // The authenticated creator becomes the run owner: this service is only reached with the identity the
            // HTTP boundary authenticated (`actorId`), never one read from a request body.
            ownerExternalUserId = actorId,
        )
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        // The effective persisted title (a fallback may have been resolved by the start use case).
        val effectiveTitle = ((data["instance"] as? Map<*, *>)?.get("title") as? String)?.takeIf { it.isNotBlank() } ?: title
        return WorkflowHttpResult(
            result.status,
            data + mapOf(
                "workflowId" to workflowId,
                "title" to effectiveTitle,
                "created" to (data["created"] ?: false),
                "queued" to (data["queued"] ?: false),
                "idempotent" to (data["idempotent"] ?: false),
                "submissionId" to data["submissionId"],
                "submissionStatus" to data["submissionStatus"],
                "status" to data["submissionStatus"],
                "revision" to (data["revision"] ?: 1),
            ),
        )
    }

    companion object {
        internal const val TITLE_MAX = 200
        internal const val INITIAL_REQUEST_MAX = 4_000
        private const val INITIAL_REQUEST_SOURCE = "factory-create-run"
    }
}
