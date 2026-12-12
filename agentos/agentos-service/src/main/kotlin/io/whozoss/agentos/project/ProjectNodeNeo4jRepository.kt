package io.whozoss.agentos.project

import org.springframework.data.neo4j.repository.Neo4jRepository
import org.springframework.data.neo4j.repository.query.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional

/** Spring Data Neo4j repository for [ProjectNode]. */
interface ProjectNodeNeo4jRepository : Neo4jRepository<ProjectNode, String> {
    @Transactional(readOnly = true)
    @Query(
        $$"""
        MATCH (p:Project)
        WHERE p.namespaceId = $namespaceId AND (p.removed IS NULL OR p.removed = false)
        RETURN p ORDER BY p.nameKey ASC
        """,
    )
    fun findActiveByNamespaceId(namespaceId: String): List<ProjectNode>

    @Transactional(readOnly = true)
    @Query(
        $$"""
        MATCH (p:Project)
        WHERE p.namespaceId = $namespaceId AND p.nameKey = $nameKey AND (p.removed IS NULL OR p.removed = false)
        RETURN p
        """,
    )
    fun findActiveByNameKey(
        namespaceId: String,
        nameKey: String,
    ): List<ProjectNode>

    /**
     * The non-removed projects the user holds a direct ADMIN or MEMBER edge on, whatever their namespace, with the
     * relation. Single-column `collect` of maps for the reason given on
     * [io.whozoss.agentos.caseFlow.CaseNodeNeo4jRepository.findDirectRelations].
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN|MEMBER]->(p:Project)
        WHERE p.removed IS NULL OR p.removed = false
        RETURN collect({projectId: p.id, relation: type(r)})
        """,
    )
    fun findDirectRelations(userId: String): List<Map<String, Any>>

    // -------------------------------------------------------------------------
    // WATCHES: per-user project favorite, on the same edge type as case and namespace favorites.
    //
    // Like a namespace, and unlike a case, there is no `[:ADMIN|MEMBER]` guard: the right to star a project is the right
    // to read it, checked by `@PreAuthorize` on the endpoint (a namespace admin or a super-admin reads a project with no
    // direct edge). Absence of the edge means "not starred", so no migration is needed.
    // -------------------------------------------------------------------------

    /**
     * Sets `favorite = true` on the `(u)-[:WATCHES]->(p)` edge, creating it if needed.
     * Returns the number of projects matched (0 = unknown or removed user or project, nothing written).
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId}), (p:Project {id: $projectId})
        WHERE p.removed IS NULL OR p.removed = false
        MERGE (u)-[s:WATCHES]->(p)
        SET s.favorite = true
        RETURN count(p)
        """,
    )
    fun mergeFavorite(
        @Param("userId") userId: String,
        @Param("projectId") projectId: String,
    ): Long

    /**
     * Sets `favorite = false` on the `(u)-[:WATCHES]->(p)` edge when it exists (the edge is kept).
     * Returns the number of projects matched (0 = unknown or removed user or project).
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId}), (p:Project {id: $projectId})
        WHERE p.removed IS NULL OR p.removed = false
        OPTIONAL MATCH (u)-[s:WATCHES]->(p)
        FOREACH (rel IN CASE WHEN s IS NOT NULL THEN [s] ELSE [] END |
            SET rel.favorite = false
        )
        RETURN count(p)
        """,
    )
    fun clearFavorite(
        @Param("userId") userId: String,
        @Param("projectId") projectId: String,
    ): Long

    /** Ids of the active projects the user starred. */
    @Transactional(readOnly = true)
    @Query(
        $$"""
        MATCH (:User {id: $userId})-[s:WATCHES]->(p:Project)
        WHERE s.favorite = true AND (p.removed IS NULL OR p.removed = false)
        RETURN p.id
        """,
    )
    fun findFavoriteIds(
        @Param("userId") userId: String,
    ): List<String>
}
