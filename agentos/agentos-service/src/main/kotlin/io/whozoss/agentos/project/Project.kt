package io.whozoss.agentos.project

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.sdk.api.project.ProjectVisibility
import io.whozoss.agentos.sdk.entity.Entity
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.time.Instant
import java.util.UUID

/**
 * A project: a siloed sub-space of a [namespaceId], with its own cases, files and memory.
 *
 * Unrelated to the Coday local project / worktree. Membership is a `(User)-[:ADMIN|MEMBER]->(Project)` edge, see
 * [ProjectAccessPolicy].
 *
 * [archivedAt] only decides where the project is listed (an Archives folder instead of the main list): an archived
 * project keeps working, its name stays taken, and nothing about its cases, files or members changes. Null (every project
 * stored before the field existed) is an active project, so no migration is needed. [archivedBy] is the id of the user
 * who archived it.
 *
 * @JsonIgnoreProperties(ignoreUnknown = true) for the same reason as [io.whozoss.agentos.caseFlow.Case]: the [Entity]
 * interface exposes a computed `id`.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class Project(
    override val metadata: EntityMetadata = EntityMetadata(),
    val namespaceId: UUID,
    val name: String,
    val description: String? = null,
    val visibility: ProjectVisibility = ProjectVisibility.PUBLIC,
    val archivedAt: Instant? = null,
    val archivedBy: String? = null,
) : Entity {
    /** True when the project is listed under Archives. */
    val archived: Boolean get() = archivedAt != null

    /** Lower-cased trimmed name, the key of the uniqueness rule of a namespace. */
    val nameKey: String get() = nameKeyOf(name)

    companion object {
        fun nameKeyOf(name: String): String = name.trim().lowercase()
    }
}
