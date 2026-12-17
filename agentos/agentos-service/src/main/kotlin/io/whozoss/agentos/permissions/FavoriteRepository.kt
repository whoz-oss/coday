package io.whozoss.agentos.permissions

/**
 * Repository for per-user favorite state — orthogonal to the `[:ADMIN]`/`[:MEMBER]`
 * permission edges — and the single-round-trip read that resolves the caller's direct
 * role + favorite flag per entity ([listDirectRelations]).
 *
 * State is stored on the `[:WATCHES]` relationship-with-properties, which
 * also carries [DirectRelation.readAt]. The legacy `[:STARRED]` plain edge has been
 * replaced by this consolidated edge.
 *
 * Kept separate from [PermissionRepository]: it owns per-user preference state. The
 * role it surfaces is for list decoration only; it grants and checks no access.
 */
interface FavoriteRepository {
    /**
     * Sets or clears the `favorite` property on the `[:WATCHES]` edge
     * between the user and the case.
     *
     * The operation is guarded by a prior `[:ADMIN|MEMBER]` MATCH: the edge is only
     * written when the user already holds a direct permission relation on the entity,
     * preventing orphaned state edges.
     *
     * Only cases are supported here: a namespace favorite is single and replaced, never cleared, see
     * [replaceFavorite].
     *
     * @return true if the user has a direct `[:ADMIN]` or `[:MEMBER]` edge on the case
     *   (the favorite flag was set or cleared as requested); false if they have no direct
     *   permission edge (the call was a no-op regardless of [favorite]) or if [entityType] is not a case.
     *   Note: for `favorite=false`, returns true even when `favorite` was already false —
     *   the guard only checks for the permission edge, not the prior state of the flag.
     */
    fun setFavorite(
        userId: String,
        entityType: EntityType,
        entityId: String,
        favorite: Boolean,
    ): Boolean

    /**
     * Makes the entity the user's only favorite of its type, atomically and serialized per user: the previous
     * favorite loses its flag in the same write. Only [EntityType.NAMESPACE] is supported (false otherwise).
     * Authorization is the caller's job (a super-admin reads every namespace without a direct edge).
     *
     * @return true if the user and the active namespace exist (the namespace is now the only favorite, also when
     *   it already was); false otherwise (nothing written).
     */
    fun replaceFavorite(
        userId: String,
        entityType: EntityType,
        entityId: String,
    ): Boolean

    /**
     * The same write as [replaceFavorite], applied only when the user's stored favorite ids are exactly
     * [expectedIds] at the time of the write (compare-and-set), so a concurrent explicit choice is never overwritten.
     *
     * @return true if the favorite was written; false if nothing was written (state changed meanwhile, unknown user
     *   or entity, unsupported type).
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
    fun listDirectRelations(
        userId: String,
        entityType: EntityType,
    ): Map<String, DirectRelation>

    /**
     * Ids of the entities of [entityType] the user starred. Empty when there is none, when the type is
     * unsupported, or on a read error (fail closed: nothing shows as starred).
     */
    fun listFavoriteIds(
        userId: String,
        entityType: EntityType,
    ): Set<String>
}
