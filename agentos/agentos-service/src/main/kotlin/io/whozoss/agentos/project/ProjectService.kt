package io.whozoss.agentos.project

import io.whozoss.agentos.entity.EntityService
import io.whozoss.agentos.permissions.PermissionRelation
import java.util.UUID

/**
 * Service for [Project]. The parent identifier is the namespace id.
 *
 * [create] and [update] validate the name (required, trimmed, 1 to 100 characters, unique in the namespace ignoring
 * case) and the description (at most 1000 characters) before any write: 400 for a malformed value, 409 for a name
 * already used. The race of two simultaneous creations of the same name is accepted: no database constraint backs the
 * check, and the consequence is two projects with the same name, not a security issue.
 */
interface ProjectService : EntityService<Project, UUID> {
    /** The non-removed projects of [namespaceId], sorted by name. */
    fun findByNamespace(namespaceId: UUID): List<Project>

    /** The non-removed projects [userId] holds a direct relation on, whatever their namespace. */
    fun findWithDirectRelation(userId: UUID): Map<UUID, PermissionRelation>

    /**
     * Archives ([archived] true) or unarchives the project, on behalf of [callerId]. Idempotent: a project already in the
     * requested state is returned untouched, so its original archive date and author are kept. 404 when it does not exist.
     */
    fun setArchived(
        id: UUID,
        archived: Boolean,
        callerId: UUID,
    ): Project

    companion object {
        const val MAX_NAME_LENGTH = 100
        const val MAX_DESCRIPTION_LENGTH = 1000
    }
}
