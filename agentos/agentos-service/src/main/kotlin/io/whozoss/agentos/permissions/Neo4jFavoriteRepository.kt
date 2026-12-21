package io.whozoss.agentos.permissions

import io.whozoss.agentos.caseFlow.CaseNodeNeo4jRepository
import io.whozoss.agentos.namespace.NamespaceNodeNeo4jRepository
import io.whozoss.agentos.project.ProjectNodeNeo4jRepository
import mu.KLogging
import java.time.ZonedDateTime

/**
 * Neo4j implementation of [FavoriteRepository].
 *
 * Delegates to [CaseNodeNeo4jRepository], [NamespaceNodeNeo4jRepository] and [ProjectNodeNeo4jRepository], which own
 * all Cypher queries for the `[:WATCHES]` relationship on Case, Namespace and Project nodes.
 *
 * The legacy `[:STARRED]` plain edge has been replaced by the
 * `[:WATCHES]` relationship-with-properties, which consolidates
 * both the favorite flag ([DirectRelation.favorite]) and the read timestamp
 * ([DirectRelation.readAt]) on a single edge.
 */
class Neo4jFavoriteRepository(
    private val caseNodeNeo4jRepository: CaseNodeNeo4jRepository,
    private val namespaceNodeNeo4jRepository: NamespaceNodeNeo4jRepository,
    private val projectNodeNeo4jRepository: ProjectNodeNeo4jRepository,
) : FavoriteRepository {
    companion object : KLogging()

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

                EntityType.NAMESPACE -> {
                    when (favorite) {
                        true -> namespaceNodeNeo4jRepository.mergeFavorite(userId = userId, namespaceId = entityId) > 0
                        false -> namespaceNodeNeo4jRepository.clearFavorite(userId = userId, namespaceId = entityId) > 0
                    }
                }

                EntityType.PROJECT -> {
                    when (favorite) {
                        true -> projectNodeNeo4jRepository.mergeFavorite(userId = userId, projectId = entityId) > 0
                        false -> projectNodeNeo4jRepository.clearFavorite(userId = userId, projectId = entityId) > 0
                    }
                }

                else -> {
                    logger.warn { "setFavorite not supported for entityType=$entityType" }
                    false
                }
            }
        } catch (e: Exception) {
            // safe: favorite graph failure on our own ids
            logger.error(e) { "Error setting favorite=$favorite for user=$userId on $entityType:$entityId" }
            throw e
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
            // safe: favorite graph failure on our own ids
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

                EntityType.PROJECT -> projectNodeNeo4jRepository.findFavoriteIds(userId).toSet()

                EntityType.CASE -> listDirectRelations(userId, entityType).filterValues { it.favorite }.keys

                else -> {
                    logger.warn { "listFavoriteIds not supported for entityType=$entityType" }
                    emptySet()
                }
            }
        } catch (e: Exception) {
            // safe: favorite graph failure on our own ids
            logger.error(e) { "Error listing favorite ids for user=$userId, type=$entityType" }
            emptySet()
        }
}
