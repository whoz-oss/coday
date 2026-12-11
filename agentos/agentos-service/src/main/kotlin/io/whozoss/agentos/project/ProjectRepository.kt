package io.whozoss.agentos.project

import io.whozoss.agentos.entity.EntityRepository
import io.whozoss.agentos.permissions.PermissionRelation
import java.util.UUID

/** Repository for [Project] persistence. The parent is the namespace id. */
interface ProjectRepository : EntityRepository<Project, UUID> {
    /** The non-removed project of [namespaceId] whose name is [name], ignoring case and surrounding spaces. */
    fun findByName(
        namespaceId: UUID,
        name: String,
    ): Project?

    /** The non-removed projects [userId] holds a direct ADMIN or MEMBER relation on, with that relation. */
    fun findWithDirectRelation(userId: UUID): Map<UUID, PermissionRelation>
}
