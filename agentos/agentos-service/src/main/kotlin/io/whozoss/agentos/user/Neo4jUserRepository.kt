package io.whozoss.agentos.user

import io.whozoss.agentos.sdk.api.user.UsersListFilters
import io.whozoss.agentos.user.UserRepository.Companion.USER_PARENT_KEY
import mu.KLogging
import org.springframework.data.neo4j.core.Neo4jTemplate
import org.springframework.data.repository.findByIdOrNull
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Neo4j-backed implementation of [UserRepository].
 *
 * Users are root-level entities. The parent type is [String] and the only
 * valid value is [USER_PARENT_KEY] = "all".
 * [findByParent] and [deleteByParent] ignore the actual value and operate on
 * all non-removed users.
 *
 * [findByExternalId] delegates to an indexed Cypher query.
 */
open class Neo4jUserRepository(
    private val userNodeNeo4jRepository: UserNodeNeo4jRepository,
    private val neo4jTemplate: Neo4jTemplate,
) : UserRepository {
    override fun save(entity: User): User =
        userNodeNeo4jRepository
            .save(UserNode.fromDomain(entity))
            .also { if (!entity.metadata.removed) userNodeNeo4jRepository.setActive(it.id) }
            .toDomain()
            .also { logger.debug { "[Neo4jUserRepository] Saved user ${it.id}" } }

    override fun findByIds(ids: Collection<UUID>, withRemoved: Boolean): List<User> =
        userNodeNeo4jRepository
            .findAllById(ids.map { it.toString() })
            .filter { withRemoved || it.removed != true }
            .map { it.toDomain() }

    /**
     * [parentId] is always [USER_PARENT_KEY] = "all".
     * Returns all non-removed users.
     */
    override fun findByParent(parentId: String): List<User> = userNodeNeo4jRepository.findAllActive().map { it.toDomain() }

    override fun findByExternalId(externalId: String): User? = userNodeNeo4jRepository.findActiveByExternalId(externalId)?.toDomain()

    override fun findByExternalIds(externalIds: Set<String>): List<User> =
        userNodeNeo4jRepository.findActiveByExternalIds(externalIds).map { it.toDomain() }

    override fun findPage(
        filters: UsersListFilters,
        afterExternalId: String?,
        limit: Int,
    ): List<User> {
        val (cypher, params) = usersPageCypher(filters, afterExternalId, limit)
        return neo4jTemplate.findAll(cypher, params, UserNode::class.java).map { it.toDomain() }
    }

    override fun countMatching(filters: UsersListFilters): Long {
        val (cypher, params) = usersCountCypher(filters)
        return neo4jTemplate.count(cypher, params)
    }

    override fun search(
        query: String,
        limit: Int,
    ): List<User> = userNodeNeo4jRepository.searchActive(query.trim().lowercase(), limit).map { it.toDomain() }

    override fun findActiveByEmail(email: String): List<User> =
        email
            .trim()
            .lowercase()
            .takeIf { it.isNotEmpty() }
            ?.let { userNodeNeo4jRepository.findActiveByEmail(it) }
            .orEmpty()
            .map { it.toDomain() }

    override fun count(): Long = userNodeNeo4jRepository.countActive()

    override fun delete(id: UUID): Boolean =
        userNodeNeo4jRepository
            .findByIdOrNull(id.toString())
            ?.takeIf { it.removed != true }
            ?.let { node ->
                userNodeNeo4jRepository.save(node.copy(removed = true))
                userNodeNeo4jRepository.setInactive(node.id)
                logger.debug { "[Neo4jUserRepository] Soft-deleted user $id" }
                true
            } ?: false

    @Transactional
    open override fun deleteByParent(parentId: String): Int {
        val active = userNodeNeo4jRepository.findAllActive()
        userNodeNeo4jRepository.saveAll(active.map { it.copy(removed = true) })
        userNodeNeo4jRepository.setInactiveByIds(active.map { it.id })
        logger.debug { "[Neo4jUserRepository] Soft-deleted ${active.size} users" }
        return active.size
    }

    companion object : KLogging()
}

private fun usersPageCypher(
    filters: UsersListFilters,
    afterExternalId: String?,
    limit: Int,
): Pair<String, Map<String, Any>> =
    usersScope(filters, afterExternalId).let { (scope, params) ->
        $$"$$scope RETURN u ORDER BY u.externalId ASC LIMIT $limit" to params + ("limit" to limit)
    }

private fun usersCountCypher(filters: UsersListFilters): Pair<String, Map<String, Any>> =
    usersScope(filters, null).let { (scope, params) -> "$scope RETURN count(u)" to params }

/**
 * The MATCH/WHERE selecting the listed users. Every caller-supplied value is a bound parameter and the text matches
 * are literal, so the filter text cannot change the statement. The CONTAINS matches are case-sensitive and not wrapped
 * in a function, so the TEXT indexes `user_externalId_text_index` and `user_email_text_index` can serve them; the range index
 * `user_externalId` serves the sort and the cursor. "Active" is the `removed` property, like every other user and
 * namespace read.
 * On the namespace path, `WITH DISTINCT u` is a deliberate planner barrier that reads the namespace's links first
 * (otherwise the planner cross-joins the namespace with the text-index scans) and dedupes users holding several of
 * the ADMIN, MAINTAINER and MEMBER links: do not simplify it away.
 */
private fun usersScope(
    filters: UsersListFilters,
    afterExternalId: String?,
): Pair<String, Map<String, Any>> {
    val params = mutableMapOf<String, Any>()
    val match =
        filters.namespaceId
            ?.let {
                params["namespaceId"] = it.toString()
                $$"MATCH (n:Namespace {id: $namespaceId}) WHERE NOT COALESCE(n.removed, false) MATCH (u:User)-[:ADMIN|MAINTAINER|MEMBER]->(n) WITH DISTINCT u"
            } ?: "MATCH (u:User)"
    val predicates = mutableListOf("u.externalId IS NOT NULL", "NOT COALESCE(u.removed, false)")
    afterExternalId?.let {
        predicates += $$"u.externalId > $afterExternalId"
        params["afterExternalId"] = it
    }
    filters.fullText?.takeIf { it.isNotBlank() }?.let {
        predicates += $$"(u.externalId CONTAINS $fullText OR u.email CONTAINS $fullText)"
        params["fullText"] = it
    }
    return "$match WHERE ${predicates.joinToString(" AND ")}" to params
}
