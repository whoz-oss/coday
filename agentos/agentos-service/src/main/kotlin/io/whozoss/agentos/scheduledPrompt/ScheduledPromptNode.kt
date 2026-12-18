package io.whozoss.agentos.scheduledPrompt

import tools.jackson.core.type.TypeReference
import tools.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.persistence.OverlayKeyEncoding
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerEndType
import io.whozoss.agentos.util.toSlug
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerUnit
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.springframework.data.annotation.CreatedBy
import org.springframework.data.annotation.CreatedDate
import org.springframework.data.annotation.LastModifiedBy
import org.springframework.data.annotation.LastModifiedDate
import org.springframework.data.annotation.Version
import org.springframework.data.neo4j.core.schema.Id
import org.springframework.data.neo4j.core.schema.Node
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

/**
 * Spring Data Neo4j projection for [ScheduledPrompt].
 *
 * SDN does not support nested data-class properties, so [Recurrence] and [Planning]
 * are **flattened** into scalar / list fields on this node class.
 * [toDomain] reconstructs the nested objects; [fromDomain] flattens them back.
 *
 * ### Stored as strings
 *
 * [unit] and [endType] are stored as the enum name (e.g. "WEEK", "NEVER").
 * [days] is stored as a list of [DayOfWeek] names (e.g. ["MONDAY", "FRIDAY"]).
 * [timeUtc] is stored as [LocalTime] (SDN converts to ISO-8601 "HH:mm:ss" string).
 * [startDate] and [endDate] are stored as [LocalDate] (SDN converts to ISO-8601).
 *
 * ### Soft-delete
 *
 * [removed] is null for active, true for soft-deleted.
 * Always filter with `WHERE NOT COALESCE(removed, false)`.
 *
 * ### tripleKey
 *
 * Denormalised discriminator for the (namespaceId, userId, name) UNIQUE constraint.
 */
@Node("ScheduledPrompt")
data class ScheduledPromptNode(
    @Id val id: String,
    val namespaceId: String? = null,
    val userId: String? = null,
    val agentConfigId: String,
    val promptTemplateId: String,
    val name: String,
    val description: String? = null,
    // --- Recurrence fields (flattened) ---
    val unit: String,
    val days: List<String> = emptyList(),
    /** Null on nodes written before the interval existed: read as 1 (or legacy `every` if present). */
    val interval: Int? = null,
    /** Legacy interval field written before #1935; read-only fallback in [toDomain], never written. */
    val every: Int? = null,
    val timeUtc: LocalTime,
    // --- Planning fields (flattened) ---
    val startDate: LocalDate,
    val endType: String,
    val endDate: LocalDate? = null,
    val maxOccurrenceCount: Int? = null,
    // --- Common ---
    val enabled: Boolean = true,
    /** Null on nodes written before the option existed: read as false. */
    val worktree: Boolean? = null,
    /** Null on nodes written before the option existed: read as empty (all members). */
    val targetUserIds: List<String>? = null,
    val nextRunAt: Instant,
    val lastRunAt: Instant? = null,
    val tripleKey: String,
    @Version val version: Long? = null,
    @CreatedDate val created: Instant = Instant.now(),
    @CreatedBy val createdBy: String? = null,
    @LastModifiedDate val modified: Instant = Instant.now(),
    @LastModifiedBy val modifiedBy: String? = null,
    val removed: Boolean? = null,
    val externalMetadataJson: String? = null,
    val flowConfigurationJson: String? = null,
) {
    fun toDomain(): ScheduledPrompt =
        ScheduledPrompt(
            metadata = EntityMetadata(
                id = UUID.fromString(id),
                created = created,
                createdBy = createdBy,
                modified = modified,
                modifiedBy = modifiedBy,
                removed = removed ?: false,
                version = version,
            ),
            namespaceId = namespaceId?.let { UUID.fromString(it) },
            userId = userId?.let { UUID.fromString(it) },
            agentConfigId = UUID.fromString(agentConfigId),
            promptTemplateId = UUID.fromString(promptTemplateId),
            name = name,
            description = description,
            recurrence = Recurrence(
                unit = SchedulerUnit.valueOf(unit),
                days = days.map { DayOfWeek.valueOf(it) },
                interval = interval ?: every ?: 1,
                timeUtc = timeUtc,
            ),
            planning = Planning(
                startDate = startDate,
                endType = SchedulerEndType.valueOf(endType),
                endDate = endDate,
                maxOccurrenceCount = maxOccurrenceCount,
            ),
            enabled = enabled,
            worktree = worktree ?: false,
            targetUserIds = targetUserIds.orEmpty().map { UUID.fromString(it) },
            nextRunAt = nextRunAt,
            lastRunAt = lastRunAt,
            externalMetadata = externalMetadataJson?.let { MAPPER.readValue(it, EXTERNAL_METADATA_TYPE) },
            flowConfiguration = flowConfigurationJson?.let { MAPPER.readTree(it) },
        )

    companion object {
        private val MAPPER = jacksonObjectMapper()
        private val EXTERNAL_METADATA_TYPE = object : TypeReference<Map<String, Any?>>() {}

        fun computeTripleKey(namespaceId: UUID?, userId: UUID?, name: String): String =
            OverlayKeyEncoding.activeKey(namespaceId, userId, name.toSlug())

        fun tombstoneTripleKey(id: String): String = OverlayKeyEncoding.tombstoneKey(id)

        fun fromDomain(scheduledPrompt: ScheduledPrompt): ScheduledPromptNode =
            ScheduledPromptNode(
                id = scheduledPrompt.id.toString(),
                namespaceId = scheduledPrompt.namespaceId?.toString(),
                userId = scheduledPrompt.userId?.toString(),
                agentConfigId = scheduledPrompt.agentConfigId.toString(),
                promptTemplateId = scheduledPrompt.promptTemplateId.toString(),
                name = scheduledPrompt.name,
                description = scheduledPrompt.description,
                unit = scheduledPrompt.recurrence.unit.name,
                days = scheduledPrompt.recurrence.days.map { it.name },
                interval = scheduledPrompt.recurrence.interval,
                timeUtc = scheduledPrompt.recurrence.timeUtc,
                startDate = scheduledPrompt.planning.startDate,
                endType = scheduledPrompt.planning.endType.name,
                endDate = scheduledPrompt.planning.endDate,
                maxOccurrenceCount = scheduledPrompt.planning.maxOccurrenceCount,
                enabled = scheduledPrompt.enabled,
                worktree = scheduledPrompt.worktree,
                targetUserIds = scheduledPrompt.targetUserIds.map { it.toString() },
                nextRunAt = scheduledPrompt.nextRunAt,
                lastRunAt = scheduledPrompt.lastRunAt,
                tripleKey = computeTripleKey(scheduledPrompt.namespaceId, scheduledPrompt.userId, scheduledPrompt.name),
                version = scheduledPrompt.metadata.version,
                created = scheduledPrompt.metadata.created,
                createdBy = scheduledPrompt.metadata.createdBy,
                modified = scheduledPrompt.metadata.modified,
                modifiedBy = scheduledPrompt.metadata.modifiedBy,
                removed = scheduledPrompt.metadata.removed.takeIf { it },
                externalMetadataJson = scheduledPrompt.externalMetadata?.let { MAPPER.writeValueAsString(it) },
                flowConfigurationJson = scheduledPrompt.flowConfiguration?.let { MAPPER.writeValueAsString(it) },
            )
    }
}

