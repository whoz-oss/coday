package io.whozoss.agentos.permissions

/**
 * Core permission service interface for checking access rights in AgentOS.
 * Implements a fail-closed security model where access is denied by default.
 *
 * The permission model supports:
 * - Super-admin users (isAdmin flag) who bypass all permission checks
 * - Direct permissions on entities
 * - Transitive permissions through namespace hierarchy
 * - Caching of permission results for performance
 */
interface PermissionService {
    /**
     * Checks if a user has permission to perform an action on an entity.
     *
     * Permission evaluation order:
     * 1. Super-admin check (user.isAdmin flag)
     * 2. Cache lookup
     * 3. Direct permission check
     * 4. Transitive permission check (namespace → child entities)
     *
     * **Platform-scoped entities** ([entityId] = null): these entities have no parent namespace.
     * - READ is granted to any authenticated user.
     * - MAINTAIN / WRITE / DELETE require super-admin (`user.isAdmin`).
     *
     * @param userId The ID of the user to check permissions for
     * @param entityType The type of entity (e.g., "Namespace", "Case", "AgentConfig")
     * @param entityId The ID of the specific entity, or null for platform-scoped entities
     * @param action The action to perform (READ, MAINTAIN, WRITE, DELETE); [Action.minimumRelation] gives the
     *   weakest relation that passes
     * @return true if permission is granted, false otherwise (fail-closed)
     */
    fun hasPermission(
        userId: String,
        entityType: EntityType,
        entityId: String?,
        action: Action,
    ): Boolean

    /**
     * Grants a permission relationship between a user and an entity.
     *
     * @param userId The ID of the user to grant permission to
     * @param entityType The type of entity
     * @param entityId The ID of the entity
     * @param relation The type of relationship (ADMIN, MAINTAINER or MEMBER); the other roles of the user on the
     *   entity are replaced. MAINTAINER is accepted on a Namespace only: any other entity type is refused with
     *   [io.whozoss.agentos.exception.UnprocessableEntityException] before anything is written.
     */
    fun grantPermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    )

    /**
     * Revokes a permission relationship between a user and an entity.
     *
     * @param userId The ID of the user to revoke permission from
     * @param entityType The type of entity
     * @param entityId The ID of the entity
     * @param relation The type of relationship to revoke
     */
    fun revokePermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    )

    /**
     * Lists all users with a specific permission relationship to an entity.
     *
     * @param entityType The type of entity
     * @param entityId The ID of the entity
     * @param relation The type of relationship to filter by (optional)
     * @return List of user IDs with the specified relationship
     */
    fun listUsersWithPermission(
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation? = null,
    ): List<String>

    /**
     * Lists all entities of a specific type that a user has permissions for.
     *
     * @param userId The ID of the user
     * @param entityType The type of entities to list
     * @param action The action to check permissions for
     * @return List of entity IDs the user has permission to perform the action on
     */
    fun listEntitiesForUser(
        userId: String,
        entityType: EntityType,
        action: Action,
    ): List<String>

    /**
     * Filters a candidate list of entity ids, returning only those the user can access
     * with the given action. Resolves in a single Cypher round-trip (constant cost in
     * the number of ids).
     *
     * Designed for batch endpoints (`POST /by-ids`) that previously paid an N+1 cost
     * via `@PostFilter` per-item evaluation. Replaces the pattern :
     *   `@PostFilter("hasPermission(filterObject.id, 'X', 'READ')")`
     * with an explicit body :
     *   `permissionService.filterVisibleIds(userId, "X", ids, READ)`
     *
     * Caller responsibility :
     * - the **bypass admin** (return all ids if `currentUser.isAdmin`) is handled in
     *   the controller body, NOT here. This method does not consult `User.isAdmin`.
     * - empty `ids` short-circuits to `emptySet()` without touching the repository.
     *
     * The result is **not cached** : a batch Cypher query is already cheap (single
     * round-trip), and caching a `Set<String>` per (user × type × action × hash(ids))
     * would explode memory. See AC4 of story 5-3 for the rationale.
     *
     * @param userId The ID of the user
     * @param entityType The entity type to filter (e.g. `"AgentConfig"`)
     * @param ids The candidate ids
     * @param action The required action ([Action.minimumRelation]: `READ` → MEMBER and above, `MAINTAIN` →
     *   MAINTAINER and above, `WRITE`/`DELETE` → ADMIN)
     * @return Subset of `ids` the user can access. Fail-closed (empty set) on error.
     */
    fun filterVisibleIds(
        userId: String,
        entityType: EntityType,
        ids: Collection<String>,
        action: Action,
    ): Set<String>

    /**
     * The ids among [ids] that [userId] may READ, in one batch.
     *
     * Unlike [filterVisibleIds], a super-admin reads every id: the bypass is applied here, as [hasPermission] applies
     * it, so that a batch endpoint answers the same as the single-entity one. An id that names no entity is therefore
     * in the result for a super-admin: the caller intersects it with the entities it loads. Any other caller gets the
     * ids their relations reach, and a deleted or unknown entity is never among them.
     *
     * Empty [ids] give an empty set without any lookup. Fail-closed: an error gives an empty set.
     *
     * @param userId The ID of the user
     * @param entityType The entity type of [ids]
     * @param ids The candidate ids
     * @return The subset of [ids] the user may read
     */
    fun readableIds(
        userId: String,
        entityType: EntityType,
        ids: Collection<String>,
    ): Set<String>

    /**
     * Clears the permission cache for a specific user.
     * Should be called when user permissions change.
     *
     * @param userId The ID of the user to clear cache for
     */
    fun clearUserCache(userId: String)

    /**
     * Clears the whole permission cache. To be called when a change can affect the rights of any user at once without
     * going through a grant or a revocation, such as moving a case from a project to another place: the rights
     * of a case depend on its project.
     */
    fun invalidateAll()

    /**
     * Returns the current [PermissionRelation] for each of the given [userIds] on [entityId].
     *
     * Only direct relations are considered (no transitive namespace lookup). Users in [userIds]
     * that hold no relation on the entity are absent from the returned map.
     * Unknown user ids are silently ignored.
     *
     * Errors propagate: an empty map would read as "no current relation" to membership updates.
     *
     * @param entityType The type of entity
     * @param entityId The ID of the entity
     * @param userIds The user ids to look up (by internal string UUID)
     * @return Map of userId → [PermissionRelation] for users that have any direct relation
     */
    fun listRelationsForUsers(
        entityType: EntityType,
        entityId: String,
        userIds: Collection<String>,
    ): Map<String, PermissionRelation>

    /**
     * Returns [userId]'s current direct [PermissionRelation] on every entity of [entityType] they hold one on
     * (no transitive lookup, no super-admin bypass), so a role label comes from the relation itself and never
     * from READ/WRITE sets. An entity the user holds no relation on is absent.
     */
    fun listRelationsForUser(
        userId: String,
        entityType: EntityType,
    ): Map<String, PermissionRelation>

    /**
     * Batch-apply share entries on an entity in a single Cypher round-trip per role group.
     * Each entry is a (userId, targetRole?) pair:
     * - targetRole = [PermissionRelation.ADMIN] → ensure user has ADMIN (promote from MEMBER,
     *   or create directly)
     * - targetRole = [PermissionRelation.MEMBER] → ensure user has MEMBER (demote from ADMIN,
     *   or create directly)
     * - targetRole = [PermissionRelation.MAINTAINER] → ensure user has MAINTAINER (namespaces only, refused with
     *   [io.whozoss.agentos.exception.UnprocessableEntityException] on any other entity type before any write)
     * - targetRole = null → revoke all relations (ADMIN, MAINTAINER and MEMBER)
     *
     * Non-existent User nodes are silently skipped — the Cypher MATCH filters them out.
     * Invalidates the permission cache after a successful write.
     *
     * @param entityType The type of entity being shared
     * @param entityId The ID of the entity
     * @param entries List of (userId, targetRole?) pairs
     * @return List of userIds that were successfully processed
     */
    fun applyShareBatch(
        entityType: EntityType,
        entityId: String,
        entries: List<Pair<String, PermissionRelation?>>,
    ): List<String>
}
