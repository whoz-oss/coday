package io.whozoss.agentos.permissions

/**
 * Service for the per-user favorite flag and read state, plus the read-model
 * that decorates case listings with the caller's own metadata.
 *
 * Kept separate from [PermissionService]: it owns the `[:WATCHES]` edge properties
 * (`favorite`, `readAt`) and a single-round-trip read of the caller's *direct*
 * role + favorite flag per entity ([listDirectRelations]). It neither grants nor
 * checks access — the role it returns is for display only; authorization stays with
 * [PermissionService] and `@PreAuthorize`.
 */
interface FavoriteService {

    /**
     * Sets or clears a case favorite. Returns true if the user has a direct `[:ADMIN]` or `[:MEMBER]` edge,
     * even if the flag already had the requested value; false otherwise. Transitive access is insufficient.
     */
    fun setFavorite(userId: String, entityType: EntityType, entityId: String, favorite: Boolean): Boolean

    /** Atomically makes the active entity the user's sole favorite of its type. Serialized per user.
     * Supported only for namespaces; returns false for unsupported types or a missing/inactive user or entity.
     */
    fun replaceFavorite(userId: String, entityType: EntityType, entityId: String): Boolean

    /** Like [replaceFavorite], but only when the current favorite ids equal [expectedIds]. */
    fun replaceFavoriteIfUnchanged(userId: String, entityType: EntityType, entityId: String, expectedIds: Set<String>): Boolean

    /**
     * Returns the caller's direct permission relation and favorite flag for every entity
     * of [entityType] they have a direct `[:ADMIN]`/`[:MEMBER]` edge on, keyed by
     * entity id. Includes both favorited and non-favorited entities. Resolved in a single
     * round-trip; used to enrich list responses with role and favorite metadata.
     */
    fun listDirectRelations(userId: String, entityType: EntityType): Map<String, DirectRelation>

    /**
     * Ids of the entities of [entityType] the user starred. Empty when there is none or when the type is
     * unsupported. For cases it is the favorited subset of [listDirectRelations]; for namespaces it is read
     * from the user's `[:WATCHES]` edges, with no direct permission relation required.
     */
    fun listFavoriteIds(userId: String, entityType: EntityType): Set<String>
}
