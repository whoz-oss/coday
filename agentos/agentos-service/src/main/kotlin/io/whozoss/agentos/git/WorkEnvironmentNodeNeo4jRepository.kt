package io.whozoss.agentos.git

import org.springframework.data.neo4j.repository.Neo4jRepository
import org.springframework.data.neo4j.repository.query.Query
import java.time.Instant

/**
 * Spring Data Neo4j repository for [WorkEnvironmentNode].
 */
interface WorkEnvironmentNodeNeo4jRepository : Neo4jRepository<WorkEnvironmentNode, String> {
    @Query($$"MATCH (e:WorkEnvironment {id: $id}) SET e:ActiveWorkEnvironment")
    fun setActive(id: String)

    @Query($$"MATCH (e:WorkEnvironment {id: $id}) REMOVE e:ActiveWorkEnvironment")
    fun setInactive(id: String)

    /** Behind [WorkEnvironmentRepository.deleteByParent]: an environment's parent is its namespace. */
    @Query(
        $$"MATCH (e:WorkEnvironment:ActiveWorkEnvironment) WHERE e.namespaceId = $namespaceId REMOVE e:ActiveWorkEnvironment",
    )
    fun setInactiveByNamespaceId(namespaceId: String)

    /**
     * The active environment [id], found through the `work_environment_id_unique` constraint. Behind
     * [WorkEnvironmentRepository.findActiveById], the read every equipped code path uses.
     */
    @Query(
        $$"""
            MATCH (e:ActiveWorkEnvironment {id: $id})
            RETURN e
            LIMIT 1
            """,
    )
    fun findActiveById(id: String): WorkEnvironmentNode?

    /**
     * First page of an environment sweep, oldest first. The ID breaks ties when several environments have the
     * same creation time.
     *
     * `e.created IS NOT NULL` lets the planner seek on the `work_environment_active_status`
     * index, so a one-status sweep with nothing waiting reads nothing.
     */
    @Query(
        $$"""
            MATCH (e:ActiveWorkEnvironment)
            WHERE e.status IN $statuses AND e.created IS NOT NULL
            RETURN e ORDER BY e.created ASC, e.id ASC
            LIMIT $limit
            """,
    )
    fun findActiveByStatusIn(
        statuses: Collection<String>,
        limit: Int,
    ): List<WorkEnvironmentNode>

    /**
     * Next page of an environment sweep, strictly after the cursor. Stable keyset pagination survives
     * removal or status changes of earlier rows.
     *
     * The planner walks the `work_environment_active_created_id` index in order and stops after
     * `limit` matches, instead of reading and sorting every row of the statuses. Two details keep
     * that plan: `e.id IS NOT NULL` makes the composite index usable, and the status filter comes
     * after the ordered `WITH`, so the status index is not a candidate.
     */
    @Query(
        $$"""
            MATCH (e:ActiveWorkEnvironment)
            WHERE e.created >= $afterCreated AND e.id IS NOT NULL
              AND (e.created > $afterCreated OR e.id > $afterId)
            WITH e ORDER BY e.created ASC, e.id ASC
            WHERE e.status IN $statuses
            RETURN e ORDER BY e.created ASC, e.id ASC
            LIMIT $limit
            """,
    )
    fun findActiveByStatusInAfter(
        statuses: Collection<String>,
        limit: Int,
        afterCreated: Instant,
        afterId: String,
    ): List<WorkEnvironmentNode>

    /** Active environments of a namespace, behind [WorkEnvironmentRepository.findByParent]. */
    @Query(
        $$"""
            MATCH (e:WorkEnvironment:ActiveWorkEnvironment)
            WHERE e.namespaceId = $namespaceId
            RETURN e ORDER BY e.created ASC
            """,
    )
    fun findActiveByNamespaceId(namespaceId: String): List<WorkEnvironmentNode>
}
