package io.whozoss.agentos.project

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
 */
@Node("Project")
data class ProjectNode(
    @Id
    val id: String,
    val namespaceId: String,
    val name: String,
    val nameKey: String,
    val description: String? = null,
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
        )

    companion object {
        fun fromDomain(project: Project): ProjectNode =
            ProjectNode(
                id = project.id.toString(),
                namespaceId = project.namespaceId.toString(),
                name = project.name,
                nameKey = project.nameKey,
                description = project.description,
                created = project.metadata.created,
                createdBy = project.metadata.createdBy,
                modified = project.metadata.modified,
                modifiedBy = project.metadata.modifiedBy,
                removed = project.metadata.removed.takeIf { it },
                version = project.metadata.version,
            )
    }
}
