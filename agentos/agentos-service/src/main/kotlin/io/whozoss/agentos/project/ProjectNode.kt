package io.whozoss.agentos.project

import io.whozoss.agentos.sdk.api.project.ProjectVisibility
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.springframework.data.annotation.Version
import org.springframework.data.neo4j.core.schema.Id
import org.springframework.data.neo4j.core.schema.Node
import java.time.Instant
import java.time.Instant.now
import java.util.UUID

/**
 * Spring Data Neo4j projection for [Project]. [nameKey] is the lower-cased trimmed name, stored to look a name up
 * case-insensitively. [version] carries optimistic locking, as on [io.whozoss.agentos.caseFlow.CaseNode].
 * [visibility] holds the name of a [ProjectVisibility]: null (a project stored before the field existed) is read as
 * PUBLIC, so no migration is needed.
 * [archivedAt] and [archivedBy] are null for an active project, which every project stored before they existed is.
 */
@Node("Project")
data class ProjectNode(
    @Id
    val id: String,
    val namespaceId: String,
    val name: String,
    val nameKey: String,
    val description: String? = null,
    val visibility: String? = null,
    val archivedAt: Instant? = null,
    val archivedBy: String? = null,
    val created: Instant = now(),
    val createdBy: String? = null,
    val modified: Instant = now(),
    val modifiedBy: String? = null,
    val removed: Boolean? = null,
    @Version val version: Long? = null,
) {
    fun toDomain(): Project =
        Project(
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
            name = name,
            description = description,
            visibility = visibilityOf(visibility),
            archivedAt = archivedAt,
            archivedBy = archivedBy,
        )

    companion object {
        /** Null (stored before the field existed) is PUBLIC; a value this version does not know fails closed to PRIVATE. */
        fun visibilityOf(stored: String?): ProjectVisibility =
            when (stored) {
                null -> ProjectVisibility.PUBLIC
                else -> ProjectVisibility.entries.firstOrNull { it.name == stored } ?: ProjectVisibility.PRIVATE
            }

        fun fromDomain(project: Project): ProjectNode =
            ProjectNode(
                id = project.id.toString(),
                namespaceId = project.namespaceId.toString(),
                name = project.name,
                nameKey = project.nameKey,
                description = project.description,
                visibility = project.visibility.name,
                archivedAt = project.archivedAt,
                archivedBy = project.archivedBy,
                created = project.metadata.created,
                createdBy = project.metadata.createdBy,
                modified = project.metadata.modified,
                modifiedBy = project.metadata.modifiedBy,
                removed = project.metadata.removed.takeIf { it },
                version = project.metadata.version,
            )
    }
}
