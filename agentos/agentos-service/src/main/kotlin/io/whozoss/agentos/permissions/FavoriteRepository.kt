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
     * Sets or clears the `favorite` property on a case's `[:WATCHES]` edge. Returns true if the user holds
     * a direct permission relation, even when the flag was already set to [favorite]; false otherwise.
     */
    fun setFavorite(
        userId: String,
        entityType: EntityType,
        entityId: String,
        favorite: Boolean,
    ): Boolean

    /** Atomically replaces the user's favorite of this type, serialized per user. Namespace only;
     * returns false for unsupported types or a missing/inactive user or entity.
     */
    fun replaceFavorite(userId: String, entityType: EntityType, entityId: String): Boolean

    /** Like [replaceFavorite], returning false without changing favorites if the current ids differ from [expectedIds]. */
    fun replaceFavoriteIfUnchanged(userId: String, entityType: EntityType, entityId: String, expectedIds: Set<String>): Boolean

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
