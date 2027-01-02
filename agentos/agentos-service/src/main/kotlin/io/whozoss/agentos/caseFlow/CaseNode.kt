package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.confirmation.ConfirmationDelegations
import io.whozoss.agentos.namespace.NamespaceNode
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.springframework.data.annotation.Version
import org.springframework.data.neo4j.core.schema.Id
import org.springframework.data.neo4j.core.schema.Node
import org.springframework.data.neo4j.core.schema.Relationship
import org.springframework.data.neo4j.core.schema.Relationship.Direction.OUTGOING
import java.time.Instant
import java.util.UUID

/**
 * Spring Data Neo4j projection for [Case].
 *
 * [version] carries optimistic locking and tells Spring Data whether a save creates the node: a
 * save based on a stale read is refused, and so is the creation of a case whose id already exists.
 *
 * [reasoningEffort] is stored as its enum name string and round-tripped via [ReasoningEffort.valueOf].
 *
 * [invitedAgentNames] is stored as a list property only when it is not empty, so that the nodes of cases without a
 * room carry no extra property.
 *
 * [delegation] is stored only when it is `false`: a node without it (every case created before the setting existed)
 * reads as `true`, so no migration is needed.
 */
@Node("Case")
data class CaseNode(
    @Id
    val id: String,
    val namespaceId: String,
    val status: String,
    val title: String,
    val parentCaseId: String? = null,
    val scheduledPromptId: String? = null,
    val originCaseId: String? = null,
    val continuedFromCaseId: String? = null,
    val runCostThreshold: Double? = null,
    val reasoningEffort: String? = null,
    val modelName: String? = null,
    val delegation: Boolean? = null,
    val summary: String? = null,
    val summaryMessageCount: Int? = null,
    val invitedAgentNames: List<String>? = null,
    val projectId: String? = null,
    // Enum name, stored only when the case sets it. Absent on existing nodes: reads as null.
    val confirmationDelegationMode: String? = null,
    val confirmationDelegationTools: List<String>? = null,
    val created: Instant = Instant.now(),
    val createdBy: String? = null,
    val modified: Instant = Instant.now(),
    val modifiedBy: String? = null,
    val removed: Boolean? = null,
    @Version val version: Long? = null,
    @Relationship(type = "BELONGS_TO", direction = OUTGOING)
    var namespace: NamespaceNode? = null,
) {
    fun toDomain(): Case =
        Case(
            metadata =
                EntityMetadata(
                    id = UUID.fromString(id),
                    created = created,
                    createdBy = createdBy,
                    modified = modified,
                    modifiedBy = modifiedBy,
                    removed = removed ?: false,
                    version = version,
                ),
            namespaceId = UUID.fromString(namespaceId),
            status = CaseStatus.valueOf(status),
            title = title,
            parentCaseId = parentCaseId?.let { UUID.fromString(it) },
            scheduledPromptId = scheduledPromptId?.let { UUID.fromString(it) },
            originCaseId = originCaseId?.let { UUID.fromString(it) },
            continuedFromCaseId = continuedFromCaseId?.let { UUID.fromString(it) },
            runCostThreshold = runCostThreshold,
            reasoningEffort = reasoningEffort?.let(ReasoningEffort::valueOf),
            modelName = modelName,
            delegation = delegation ?: true,
            summary = summary,
            summaryMessageCount = summaryMessageCount,
            invitedAgentNames = invitedAgentNames.orEmpty(),
            projectId = projectId?.let { UUID.fromString(it) },
            confirmationDelegation =
                confirmationDelegationMode?.let {
                    ConfirmationDelegations.fromStored(it, confirmationDelegationTools.orEmpty())
                },
        )

    companion object {
        fun fromDomain(case: Case): CaseNode =
            CaseNode(
                id = case.id.toString(),
                namespaceId = case.namespaceId.toString(),
                status = case.status.name,
                title = case.title,
                parentCaseId = case.parentCaseId?.toString(),
                scheduledPromptId = case.scheduledPromptId?.toString(),
                originCaseId = case.originCaseId?.toString(),
                continuedFromCaseId = case.continuedFromCaseId?.toString(),
                runCostThreshold = case.runCostThreshold,
                reasoningEffort = case.reasoningEffort?.name,
                modelName = case.modelName,
                delegation = case.delegation.takeUnless { it },
                summary = case.summary,
                summaryMessageCount = case.summaryMessageCount,
                invitedAgentNames = case.invitedAgentNames.takeIf { it.isNotEmpty() },
                projectId = case.projectId?.toString(),
                confirmationDelegationMode = case.confirmationDelegation?.mode?.name,
                confirmationDelegationTools = case.confirmationDelegation?.allowedTools?.takeIf { it.isNotEmpty() },
                created = case.metadata.created,
                createdBy = case.metadata.createdBy,
                modified = case.metadata.modified,
                modifiedBy = case.metadata.modifiedBy,
                removed = case.metadata.removed.takeIf { it },
                version = case.metadata.version,
            )
    }
}
