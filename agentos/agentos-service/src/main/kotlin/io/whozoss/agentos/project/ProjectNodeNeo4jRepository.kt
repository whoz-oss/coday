package io.whozoss.agentos.project

import org.springframework.data.neo4j.repository.Neo4jRepository
import org.springframework.data.neo4j.repository.query.Query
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
}
