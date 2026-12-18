package io.whozoss.agentos.permissions

import io.whozoss.agentos.caseFlow.CaseNodeNeo4jRepository
import io.whozoss.agentos.namespace.NamespaceNodeNeo4jRepository
import mu.KLogging
import org.springframework.dao.TransientDataAccessException
import java.time.ZonedDateTime
import kotlin.random.Random

/**
 * Neo4j implementation of [FavoriteRepository].
 *
 * Delegates to [CaseNodeNeo4jRepository] and [NamespaceNodeNeo4jRepository], which own all Cypher queries
 * for the `[:WATCHES]` relationship on Case and Namespace nodes.
 *
 * The legacy `[:STARRED]` plain edge has been replaced by the
 * `[:WATCHES]` relationship-with-properties, which consolidates
 * both the favorite flag ([DirectRelation.favorite]) and the read timestamp
 * ([DirectRelation.readAt]) on a single edge.
 */
class Neo4jFavoriteRepository(
    private val caseNodeNeo4jRepository: CaseNodeNeo4jRepository,
    private val namespaceNodeNeo4jRepository: NamespaceNodeNeo4jRepository,
) : FavoriteRepository {
    companion object : KLogging() {
        private const val MAX_TRANSIENT_ATTEMPTS = 5
        private const val RETRY_BACKOFF_MS = 20L
    }

    override fun setFavorite(
        userId: String,
        entityType: EntityType,
        entityId: String,
        favorite: Boolean,
    ): Boolean =
        try {
            when (entityType) {
                EntityType.CASE -> {
                    when (favorite) {
                        true -> {
                            caseNodeNeo4jRepository.mergeFavorite(
                                userId = userId,
                                caseId = entityId,
                            ) > 0
                        }

                        false -> {
                            caseNodeNeo4jRepository.clearFavorite(
                                userId = userId,
                                caseId = entityId,
                            ) > 0
                        }
                    }
                }

                else -> {
                    logger.warn { "setFavorite not supported for entityType=$entityType" }
                    false
                }
            }
        } catch (e: Exception) {
            logger.error(e) { "Error setting favorite=$favorite for user=$userId on $entityType:$entityId" }
            throw e
        }

    override fun replaceFavorite(
        userId: String,
        entityType: EntityType,
        entityId: String,
    ): Boolean =
        try {
            when (entityType) {
                EntityType.NAMESPACE ->
                    retryTransient { namespaceNodeNeo4jRepository.replaceFavorite(userId, entityId) } > 0

                else -> {
                    logger.warn { "replaceFavorite not supported for entityType=$entityType" }
                    false
                }
            }
        } catch (e: Exception) {
            logger.error(e) { "Error replacing favorite for user=$userId on $entityType:$entityId" }
            throw e
        }

    override fun replaceFavoriteIfUnchanged(
        userId: String,
        entityType: EntityType,
        entityId: String,
        expectedIds: Set<String>,
    ): Boolean =
        try {
            when (entityType) {
                EntityType.NAMESPACE ->
                    retryTransient {
                        namespaceNodeNeo4jRepository.replaceFavoriteIfUnchanged(userId, entityId, expectedIds.toList())
                    } > 0

                else -> {
                    logger.warn { "replaceFavoriteIfUnchanged not supported for entityType=$entityType" }
                    false
                }
            }
        } catch (e: Exception) {
            logger.error(e) { "Error replacing favorite if unchanged for user=$userId on $entityType:$entityId" }
            throw e
        }

    /**
     * Runs one of the two favorite writes, retrying it when Neo4j aborts the transaction with a transient error.
     * These writes take a lock, and Neo4j may abort a transaction waiting on one (deadlock, lock timeout) with an
     * error the client is expected to retry; an SDN `@Query` outside a managed `executeWrite` never retries by
     * itself. Both writes are safe to replay (idempotent replace; the compare-and-set re-reads under the lock), and
     * each attempt must be its own transaction: no `@Transactional` on the callers.
     */
    private fun <T> retryTransient(write: () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return write()
            } catch (e: TransientDataAccessException) {
                if (attempt >= MAX_TRANSIENT_ATTEMPTS) throw e
                logger.debug(e) { "Transient Neo4j error on a favorite write, attempt $attempt, retrying" }
                Thread.sleep(RETRY_BACKOFF_MS * attempt + Random.nextLong(RETRY_BACKOFF_MS))
                attempt++
            }
        }
    }

    override fun listDirectRelations(
        userId: String,
        entityType: EntityType,
    ): Map<String, DirectRelation> =
        try {
            when (entityType) {
                EntityType.CASE -> {
                    // Rows are already collapsed one-per-case by the Cypher query, so no manual
                    // de-duplication is needed. ADMIN wins when the user holds both ADMIN and MEMBER.
                    caseNodeNeo4jRepository.findDirectRelations(userId).associate { row ->
                        val caseId = row["caseId"] as String
                        val relations = (row["relations"] as List<*>).map { it.toString() }
                        // Temporal values come back from the Neo4j driver as ZonedDateTime in raw Map projections.
                        val favorite = (row["favorite"] as? Boolean) ?: false
                        val readAt = (row["readAt"] as? ZonedDateTime)?.toInstant()
                        val relation =
                            if (PermissionRelation.ADMIN.name in relations) {
                                PermissionRelation.ADMIN
                            } else {
                                PermissionRelation.MEMBER
                            }
                        caseId to DirectRelation(relation = relation, favorite = favorite, readAt = readAt)
                    }
                }

                else -> {
                    logger.warn { "listDirectRelations not supported for entityType=$entityType" }
                    emptyMap()
                }
            }
        } catch (e: Exception) {
            logger.error(e) { "Error listing direct relations for user=$userId, type=$entityType" }
            emptyMap()
        }

    override fun listFavoriteIds(
        userId: String,
        entityType: EntityType,
    ): Set<String> =
        try {
            when (entityType) {
                EntityType.NAMESPACE -> namespaceNodeNeo4jRepository.findFavoriteIds(userId).toSet()

                EntityType.CASE -> listDirectRelations(userId, entityType).filterValues { it.favorite }.keys

                else -> {
                    logger.warn { "listFavoriteIds not supported for entityType=$entityType" }
                    emptySet()
                }
            }
        } catch (e: Exception) {
            logger.error(e) { "Error listing favorite ids for user=$userId, type=$entityType" }
            emptySet()
        }
}
