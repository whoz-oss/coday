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
    // Unlike cases there is no `[:ADMIN|MEMBER]` guard: the right to star a namespace is the right to
    // READ it, checked by `@PreAuthorize` on the endpoint (a super-admin reads every namespace without
    // any direct edge). Reset by the resetNamespaceFavorites migration, resolved by NamespaceController.listAll.
    // -------------------------------------------------------------------------

    /**
     * Makes the target the user's only favorite namespace. Incrementing `namespaceFavoriteVersion` takes the
     * user write lock before reading any WATCHES edges; the counter is internal lock bookkeeping.
     * Returns the number of namespaces matched (0 = unknown or removed user/namespace, nothing written).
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
     * Replaces the favorite only when the active favorite ids still equal [expectedIds], compared under the same
     * user lock as [replaceFavorite]. Returns 0 when the state changed or the user or target is inactive or missing.
     * A mismatch increments only the lock counter, without changing any WATCHES edges.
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
        RETURN n.id
        """,
    )
    fun findFavoriteIds(
        @Param("userId") userId: String,
    ): List<String>
}
