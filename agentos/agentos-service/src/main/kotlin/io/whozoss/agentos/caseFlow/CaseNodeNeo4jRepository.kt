package io.whozoss.agentos.caseFlow

import org.springframework.data.neo4j.repository.Neo4jRepository
import org.springframework.data.neo4j.repository.query.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Spring Data Neo4j repository for [CaseNode].
 */
interface CaseNodeNeo4jRepository : Neo4jRepository<CaseNode, String> {
    /**
     * Find all non-removed cases belonging to a namespace, ordered by creation time.
     *
     * Traverses the BELONGS_TO edge and filters by the Namespace id. The edge is
     * always present because [io.whozoss.agentos.persistence.Neo4jChildLinkService.link]
     * is called after every save in [Neo4jCaseRepository]. Returning `c, r, ns`
     * gives SDN everything it needs to map the [CaseNode.namespace] @Relationship field.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (c:Case)-[r:BELONGS_TO]->(ns:Namespace)
            WHERE ns.id = $namespaceId AND (c.removed IS NULL OR c.removed = false)
            RETURN c, r, ns ORDER BY c.created ASC
            """,
    )
    fun findActiveByNamespaceId(namespaceId: String): List<CaseNode>

    /**
     * Find all non-removed cases of a project, sub-cases included, ordered by creation time. Same shape as
     * [findActiveByNamespaceId], filtered on the `projectId` property.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (c:Case)-[r:BELONGS_TO]->(ns:Namespace)
            WHERE c.projectId = $projectId AND (c.removed IS NULL OR c.removed = false)
            RETURN c, r, ns ORDER BY c.created ASC
            """,
    )
    fun findActiveByProjectId(projectId: String): List<CaseNode>

    /**
     * The most recent `modified` of the non-removed cases of each of [projectIds], one row per project that has at least
     * one case. Single-column `collect` of maps, like
     * [io.whozoss.agentos.caseEvent.CaseEventNodeNeo4jRepository.findLastMessageTimestamps]; the driver returns the
     * temporal as a `ZonedDateTime` in such a raw projection, the caller converts it to an `Instant`.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (c:Case)
            WHERE c.projectId IN $projectIds AND (c.removed IS NULL OR c.removed = false)
            WITH c.projectId AS pid, max(c.modified) AS last
            RETURN collect({projectId: pid, lastModified: last})
            """,
    )
    fun findLastModifiedByProjectIds(
        @Param("projectIds") projectIds: List<String>,
    ): List<Map<String, Any>>

    /**
     * Find cases in a namespace that a specific user is allowed to see.
     *
     * Access rule for Case (owner-private, FR15):
     * - Direct relation on the case: ADMIN or MEMBER -> user can see it
     * - Transitive via namespace: only ADMIN on namespace -> user can see all cases
     *   (namespace MEMBER does NOT gain transitive READ on cases)
     *
     * Soft-deleted cases are filtered out. Returns cases in creation order.
     *
     * Super-admins do not use this query -- the controller short-circuits them
     * upstream via [io.whozoss.agentos.permissions.PermissionService.hasPermission]
     * on the parent namespace.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (c:Case)-[r:BELONGS_TO]->(ns:Namespace {id: $namespaceId})
            WHERE (c.removed IS NULL OR c.removed = false)
              AND (
                EXISTS { MATCH (:User {id: $userId})-[:ADMIN|MEMBER]->(c) }
                OR EXISTS { MATCH (:User {id: $userId})-[:ADMIN]->(ns) }
              )
            RETURN c, r, ns ORDER BY c.created ASC
            """,
    )
    fun findAccessibleByUserInNamespace(
        userId: String,
        namespaceId: String,
    ): List<CaseNode>

    /**
     * Find all non-removed cases concerning a user across all namespaces.
     *
     * A case concerns a user when they have a direct ADMIN or MEMBER relation on it.
     * Namespace-level ADMIN is intentionally excluded: a namespace admin should only
     * see their own threads here, not every case in the namespace.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (c:Case)-[r:BELONGS_TO]->(ns:Namespace)
            WHERE (c.removed IS NULL OR c.removed = false)
              AND EXISTS { MATCH (:User {id: $userId})-[:ADMIN|MEMBER]->(c) }
            RETURN c, r, ns ORDER BY c.created ASC
            """,
    )
    fun findConcerningUser(userId: String): List<CaseNode>

    /**
     * Find all non-removed cases concerning a user scoped to a single namespace.
     *
     * Same permission rule as [findConcerningUser] (direct ADMIN or MEMBER on the case),
     * but restricted to the given namespace.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (c:Case)-[r:BELONGS_TO]->(ns:Namespace {id: $namespaceId})
            WHERE (c.removed IS NULL OR c.removed = false)
              AND EXISTS { MATCH (:User {id: $userId})-[:ADMIN|MEMBER]->(c) }
            RETURN c, r, ns ORDER BY c.created ASC
            """,
    )
    fun findConcerningUserInNamespace(
        userId: String,
        namespaceId: String,
    ): List<CaseNode>

    /**
     * Find all active, non-terminal sub-cases whose parentCaseId matches, with their namespace edge.
     *
     * Excludes sub-cases that are already in a terminal status (KILLED or ERROR) — killing
     * a parent must not overwrite the diagnostic status of sub-cases that already completed.
     *
     * The BELONGS_TO edge is always present (written by [Neo4jCaseRepository.save]),
     * so MATCH (not OPTIONAL MATCH) is safe here.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (c:Case)-[r:BELONGS_TO]->(ns:Namespace)
            WHERE c.parentCaseId = $parentCaseId
              AND (c.removed IS NULL OR c.removed = false)
              AND NOT c.status IN ['KILLED', 'ERROR']
            RETURN c, r, ns ORDER BY c.created ASC
            """,
    )
    fun findActiveByParentCaseId(parentCaseId: String): List<CaseNode>

    /**
     * Count the number of ancestor hops from [caseId] up through the PARENT_OF chain.
     *
     * Returns 0 when [caseId] has no parent, 1 when it has one parent, etc.
     * Used by [io.whozoss.agentos.caseFlow.CaseServiceImpl.startSubCase] to enforce a
     * maximum delegation depth before creating a new sub-case.
     *
     * Traverses the [:PARENT_OF] graph edges written by [linkParentToChild].
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (c:Case {id: $caseId})
            OPTIONAL MATCH path = (c)<-[:PARENT_OF*..10]-(ancestor:Case)
            RETURN coalesce(length(path), 0) AS depth
            ORDER BY depth DESC LIMIT 1
            """,
    )
    fun countAncestorDepth(caseId: String): Int

    /**
     * Find all active, non-terminal descendants of [caseId] via the [:PARENT_OF] graph edges,
     * up to a maximum depth of 10 hops.
     *
     * Returns descendants leaves-first (deepest paths first) so that callers killing the
     * tree process children before their parents. Excludes cases already in a terminal
     * status (KILLED or ERROR) — there is no point signalling a case that has already stopped.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH path = (root:Case)
            WHERE root.id = $caseId
            WITH root
            MATCH path = (root)-[:PARENT_OF*1..10]->(descendant:Case)
            WHERE (descendant.removed IS NULL OR descendant.removed = false)
              AND NOT descendant.status IN ['KILLED', 'ERROR']
            RETURN descendant
            ORDER BY length(path) DESC
            """,
    )
    fun findActiveDescendants(caseId: String): List<CaseNode>

    /**
     * Find all non-removed descendants of [caseId] via the [:PARENT_OF] graph edges, whatever their
     * status, up to a maximum depth of 10 hops.
     *
     * Returns descendants leaves-first (deepest paths first). Unlike [findActiveDescendants], cases in a
     * terminal status (KILLED or ERROR) are included: a deletion must remove the whole subtree.
     * A descendant reachable through several paths appears once per path; callers deduplicate by id.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH path = (root:Case)
            WHERE root.id = $caseId
            WITH root
            MATCH path = (root)-[:PARENT_OF*1..10]->(descendant:Case)
            WHERE (descendant.removed IS NULL OR descendant.removed = false)
            RETURN descendant
            ORDER BY length(path) DESC
            """,
    )
    fun findDescendants(caseId: String): List<CaseNode>

    /**
     * Creates the [:PARENT_OF] relationship from [parentCaseId] to [childCaseId].
     *
     * Called by [io.whozoss.agentos.caseFlow.Neo4jCaseRepository] after creating a sub-case
     * so that [countAncestorDepth] can traverse the chain.
     */
    @Query(
        $$"""MATCH (parent:Case {id: $parentCaseId}), (child:Case {id: $childCaseId})
            MERGE (parent)-[:PARENT_OF]->(child)
            """,
    )
    fun linkParentToChild(
        @Param("parentCaseId") parentCaseId: String,
        @Param("childCaseId") childCaseId: String,
    )

    // -------------------------------------------------------------------------
    // WATCHES — consolidated per-user case state (favorite + read).
    //
    // The MATCH guard on [:ADMIN|MEMBER] prevents orphaned state edges for users
    // with no direct permission. Role transitions (promote/demote) leave the state
    // edge untouched.
    // -------------------------------------------------------------------------

    /**
     * Sets `favorite = true` on the `(u)-[:WATCHES]->(c)` edge,
     * creating it if it does not exist. Guarded: only runs when the user already
     * holds a direct `[:ADMIN]` or `[:MEMBER]` edge on the case.
     *
     * Returns the number of Case nodes matched (0 = no direct permission edge,
     * nothing was written).
     */
    @Query(
        $$"""MATCH (u:User {id: $userId})-[:ADMIN|MEMBER]->(c:Case {id: $caseId})
            MERGE (u)-[s:WATCHES]->(c)
            SET s.favorite = true
            RETURN count(c)
            """,
    )
    fun mergeFavorite(
        @Param("userId") userId: String,
        @Param("caseId") caseId: String,
    ): Long

    /**
     * Sets `favorite = false` on the `(u)-[:WATCHES]->(c)` edge.
     * Does not delete the edge so that [readAt] is preserved.
     *
     * Returns the number of Case nodes matched (0 = no direct permission edge).
     */
    @Query(
        $$"""MATCH (u:User {id: $userId})-[:ADMIN|MEMBER]->(c:Case {id: $caseId})
            OPTIONAL MATCH (u)-[s:WATCHES]->(c)
            FOREACH (rel IN CASE WHEN s IS NOT NULL THEN [s] ELSE [] END |
                SET rel.favorite = false
            )
            RETURN count(c)
            """,
    )
    fun clearFavorite(
        @Param("userId") userId: String,
        @Param("caseId") caseId: String,
    ): Long

    /**
     * Sets `readAt = $readAt` on the `(u)-[:WATCHES]->(c)` edge, creating
     * it if it does not exist. Guarded: only runs when the user already holds a
     * direct `[:ADMIN]` or `[:MEMBER]` edge on the case. The controller's
     * `@PreAuthorize` is the primary gate, but the query-level guard prevents
     * stale or forged calls from creating orphaned state edges.
     */
    @Query(
        $$"""MATCH (u:User {id: $userId})-[:ADMIN|MEMBER]->(c:Case {id: $caseId})
            MERGE (u)-[s:WATCHES]->(c)
            SET s.readAt = $readAt
            """,
    )
    fun markRead(
        @Param("userId") userId: String,
        @Param("caseId") caseId: String,
        @Param("readAt") readAt: Instant,
    )

    /**
     * Counts the cases in [namespaceId] that are unread for [userId].
     *
     * A case is unread when:
     * - The user has a direct `[:ADMIN|MEMBER]` edge on the case (access check), AND
     * - Either no `[:WATCHES]` edge exists (never opened), OR `Case.modified` is after
     *   the edge's `readAt` (the case changed since the user last read it).
     *
     * Uses `Case.modified` rather than scanning `CaseEvent` nodes — O(1) per case
     * instead of O(events). Requires the `modified` audit field to be kept current
     * on every case mutation (see known bug: EntityMetadata.modified never updated).
     *
     * Returns a scalar Long (0 = all read).
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (u:User{id: $userId})
            MATCH (u)-[:ADMIN|MEMBER]->(c:Case)-[:BELONGS_TO]->(:Namespace {id: $namespaceId})
            WHERE coalesce(c.removed, false) = false AND c.status <> 'CREATED'
            WITH DISTINCT u, c
            OPTIONAL MATCH (u)-[w:WATCHES]->(c)
            WITH c, w.readAt AS readAt
            WHERE readAt IS NULL OR c.modified > readAt
            RETURN count(c)
            """,
    )
    fun countUnread(
        @Param("userId") userId: String,
        @Param("namespaceId") namespaceId: String,
    ): Long

    /**
     * Returns one entry per case the user has a direct `[:ADMIN]`/`[:MEMBER]` edge on.
     * Each map holds:
     * - `caseId` (String) — the case id
     * - `relations` (List<String>) — distinct edge types (`["ADMIN"]`, `["MEMBER"]`, or both)
     * - `favorite` (Boolean?) — true when the user has favorited the case; false or null otherwise
     * - `readAt` (ZonedDateTime?) — timestamp of the user's last read; null = never read
     *
     * Built as a single-column `collect` of maps: Spring Data Neo4j rejects a multi-column
     * `RETURN a, b, c` ("Records with more than one value cannot be converted without a mapper"),
     * so the whole result is returned as one `List<Map>` value it can map without a custom converter.
     * Temporal values are returned as [java.time.ZonedDateTime] by the Neo4j driver in raw Map
     * projections; callers convert to [java.time.Instant] via `toInstant()`.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (u:User {id: $userId})-[r:ADMIN|MEMBER]->(c:Case)
            WITH u, c, collect(DISTINCT type(r)) AS relations
            OPTIONAL MATCH (u)-[state:WATCHES]->(c)
            RETURN collect({
                caseId: c.id,
                relations: relations,
                favorite: state.favorite,
                readAt: state.readAt
            })
            """,
    )
    fun findDirectRelations(
        @Param("userId") userId: String,
    ): List<Map<String, Any>>

    // -------------------------------------------------------------------------
    // Behind CaseErasureStore: the hard deletion of cases and the retention purge.
    // -------------------------------------------------------------------------

    /** The ids of the cases whose parent is one of [parentIds], soft-deleted ones included. */
    @Transactional(readOnly = true)
    @Query($$"MATCH (c:Case) WHERE c.parentCaseId IN $parentIds RETURN c.id")
    fun childIds(
        @Param("parentIds") parentIds: List<String>,
    ): List<String>

    /**
     * The ids, among [caseIds], of the root cases that own a workspace binding still holding a worktree: the binding is
     * not soft-deleted and its status is not `REMOVED`, the status that says the worktree is gone. Label-based, so it
     * answers whether or not Git workspaces are enabled.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (b:CaseResourceBinding)
            WHERE b.rootCaseId IN $caseIds AND coalesce(b.removed, false) = false AND b.status <> 'REMOVED'
            RETURN DISTINCT b.rootCaseId
            """,
    )
    fun workspaceOwners(
        @Param("caseIds") caseIds: List<String>,
    ): List<String>

    /** Physically removes the workspace bindings owned by [caseIds], whatever their state. Returns how many went. */
    @Transactional
    @Query($$"MATCH (b:CaseResourceBinding) WHERE b.rootCaseId IN $caseIds DETACH DELETE b RETURN count(*)")
    fun eraseBindings(
        @Param("caseIds") caseIds: List<String>,
    ): Long

    /**
     * Physically removes the case nodes [caseIds] with every relationship they hold: the namespace, the parent and child
     * links, the roles of the users and their favourite and read marks. The users stay. Returns how many nodes went.
     */
    @Transactional
    @Query($$"MATCH (c:Case) WHERE c.id IN $caseIds DETACH DELETE c RETURN count(*)")
    fun eraseCases(
        @Param("caseIds") caseIds: List<String>,
    ): Long

    /**
     * A page of top-level cases created before [cutoff], oldest first, strictly after the keyset ([afterCreated],
     * [afterId]). A case created after the cutoff cannot have had activity before it. Soft-deleted cases are included:
     * their data may still be stored.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (c:Case)
            WHERE c.parentCaseId IS NULL AND c.created < $cutoff
              AND (c.created > $afterCreated OR (c.created = $afterCreated AND c.id > $afterId))
            RETURN c ORDER BY c.created ASC, c.id ASC LIMIT $limit
            """,
    )
    fun findRootsCreatedBefore(
        @Param("cutoff") cutoff: Instant,
        @Param("afterCreated") afterCreated: Instant,
        @Param("afterId") afterId: String,
        @Param("limit") limit: Int,
    ): List<CaseNode>
}
