package io.whozoss.agentos.namespace

import org.springframework.data.neo4j.repository.Neo4jRepository
import org.springframework.data.neo4j.repository.query.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional

interface NamespaceNodeNeo4jRepository : Neo4jRepository<NamespaceNode, String> {
    @Query($$"MATCH (n:Namespace {id: $id}) SET n:ActiveNamespace")
    fun setActive(id: String)

    @Query($$"MATCH (n:Namespace {id: $id}) REMOVE n:ActiveNamespace")
    fun setInactive(id: String)

    @Query($$"UNWIND $ids AS id MATCH (n:Namespace {id: id}) REMOVE n:ActiveNamespace")
    fun setInactiveByIds(ids: List<String>)

    @Query(
        """
            MATCH (n:Namespace)
            WHERE n.removed IS NULL OR n.removed = false
            RETURN n
            """,
    )
    fun findAllActive(): List<NamespaceNode>

    @Query(
        $$"""
            MATCH (n:Namespace)
            WHERE n.externalId = $externalId AND (n.removed IS NULL OR n.removed = false)
            RETURN n LIMIT 1
            """,
    )
    fun findActiveByExternalId(externalId: String): NamespaceNode?

    @Query(
        $$"""
            MATCH (n:Namespace)
            WHERE n.externalId IN $externalIds AND (n.removed IS NULL OR n.removed = false)
            RETURN n
            """,
    )
    fun findActiveByExternalIdIn(externalIds: Collection<String>): List<NamespaceNode>

    @Query(
        $$"""
        UNWIND $agentIds AS agentId
        MATCH (n:Namespace {id: $namespaceId})
        MATCH (a:AgentConfig {id: agentId})
        MERGE (a)-[:DEPLOYED_TO]->(n)
        """,
    )
    fun deployAgents(
        namespaceId: String,
        agentIds: List<String>,
    )

    @Query(
        $$"""
        UNWIND $agentIds AS agentId
        MATCH (a:AgentConfig {id: agentId})-[r:DEPLOYED_TO]->(n:Namespace {id: $namespaceId})
        DELETE r
        """,
    )
    fun undeployAgents(
        namespaceId: String,
        agentIds: List<String>,
    )

    @Query(
        $$"""
        MATCH (a:AgentConfig)-[:DEPLOYED_TO]->(n:Namespace {id: $namespaceId})
        RETURN a.id
        """,
    )
    fun findDeployedAgentIds(namespaceId: String): List<String>

    // -------------------------------------------------------------------------
    // WATCHES — per-user namespace favorite, on the same edge type as case favorites.
    //
    // A user has a single favorite namespace (the default one when accessing Coday): it is replaced, never
    // cleared. Existing favorites are reset once by `resetNamespaceFavorites`, then resolved and persisted lazily by
    // `NamespaceController.listAll`. Unlike cases there is no `[:ADMIN|MEMBER]` guard: the right to star a namespace
    // is the right to READ it, checked by `@PreAuthorize` on the endpoint (a super-admin reads every namespace
    // without any direct edge).
    // -------------------------------------------------------------------------

    /**
     * Makes [namespaceId] the only favorite namespace of the user (PUT /star). Serialized per user through the User
     * write lock: incrementing `namespaceFavoriteVersion` before reading any `WATCHES` edge makes a second writer
     * of the same user wait, then read the committed state; users never wait for each other. The counter is internal
     * lock bookkeeping, read by nothing; SDN keeps it when saving a `UserNode` (unmapped property).
     * Returns 0 when the user or the namespace is unknown or removed (nothing written).
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId}), (n:Namespace {id: $namespaceId})
        WHERE (u.removed IS NULL OR u.removed = false) AND (n.removed IS NULL OR n.removed = false)
        SET u.namespaceFavoriteVersion = coalesce(u.namespaceFavoriteVersion, 0) + 1
        WITH u, n
        OPTIONAL MATCH (u)-[old:WATCHES]->(other:Namespace)
        WHERE old.favorite = true AND other.id <> $namespaceId
        FOREACH (rel IN CASE WHEN old IS NOT NULL THEN [old] ELSE [] END | SET rel.favorite = false)
        WITH DISTINCT u, n
        MERGE (u)-[s:WATCHES]->(n)
        SET s.favorite = true
        RETURN count(n)
        """,
    )
    fun replaceFavorite(
        @Param("userId") userId: String,
        @Param("namespaceId") namespaceId: String,
    ): Long

    /**
     * Lazy repair from GET /api/namespaces: the same write, applied only when the user's active favorite namespace
     * ids, read under the lock, are exactly [expectedIds]. Returns 1 when written, 0 otherwise (state changed
     * meanwhile, or user / namespace missing or removed). On a mismatch only the lock counter moves; no `WATCHES`
     * edge changes.
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId}), (n:Namespace {id: $namespaceId})
        WHERE (u.removed IS NULL OR u.removed = false) AND (n.removed IS NULL OR n.removed = false)
        SET u.namespaceFavoriteVersion = coalesce(u.namespaceFavoriteVersion, 0) + 1
        WITH u, n, [(u)-[w:WATCHES]->(o:Namespace) WHERE w.favorite = true AND (o.removed IS NULL OR o.removed = false) | o.id] AS current
        WHERE size(current) = size($expectedIds) AND all(id IN current WHERE id IN $expectedIds)
        OPTIONAL MATCH (u)-[old:WATCHES]->(other:Namespace)
        WHERE old.favorite = true AND other.id <> $namespaceId
        FOREACH (rel IN CASE WHEN old IS NOT NULL THEN [old] ELSE [] END | SET rel.favorite = false)
        WITH DISTINCT u, n
        MERGE (u)-[s:WATCHES]->(n)
        SET s.favorite = true
        RETURN count(n)
        """,
    )
    fun replaceFavoriteIfUnchanged(
        @Param("userId") userId: String,
        @Param("namespaceId") namespaceId: String,
        @Param("expectedIds") expectedIds: List<String>,
    ): Long

    /** Ids of the active namespaces the user starred. */
    @Transactional(readOnly = true)
    @Query(
        $$"""
        MATCH (:User {id: $userId})-[s:WATCHES]->(n:Namespace)
        WHERE s.favorite = true AND (n.removed IS NULL OR n.removed = false)
        RETURN DISTINCT n.id
        """,
    )
    fun findFavoriteIds(
        @Param("userId") userId: String,
    ): List<String>
}
