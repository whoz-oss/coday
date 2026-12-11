package io.whozoss.agentos.project

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.sdk.api.project.ProjectVisibility
import io.whozoss.agentos.sdk.entity.Entity
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID

/**
 * A project: a siloed sub-space of a [namespaceId], with its own cases, files and memory.
 *
 * Unrelated to the Coday local project / worktree. Membership is a `(User)-[:ADMIN|MEMBER]->(Project)` edge, see
 * [ProjectAccessPolicy].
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
) : Entity {
    /** Lower-cased trimmed name, the key of the uniqueness rule of a namespace. */
    val nameKey: String get() = nameKeyOf(name)

    companion object {
        fun nameKeyOf(name: String): String = name.trim().lowercase()
    }
}
