package io.whozoss.agentos.permissions

import io.whozoss.agentos.user.UserNode
import org.springframework.data.neo4j.repository.Neo4jRepository
import org.springframework.data.neo4j.repository.query.Query
import org.springframework.data.repository.query.Param

/**
 * Spring Data Neo4j repository for permission operations.
 * Uses @Query annotations to define Cypher queries following the correct pattern.
 *
 * This repository handles:
 * - Direct permission relationships between users and entities
 * - Transitive permission evaluation through namespace hierarchy
 * - Permission listing and management
 *
 * ## Why the entity label is a Cypher *literal*, not a parameter
 *
 * Cypher does not allow labels (nor relationship types) to be parameterised — by design,
 * since different labels yield different query plans. Relationship types are therefore
 * still handled by one method per type (`[:ADMIN]` vs `[:ADMIN|MAINTAINER|MEMBER]`).
 *
 * The entity label, however, **is** injected into the query text through Spring Data Neo4j's
 * SpEL literal-replacement support: `` (e:`:#{literal(#entityLabel)}`) ``. SDN rewrites the
 * expression to an internal parameter at bootstrap, then substitutes the literal value into
 * the Cypher string before execution (see `Neo4jSpelSupport.literal` /
 * `Neo4jQuerySupport.QueryContext`).
 *
 * These queries previously used `MATCH (e) WHERE $entityLabel IN labels(e)`, which forced an
 * **AllNodesScan**: the planner had no label to anchor on, so it traversed the whole graph and
 * filtered afterwards — a severe production bottleneck. With the label inside the pattern, the
 * planner performs a label scan and can exploit the `*_id_unique` constraints for an index seek
 * on `e.id`.
 *
 * Cost: one cached plan per distinct label instead of one per query. With ~14 [EntityType]
 * values across ~30 queries this stays far below Neo4j's default query-plan cache size.
 *
 * ## Roles: ADMIN > MAINTAINER > MEMBER
 *
 * A user holds one of `[:ADMIN]`/`[:MAINTAINER]`/`[:MEMBER]` per entity (see [PermissionRelation]);
 * `[:MAINTAINER]` only ever points at a Namespace. Queries come in three thresholds, each spelled with
 * relationship-type alternation in the pattern (never `type(r) IN [...]`, which defeats the planner):
 * - at least MEMBER (READ): `[:ADMIN|MAINTAINER|MEMBER]`
 * - at least MAINTAINER (MAINTAIN): `[:ADMIN|MAINTAINER]`
 * - ADMIN (WRITE/DELETE): `[:ADMIN]`
 *
 * Every query that ends on a Namespace node adds MAINTAINER to the READ threshold. Case and UserGroup
 * edges never carry MAINTAINER, so queries about them (see `caseFlow/` and `userGroup/`) stay ADMIN|MEMBER.
 *
 * ## Personal overlays
 *
 * Transitive queries reach a namespace child through a non-ADMIN edge (MAINTAINER or MEMBER) only when it is
 * shared (`userId` null) or the caller's own (`e.userId = u.id`); another user's personal row (`userId` set) needs
 * the namespace ADMIN edge. This is the `WHERE e.userId IS NULL OR e.userId = u.id OR EXISTS { (u)-[:ADMIN]->(n) }`
 * predicate of every query below that crosses `BELONGS_TO`.
 *
 * ## Security invariant
 *
 * `literal()` performs **no escaping** of its argument: the value lands verbatim in the Cypher
 * text. The invariant that prevents Cypher injection is that [entityLabel] always originates
 * from an [EntityType.label] enum constant, converted at the single boundary in
 * [Neo4jPermissionRepository]. Any new call path MUST preserve that invariant — never pass an
 * arbitrary or user-supplied string.
 */
interface PermissionNodeNeo4jRepository : Neo4jRepository<UserNode, String> {
    // Direct permission queries

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN|MAINTAINER|MEMBER]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        RETURN type(r) AS relation
    """,
    )
    fun findDirectPermission(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): String?

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        RETURN COUNT(r) > 0
    """,
    )
    fun hasAdminPermission(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): Boolean

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN|MAINTAINER]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        RETURN COUNT(r) > 0
    """,
    )
    fun hasMaintainerOrAdminPermission(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): Boolean

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN|MAINTAINER|MEMBER]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        RETURN COUNT(r) > 0
    """,
    )
    fun hasMemberOrAdminPermission(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): Boolean

    // Transitive permission queries for namespace hierarchy

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[:ADMIN]->(n:Namespace)
        MATCH (n)<-[:BELONGS_TO]-(e:`:#{literal(#entityLabel)}` {id: $entityId})
        RETURN COUNT(e) > 0
    """,
    )
    fun hasAdminAccessViaNamespace(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): Boolean

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[:ADMIN|MAINTAINER]->(n:Namespace)
        MATCH (n)<-[:BELONGS_TO]-(e:`:#{literal(#entityLabel)}` {id: $entityId})
        WHERE e.userId IS NULL OR e.userId = u.id OR EXISTS { (u)-[:ADMIN]->(n) }
        RETURN COUNT(e) > 0
    """,
    )
    fun hasMaintainerAccessViaNamespace(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): Boolean

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[:ADMIN|MAINTAINER|MEMBER]->(n:Namespace)
        MATCH (n)<-[:BELONGS_TO]-(e:`:#{literal(#entityLabel)}` {id: $entityId})
        WHERE e.userId IS NULL OR e.userId = u.id OR EXISTS { (u)-[:ADMIN]->(n) }
        RETURN COUNT(e) > 0
    """,
    )
    fun hasReadAccessViaNamespace(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): Boolean

    // Permission management queries — separate methods per relationship type
    // because Neo4j does not support parameterized relationship types.

    /**
     * Grants [:ADMIN], replacing any existing [:MAINTAINER] or [:MEMBER] edge — a user holds a single
     * permission relation per entity (see [PermissionRelation]).
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId})
        MATCH (e:`:#{literal(#entityLabel)}` {id: $entityId})
        OPTIONAL MATCH (u)-[old:MAINTAINER|MEMBER]->(e)
        DELETE old
        MERGE (u)-[r:ADMIN]->(e)
        RETURN r
    """,
    )
    fun createAdminPermission(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    )

    /**
     * Grants [:MAINTAINER], replacing any existing [:ADMIN] or [:MEMBER] edge — a user holds a single
     * permission relation per entity (see [PermissionRelation]). Namespace entities only: the service
     * rejects it elsewhere before reaching this query.
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId})
        MATCH (e:`:#{literal(#entityLabel)}` {id: $entityId})
        OPTIONAL MATCH (u)-[old:ADMIN|MEMBER]->(e)
        DELETE old
        MERGE (u)-[r:MAINTAINER]->(e)
        RETURN r
    """,
    )
    fun createMaintainerPermission(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    )

    /**
     * Grants [:MEMBER], replacing any existing [:ADMIN] or [:MAINTAINER] edge — a user holds a single
     * permission relation per entity (see [PermissionRelation]).
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId})
        MATCH (e:`:#{literal(#entityLabel)}` {id: $entityId})
        OPTIONAL MATCH (u)-[old:ADMIN|MAINTAINER]->(e)
        DELETE old
        MERGE (u)-[r:MEMBER]->(e)
        RETURN r
    """,
    )
    fun createMemberPermission(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    )

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        DELETE r
    """,
    )
    fun deleteAdminPermission(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    )

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:MAINTAINER]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        DELETE r
    """,
    )
    fun deleteMaintainerPermission(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    )

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:MEMBER]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        DELETE r
    """,
    )
    fun deleteMemberPermission(
        @Param("userId") userId: String,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    )

    // User listing queries

    @Query(
        $$"""
        MATCH (u:User)-[r:ADMIN|MAINTAINER|MEMBER]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        RETURN u.id
    """,
    )
    fun findUsersWithAnyPermission(
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    @Query(
        $$"""
        MATCH (u:User)-[r:ADMIN]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        RETURN u.id
    """,
    )
    fun findUsersWithAdminPermission(
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    @Query(
        $$"""
        MATCH (u:User)-[r:MAINTAINER]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        RETURN u.id
    """,
    )
    fun findUsersWithMaintainerPermission(
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    @Query(
        $$"""
        MATCH (u:User)-[r:MEMBER]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        RETURN u.id
    """,
    )
    fun findUsersWithMemberPermission(
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    // Entity listing queries

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN]->(e:`:#{literal(#entityLabel)}`)
        RETURN e.id
    """,
    )
    fun findEntitiesWhereUserIsAdmin(
        @Param("userId") userId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN|MAINTAINER]->(e:`:#{literal(#entityLabel)}`)
        RETURN e.id
    """,
    )
    fun findEntitiesWhereUserIsMaintainerOrAdmin(
        @Param("userId") userId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN|MAINTAINER|MEMBER]->(e:`:#{literal(#entityLabel)}`)
        RETURN e.id
    """,
    )
    fun findEntitiesWhereUserHasAccess(
        @Param("userId") userId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[:ADMIN]->(n:Namespace)<-[:BELONGS_TO]-(e:`:#{literal(#entityLabel)}`)
        RETURN e.id
        UNION
        MATCH (u:User {id: $userId})-[:ADMIN]->(e:`:#{literal(#entityLabel)}`)
        RETURN e.id
    """,
    )
    fun findEntitiesWhereUserIsAdminTransitive(
        @Param("userId") userId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[:ADMIN|MAINTAINER]->(n:Namespace)<-[:BELONGS_TO]-(e:`:#{literal(#entityLabel)}`)
        WHERE e.userId IS NULL OR e.userId = u.id OR EXISTS { (u)-[:ADMIN]->(n) }
        RETURN e.id
        UNION
        MATCH (u:User {id: $userId})-[:ADMIN|MAINTAINER]->(e:`:#{literal(#entityLabel)}`)
        RETURN e.id
    """,
    )
    fun findEntitiesWhereUserIsMaintainerOrAdminTransitive(
        @Param("userId") userId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[:ADMIN|MAINTAINER|MEMBER]->(n:Namespace)<-[:BELONGS_TO]-(e:`:#{literal(#entityLabel)}`)
        WHERE e.userId IS NULL OR e.userId = u.id OR EXISTS { (u)-[:ADMIN]->(n) }
        RETURN e.id
        UNION
        MATCH (u:User {id: $userId})-[:ADMIN|MAINTAINER|MEMBER]->(e:`:#{literal(#entityLabel)}`)
        RETURN e.id
    """,
    )
    fun findEntitiesWhereUserHasAccessTransitive(
        @Param("userId") userId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    // Batch authorization queries — filter a candidate list of ids by user permission
    // in a single Cypher round-trip (1 logical query, 2 Cypher branches via UNION).
    // Same shape as findEntitiesWhereUserHasAccessTransitive / findEntitiesWhereUserIsAdminTransitive
    // but bounded by `e.id IN $ids` so the result set scales linearly with the input
    // rather than the namespace size.

    @Query(
        $$"""
        MATCH (u:User {id: $userId})
        MATCH (e:`:#{literal(#entityLabel)}`)
        WHERE e.id IN $ids
          AND (e.removed IS NULL OR e.removed = false)
          AND (
            ($checkPlatform AND e.namespaceId IS NULL AND e.userId IS NULL)
            OR EXISTS { (u)-[:ADMIN|MAINTAINER|MEMBER]->(e) }
            OR EXISTS {
              MATCH (e)-[:BELONGS_TO]->(n:Namespace)<-[:ADMIN|MAINTAINER|MEMBER]-(u)
              WHERE e.userId IS NULL OR e.userId = u.id OR EXISTS { (u)-[:ADMIN]->(n) }
            }
          )
        RETURN e.id
    """,
    )
    fun filterIdsWhereUserHasAccess(
        @Param("userId") userId: String,
        @Param("entityLabel") entityLabel: String,
        @Param("ids") ids: Collection<String>,
        @Param("checkPlatform") checkPlatform: Boolean,
    ): List<String>

    // The namespace edge is an EXISTS, not a pattern: as a pattern the planner expands every edge of the user
    // per candidate id (about 30x the db hits for a user holding 200 namespaces).
    @Query(
        $$"""
        MATCH (u:User {id: $userId})
        MATCH (e:`:#{literal(#entityLabel)}`)
        WHERE e.id IN $ids
          AND (e.removed IS NULL OR e.removed = false)
          AND (
            (u.isAdmin = true AND $checkPlatform AND e.namespaceId IS NULL AND e.userId IS NULL)
            OR EXISTS { (u)-[:ADMIN|MAINTAINER]->(e) }
            OR EXISTS {
              MATCH (e)-[:BELONGS_TO]->(n:Namespace)
              WHERE EXISTS { (u)-[:ADMIN|MAINTAINER]->(n) }
                AND (e.userId IS NULL OR e.userId = u.id OR EXISTS { (u)-[:ADMIN]->(n) })
            }
          )
        RETURN e.id
    """,
    )
    fun filterIdsWhereUserIsMaintainerOrAdmin(
        @Param("userId") userId: String,
        @Param("entityLabel") entityLabel: String,
        @Param("ids") ids: Collection<String>,
        @Param("checkPlatform") checkPlatform: Boolean,
    ): List<String>

    @Query(
        $$"""
        MATCH (u:User {id: $userId})
        MATCH (e:`:#{literal(#entityLabel)}`)
        WHERE e.id IN $ids
          AND (e.removed IS NULL OR e.removed = false)
          AND (
            (u.isAdmin = true AND $checkPlatform AND e.namespaceId IS NULL AND e.userId IS NULL)
            OR EXISTS { (u)-[:ADMIN]->(e) }
            OR EXISTS { (e)-[:BELONGS_TO]->(n:Namespace)<-[:ADMIN]-(u) }
          )
        RETURN e.id
    """,
    )
    fun filterIdsWhereUserIsAdmin(
        @Param("userId") userId: String,
        @Param("entityLabel") entityLabel: String,
        @Param("ids") ids: Collection<String>,
        @Param("checkPlatform") checkPlatform: Boolean,
    ): List<String>

    // ---------------------------------------------------------------------------------------------
    // Project-aware rules of a Case (silo). `Case` and `Project` are written literally: they are
    // constants, not parameters (see the security invariant above). A case whose projectId is null is
    // a namespace-level case and follows the historical rule, unchanged.
    // ---------------------------------------------------------------------------------------------

    /**
     * A direct [:ADMIN] edge on the case that still counts: the case is at namespace level, or the user still holds a
     * relation on the project of the case. A direct edge grants nothing to someone removed from the project.
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN]->(c:Case {id: $caseId})
        WHERE c.projectId IS NULL OR EXISTS { MATCH (u)-[:ADMIN|MEMBER]->(:Project {id: c.projectId}) }
        RETURN COUNT(r) > 0
    """,
    )
    fun hasDirectCaseAdminInSilo(
        @Param("userId") userId: String,
        @Param("caseId") caseId: String,
    ): Boolean

    /** Same as [hasDirectCaseAdminInSilo] for a direct [:ADMIN] or [:MEMBER] edge (READ). */
    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN|MEMBER]->(c:Case {id: $caseId})
        WHERE c.projectId IS NULL OR EXISTS { MATCH (u)-[:ADMIN|MEMBER]->(:Project {id: c.projectId}) }
        RETURN COUNT(r) > 0
    """,
    )
    fun hasDirectCaseMemberInSilo(
        @Param("userId") userId: String,
        @Param("caseId") caseId: String,
    ): Boolean

    /** The user is ADMIN of the project of the case: WRITE on every case of the project. False for a namespace-level case. */
    @Query(
        $$"""
        MATCH (c:Case {id: $caseId}) WHERE c.projectId IS NOT NULL
        MATCH (:User {id: $userId})-[:ADMIN]->(p:Project {id: c.projectId})
        RETURN COUNT(p) > 0
    """,
    )
    fun hasCaseAccessViaProjectAdmin(
        @Param("userId") userId: String,
        @Param("caseId") caseId: String,
    ): Boolean

    /** The user is ADMIN or MEMBER of the project of the case: READ on every case of the project. False for a namespace-level case. */
    @Query(
        $$"""
        MATCH (c:Case {id: $caseId}) WHERE c.projectId IS NOT NULL
        MATCH (:User {id: $userId})-[:ADMIN|MEMBER]->(p:Project {id: c.projectId})
        RETURN COUNT(p) > 0
    """,
    )
    fun hasCaseAccessViaProjectMember(
        @Param("userId") userId: String,
        @Param("caseId") caseId: String,
    ): Boolean

    /**
     * Batch READ filter of cases. Namespace-level cases keep today's rule (direct ADMIN or namespace ADMIN, see
     * [filterIdsWhereUserIsAdmin]); a project case is readable by a namespace ADMIN or by a relation on its project.
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId})
        MATCH (e:Case)
        WHERE e.id IN $ids
          AND (e.removed IS NULL OR e.removed = false)
          AND (
            (e.projectId IS NULL AND (
              EXISTS { (u)-[:ADMIN]->(e) }
              OR EXISTS { (e)-[:BELONGS_TO]->(:Namespace)<-[:ADMIN]-(u) }
            ))
            OR (e.projectId IS NOT NULL AND (
              EXISTS { (e)-[:BELONGS_TO]->(:Namespace)<-[:ADMIN]-(u) }
              OR EXISTS { MATCH (u)-[:ADMIN|MEMBER]->(:Project {id: e.projectId}) }
            ))
          )
        RETURN e.id
    """,
    )
    fun filterCaseIdsReadable(
        @Param("userId") userId: String,
        @Param("ids") ids: Collection<String>,
    ): List<String>

    /**
     * Batch WRITE filter of cases. Namespace-level cases keep today's rule; a project case is writable by a namespace
     * ADMIN, a project ADMIN, or a direct case ADMIN who still holds a relation on the project.
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId})
        MATCH (e:Case)
        WHERE e.id IN $ids
          AND (e.removed IS NULL OR e.removed = false)
          AND (
            (e.projectId IS NULL AND (
              EXISTS { (u)-[:ADMIN]->(e) }
              OR EXISTS { (e)-[:BELONGS_TO]->(:Namespace)<-[:ADMIN]-(u) }
            ))
            OR (e.projectId IS NOT NULL AND (
              EXISTS { (e)-[:BELONGS_TO]->(:Namespace)<-[:ADMIN]-(u) }
              OR EXISTS { MATCH (u)-[:ADMIN]->(:Project {id: e.projectId}) }
              OR (
                EXISTS { (u)-[:ADMIN]->(e) }
                AND EXISTS { MATCH (u)-[:ADMIN|MEMBER]->(:Project {id: e.projectId}) }
              )
            ))
          )
        RETURN e.id
    """,
    )
    fun filterCaseIdsWritable(
        @Param("userId") userId: String,
        @Param("ids") ids: Collection<String>,
    ): List<String>

    /** Batch READ filter of projects: a direct relation, or ADMIN of the namespace. A namespace MEMBER sees nothing. */
    @Query(
        $$"""
        MATCH (u:User {id: $userId})
        MATCH (p:Project)
        WHERE p.id IN $ids
          AND (p.removed IS NULL OR p.removed = false)
          AND (
            EXISTS { (u)-[:ADMIN|MEMBER]->(p) }
            OR EXISTS { (p)-[:BELONGS_TO]->(:Namespace)<-[:ADMIN]-(u) }
          )
        RETURN p.id
    """,
    )
    fun filterReadableProjectIds(
        @Param("userId") userId: String,
        @Param("ids") ids: Collection<String>,
    ): List<String>

    /**
     * Batch-sets the ADMIN role on users of an entity. The [:ADMIN] edge replaces any
     * [:MAINTAINER] or [:MEMBER] edge — a user holds a single permission relation per entity
     * (see [PermissionRelation]).
     *
     * For each userId in [userIds]:
     * - Deletes any existing [:MAINTAINER]/[:MEMBER] relation and creates/keeps [:ADMIN].
     * - Creates [:ADMIN] directly when no relation exists.
     * - No-op when [:ADMIN] already exists and nothing else needs deleting.
     * - Silently skips non-existent User nodes (the `MATCH (u:User {id: uid})` filters them).
     *
     * The [:STARRED] edge (if any) is untouched — it is a separate relationship and
     * survives the permission-type change without any property-copying logic.
     *
     * Returns the userIds that were successfully processed.
     */
    @Query(
        $$"""
            UNWIND $userIds AS uid
            MATCH (u:User {id: uid})
            MATCH (e:`:#{literal(#entityLabel)}` {id: $entityId})
            OPTIONAL MATCH (u)-[old:MAINTAINER|MEMBER]->(e)
            DELETE old
            MERGE (u)-[:ADMIN]->(e)
            RETURN uid
            """,
    )
    fun batchSetAdminRole(
        @Param("userIds") userIds: List<String>,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    /**
     * Batch-sets the MAINTAINER role on users of an entity (Namespace only, enforced by the service). The
     * [:MAINTAINER] edge replaces any [:ADMIN] or [:MEMBER] edge — a user holds a single permission relation
     * per entity (see [PermissionRelation]). Same per-user semantics as [batchSetAdminRole].
     *
     * Returns the userIds that were successfully processed.
     */
    @Query(
        $$"""
            UNWIND $userIds AS uid
            MATCH (u:User {id: uid})
            MATCH (e:`:#{literal(#entityLabel)}` {id: $entityId})
            OPTIONAL MATCH (u)-[old:ADMIN|MEMBER]->(e)
            DELETE old
            MERGE (u)-[:MAINTAINER]->(e)
            RETURN uid
            """,
    )
    fun batchSetMaintainerRole(
        @Param("userIds") userIds: List<String>,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    /**
     * Batch-sets the MEMBER role on users of an entity. The [:MEMBER] edge replaces any
     * [:ADMIN] or [:MAINTAINER] edge — a user holds a single permission relation per entity
     * (see [PermissionRelation]).
     *
     * For each userId in [userIds]:
     * - Deletes any existing [:ADMIN]/[:MAINTAINER] relation and creates/keeps [:MEMBER].
     * - Creates [:MEMBER] directly when no relation exists.
     * - No-op when [:MEMBER] already exists and nothing else needs deleting.
     * - Silently skips non-existent User nodes.
     *
     * The [:STARRED] edge (if any) is untouched — it is a separate relationship and
     * survives the permission-type change without any property-copying logic.
     *
     * Returns the userIds that were successfully processed.
     */
    @Query(
        $$"""
            UNWIND $userIds AS uid
            MATCH (u:User {id: uid})
            MATCH (e:`:#{literal(#entityLabel)}` {id: $entityId})
            OPTIONAL MATCH (u)-[old:ADMIN|MAINTAINER]->(e)
            DELETE old
            MERGE (u)-[:MEMBER]->(e)
            RETURN uid
            """,
    )
    fun batchSetMemberRole(
        @Param("userIds") userIds: List<String>,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    /**
     * Returns one `{userId, relation}` map per direct relation of the given [userIds] on an entity.
     *
     * Only direct [:ADMIN], [:MAINTAINER] and [:MEMBER] edges are considered — no transitive namespace
     * traversal. Users in [userIds] with no relation on the entity are simply absent
     * from the result.
     *
     * Built as a single-column `collect` of maps: Spring Data Neo4j rejects a multi-column `RETURN`
     * ("Records with more than one value cannot be converted without a mapper"), and a typed projection
     * is materialized through this repository's [UserNode] domain type, which such a row cannot instantiate.
     */
    @Query(
        $$"""
        UNWIND $userIds AS uid
        MATCH (u:User {id: uid})-[r:ADMIN|MAINTAINER|MEMBER]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        RETURN collect({userId: u.id, relation: type(r)})
        """,
    )
    fun findRelationsForUsers(
        @Param("userIds") userIds: Collection<String>,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<Map<String, Any>>

    /**
     * Returns one `{entityId, relation}` map per direct relation [userId] holds on an entity of the label.
     * Same single-column `collect` shape as [findRelationsForUsers], for the same reason.
     */
    @Query(
        $$"""
        MATCH (u:User {id: $userId})-[r:ADMIN|MAINTAINER|MEMBER]->(e:`:#{literal(#entityLabel)}`)
        RETURN collect({entityId: e.id, relation: type(r)})
        """,
    )
    fun findRelationsForUser(
        @Param("userId") userId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<Map<String, Any>>

    /**
     * Batch-revoke all relations ([:ADMIN], [:MAINTAINER] and [:MEMBER]) from users on an entity.
     *
     * Silently skips non-existent User nodes and users without any relation.
     * Returns the userIds for which at least one relation was removed.
     */
    @Query(
        $$"""
        UNWIND $userIds AS uid
        MATCH (u:User {id: uid})-[r:ADMIN|MAINTAINER|MEMBER]->(e:`:#{literal(#entityLabel)}` {id: $entityId})
        DELETE r
        RETURN DISTINCT uid
        """,
    )
    fun batchRevoke(
        @Param("userIds") userIds: List<String>,
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): List<String>

    /**
     * Returns true when an entity with [entityId] and label [entityLabel] is
     * genuinely platform-scoped: both [namespaceId] and [userId] scalar properties
     * are NULL on the node.
     *
     * Guards against user-global overlays (namespaceId IS NULL, userId IS NOT NULL)
     * being mistakenly treated as platform-readable by any authenticated user.
     */
    @Query(
        $$"""MATCH (e:`:#{literal(#entityLabel)}` {id: $entityId})
        WHERE e.namespaceId IS NULL
          AND e.userId IS NULL
        RETURN COUNT(e) > 0""",
    )
    fun isPlatformScoped(
        @Param("entityId") entityId: String,
        @Param("entityLabel") entityLabel: String,
    ): Boolean
}
