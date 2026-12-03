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
    // any direct edge). Absence of the edge means "not starred", so no migration is needed.
    // -------------------------------------------------------------------------

    /**
     * Sets `favorite = true` on the `(u)-[:WATCHES]->(n)` edge, creating it if needed.
     * Returns the number of namespaces matched (0 = unknown or removed user/namespace, nothing written).
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId}), (n:Namespace {id: $namespaceId})
        WHERE n.removed IS NULL OR n.removed = false
        MERGE (u)-[s:WATCHES]->(n)
        SET s.favorite = true
        RETURN count(n)
        """,
    )
    fun mergeFavorite(
        @Param("userId") userId: String,
        @Param("namespaceId") namespaceId: String,
    ): Long

    /**
     * Sets `favorite = false` on the `(u)-[:WATCHES]->(n)` edge when it exists (the edge is kept).
     * Returns the number of namespaces matched (0 = unknown or removed user/namespace).
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId}), (n:Namespace {id: $namespaceId})
        WHERE n.removed IS NULL OR n.removed = false
        OPTIONAL MATCH (u)-[s:WATCHES]->(n)
        FOREACH (rel IN CASE WHEN s IS NOT NULL THEN [s] ELSE [] END |
            SET rel.favorite = false
        )
        RETURN count(n)
        """,
    )
    fun clearFavorite(
        @Param("userId") userId: String,
        @Param("namespaceId") namespaceId: String,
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
