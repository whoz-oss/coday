package io.whozoss.agentos.permissions

/**
 * Repository interface for permission operations.
 * This is the abstraction layer that the service uses, allowing for different implementations
 * (Neo4j, in-memory, etc.).
 */
interface PermissionRepository {
    /**
     * Checks if a user has a direct permission relationship with an entity.
     * Does not check transitive permissions through namespace hierarchy.
     *
     * @param userId The ID of the user
     * @param entityType The type of entity (e.g., "Namespace", "Case")
     * @param entityId The ID of the entity
     * @param relation The permission relationship to check: the threshold, so a stronger relation passes
     *   (ADMIN > MAINTAINER > MEMBER)
     * @return true if the direct relationship exists, false otherwise
     */
    fun hasDirectPermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    ): Boolean

    /**
     * Checks if a user has transitive permission to an entity through namespace hierarchy.
     *
     * @param userId The ID of the user
     * @param entityType The type of entity
     * @param entityId The ID of the entity
     * @param relation The permission relationship to check
     * @return true if transitive permission exists, false otherwise
     */
    fun hasTransitivePermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    ): Boolean

    /**
     * Grants a direct permission relationship between a user and an entity.
     *
     * @param userId The ID of the user
     * @param entityType The type of entity
     * @param entityId The ID of the entity
     * @param relation The permission relationship to grant
     */
    fun grantPermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    )

    /**
     * Revokes a direct permission relationship between a user and an entity.
     *
     * @param userId The ID of the user
     * @param entityType The type of entity
     * @param entityId The ID of the entity
     * @param relation The permission relationship to revoke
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
     * @param relation Optional filter for specific relationship type
     * @return List of user IDs with the specified relationship
     */
    fun listUsersWithPermission(
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation? = null,
    ): List<String>

    /**
     * Lists all entities of a specific type that a user has permissions for.
     * Includes both direct and transitive permissions.
     *
     * @param userId The ID of the user
     * @param entityType The type of entities to list
     * @param relation The permission relationship to check
     * @return List of entity IDs the user has the specified relationship with
     */
    fun listEntitiesForUser(
        userId: String,
        entityType: EntityType,
        relation: PermissionRelation,
    ): List<String>

    /**
     * Filters a candidate list of entity ids, returning only those the user can access
     * (direct relation OR transitive via the parent namespace) with the given relation.
     *
     * Resolves in a single Cypher round-trip regardless of the input size — the cost
     * scales with the size of `ids` rather than with the namespace cardinality.
     * Designed for batch endpoints (`/by-ids`) that previously paid an N+1 cost via
     * `@PostFilter` per-item evaluation.
     *
     * Caller is expected to short-circuit on `ids.isEmpty()` before invoking the
     * repository — the Cypher query is not run for an empty input.
     *
     * @param userId The ID of the user
     * @param entityType The Neo4j label / type of entities to filter (e.g. `"AgentConfig"`)
     * @param ids The candidate ids to filter
     * @param relation The required relation, from [Action.minimumRelation]
     * @return Subset of `ids` that the user can access with the given relation
     */
    fun filterVisibleIds(
        userId: String,
        entityType: EntityType,
        ids: Collection<String>,
        relation: PermissionRelation,
    ): Set<String>

    /**
     * Returns the current [PermissionRelation] for each of the given [userIds] on [entityId].
     *
     * Only direct relations are considered (no transitive namespace lookup). Users in [userIds]
     * that hold no relation on the entity are absent from the returned map (not mapped to null).
     * Unknown user ids are silently ignored.
     *
     * Designed for targeted membership lookups where only a small, known set of users is
     * relevant — avoids loading the entire entity membership to inspect a handful of entries.
     *
     * @param entityType The type of entity
     * @param entityId The ID of the entity
     * @param userIds The user ids to look up (by internal string UUID)
     * @return Map of userId → [PermissionRelation] for users that have any relation
     */
    fun listRelationsForUsers(
        entityType: EntityType,
        entityId: String,
        userIds: Collection<String>,
    ): Map<String, PermissionRelation>

    /**
     * Returns [userId]'s current direct [PermissionRelation] on every entity of [entityType] they hold one on
     * (no transitive lookup). An entity the user holds no relation on is absent. Should the single-relation
     * invariant ever be broken, the strongest relation wins.
     */
    fun listRelationsForUser(
        userId: String,
        entityType: EntityType,
    ): Map<String, PermissionRelation>

    /**
     * Batch-apply share entries on an entity. Each entry is a (userId, targetRole) pair:
     * - targetRole = [PermissionRelation.ADMIN] → ensure user has ADMIN (promote from MEMBER,
     *   or create directly)
     * - targetRole = [PermissionRelation.MEMBER] → ensure user has MEMBER (demote from ADMIN,
     *   or create directly)
     * - targetRole = [PermissionRelation.MAINTAINER] → ensure user has MAINTAINER (namespaces only)
     * - targetRole = null → revoke all relations (ADMIN, MAINTAINER and MEMBER)
     *
     * Non-existent User nodes are silently skipped by the Cypher MATCH.
     * Returns the list of userIds for which at least one operation was applied.
     */
    fun applyShareBatch(
        entityType: EntityType,
        entityId: String,
        entries: List<Pair<String, PermissionRelation?>>,
    ): List<String>
}
