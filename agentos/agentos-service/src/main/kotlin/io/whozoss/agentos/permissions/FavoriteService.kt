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
     * Sets or clears the favorite flag of a case on behalf of the user.
     *
     * Requires the user to hold a direct `[:ADMIN]` or `[:MEMBER]` relation on the
     * case — favoriting is not allowed via transitive (namespace-level) access only.
     * Namespaces are not handled here: their favorite is single, see [replaceFavorite].
     *
     * @return true if the user has a direct `[:ADMIN]` or `[:MEMBER]` edge on the case
     *   (the favorite flag was set or cleared as requested); false if they have no direct
     *   permission edge (no-op) or if [entityType] is not a case. Callers may reject the request on false.
     *   Note: for `favorite=false`, returns true even when the case was not previously
     *   favorited — the guard only checks for the permission edge.
     */
    fun setFavorite(userId: String, entityType: EntityType, entityId: String, favorite: Boolean): Boolean

    /**
     * Makes the namespace the user's only favorite one (the default namespace when accessing Coday): the previous
     * favorite loses its flag in the same atomic write, serialized per user. Idempotent. Only
     * [EntityType.NAMESPACE] is supported. The caller is authorized by `@PreAuthorize` (READ), which also covers a
     * super-admin who holds no direct edge.
     *
     * @return true if the user and the active namespace exist, false otherwise (nothing written).
     */
    fun replaceFavorite(userId: String, entityType: EntityType, entityId: String): Boolean

    /**
     * The same write as [replaceFavorite], applied only when the user's stored favorite ids are exactly
     * [expectedIds] (compare-and-set), so that a concurrent explicit choice always wins over a lazy repair.
     *
     * @return true if the favorite was written, false if nothing was written.
     */
    fun replaceFavoriteIfUnchanged(
        userId: String,
        entityType: EntityType,
        entityId: String,
        expectedIds: Set<String>,
    ): Boolean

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
