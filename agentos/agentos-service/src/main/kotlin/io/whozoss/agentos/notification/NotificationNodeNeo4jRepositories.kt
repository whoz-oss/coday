package io.whozoss.agentos.notification

import org.springframework.data.neo4j.repository.Neo4jRepository
import org.springframework.data.neo4j.repository.query.Query
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Spring Data Neo4j repository for [NotificationNode].
 *
 * Every read that serves a user is keyed on `recipientUserId`, ignores what expired or what the user deleted, and lists
 * only the notifications whose in-app delivery was accepted: a notification kept for idempotency alone (in-app turned
 * off, or deleted by the user) is never shown.
 */
interface NotificationNodeNeo4jRepository : Neo4jRepository<NotificationNode, String> {
    @Query(
        $$"""
        MATCH (n:Notification {recipientUserId: $recipientUserId, idempotencyKey: $idempotencyKey})
        RETURN n LIMIT 1
        """,
    )
    fun findByIdempotencyKey(
        recipientUserId: String,
        idempotencyKey: String,
    ): NotificationNode?

    /** The user's notification with that id when it is unexpired, not deleted and its in-app delivery was accepted. */
    @Query(
        $$"""
        MATCH (n:Notification {id: $id, recipientUserId: $userId})
        WHERE n.expiresAt > $now
          AND n.deletedAt IS NULL
          AND EXISTS {
              MATCH (:NotificationDelivery {channelId: 'in-app', status: 'ACCEPTED'})-[:FOR_NOTIFICATION]->(n)
          }
        RETURN n LIMIT 1
        """,
    )
    fun findVisible(
        userId: String,
        id: String,
        now: Instant,
    ): NotificationNode?

    /** Resolves (and reads) the still unresolved notifications of that key; returns them after the update. */
    @Query(
        $$"""
        MATCH (n:Notification {idempotencyKey: $idempotencyKey})
        WHERE n.resolvedAt IS NULL
        SET n.resolvedAt = $now, n.readAt = coalesce(n.readAt, $now)
        RETURN n
        """,
    )
    fun resolveByIdempotencyKey(
        idempotencyKey: String,
        now: Instant,
    ): List<NotificationNode>

    @Query(
        $$"""
        MATCH (n:Notification)
        WHERE n.recipientUserId = $userId
          AND n.expiresAt > $now
          AND n.deletedAt IS NULL
          AND EXISTS {
              MATCH (:NotificationDelivery {channelId: 'in-app', status: 'ACCEPTED'})-[:FOR_NOTIFICATION]->(n)
          }
        RETURN n
        ORDER BY CASE WHEN n.readAt IS NULL THEN 0 ELSE 1 END, n.createdAt DESC, n.id
        SKIP $offset LIMIT $limit
        """,
    )
    fun findInbox(
        userId: String,
        now: Instant,
        offset: Int,
        limit: Int,
    ): List<NotificationNode>

    @Query(
        $$"""
        MATCH (n:Notification)
        WHERE n.recipientUserId = $userId
          AND n.expiresAt > $now
          AND n.deletedAt IS NULL
          AND EXISTS {
              MATCH (:NotificationDelivery {channelId: 'in-app', status: 'ACCEPTED'})-[:FOR_NOTIFICATION]->(n)
          }
        RETURN count(n)
        """,
    )
    fun countInbox(
        userId: String,
        now: Instant,
    ): Int

    @Query(
        $$"""
        MATCH (n:Notification)
        WHERE n.recipientUserId = $userId
          AND n.expiresAt > $now
          AND n.deletedAt IS NULL
          AND n.readAt IS NULL
          AND EXISTS {
              MATCH (:NotificationDelivery {channelId: 'in-app', status: 'ACCEPTED'})-[:FOR_NOTIFICATION]->(n)
          }
        RETURN count(n)
        """,
    )
    fun countUnread(
        userId: String,
        now: Instant,
    ): Int

    /** Number of notifications of the user, visible in the inbox, with that id: 1 or 0. Sets `readAt` only when null. */
    @Query(
        $$"""
        MATCH (n:Notification {id: $id, recipientUserId: $userId})
        WHERE n.expiresAt > $now
          AND n.deletedAt IS NULL
          AND EXISTS {
              MATCH (:NotificationDelivery {channelId: 'in-app', status: 'ACCEPTED'})-[:FOR_NOTIFICATION]->(n)
          }
        SET n.readAt = coalesce(n.readAt, $now)
        RETURN count(n)
        """,
    )
    fun markRead(
        userId: String,
        id: String,
        now: Instant,
    ): Int

    /** Number of notifications that were unread and are now read. */
    @Query(
        $$"""
        MATCH (n:Notification)
        WHERE n.recipientUserId = $userId
          AND n.expiresAt > $now
          AND n.deletedAt IS NULL
          AND n.readAt IS NULL
          AND EXISTS {
              MATCH (:NotificationDelivery {channelId: 'in-app', status: 'ACCEPTED'})-[:FOR_NOTIFICATION]->(n)
          }
        SET n.readAt = $now
        RETURN count(n)
        """,
    )
    fun markAllRead(
        userId: String,
        now: Instant,
    ): Int

    /**
     * Soft deletes the user's notifications among [ids] that are visible in the inbox, and returns the ids deleted.
     * The node stays until it expires, so that the idempotency key still finds it.
     */
    @Query(
        $$"""
        MATCH (n:Notification)
        WHERE n.recipientUserId = $userId
          AND n.id IN $ids
          AND n.expiresAt > $now
          AND n.deletedAt IS NULL
          AND EXISTS {
              MATCH (:NotificationDelivery {channelId: 'in-app', status: 'ACCEPTED'})-[:FOR_NOTIFICATION]->(n)
          }
        SET n.deletedAt = $now
        RETURN n.id
        """,
    )
    fun softDelete(
        userId: String,
        ids: List<String>,
        now: Instant,
    ): List<String>

    /** Deletes up to [batch] expired notifications and their deliveries; returns how many notifications went. */
    @Query(
        $$"""
        MATCH (n:Notification)
        WHERE n.expiresAt <= $now
        WITH n LIMIT $batch
        OPTIONAL MATCH (d:NotificationDelivery {notificationId: n.id})
        WITH n, collect(d) AS deliveries
        FOREACH (x IN deliveries | DETACH DELETE x)
        DETACH DELETE n
        RETURN count(*)
        """,
    )
    fun deleteExpired(
        now: Instant,
        batch: Int,
    ): Int

    /**
     * Physically removes the notifications about the cases [caseIds] (a mention carries a snippet of the message) and
     * their deliveries, whatever their expiry. Returns how many notifications went.
     */
    @Transactional
    @Query(
        $$"""
        MATCH (n:Notification)
        WHERE n.entityType = 'Case' AND n.entityId IN $caseIds
        OPTIONAL MATCH (d:NotificationDelivery {notificationId: n.id})
        WITH n, collect(d) AS deliveries
        FOREACH (x IN deliveries | DETACH DELETE x)
        DETACH DELETE n
        RETURN count(*)
        """,
    )
    fun eraseAboutCases(caseIds: List<String>): Int

    /**
     * Physically removes the notifications of [typeId] about the case [caseId] whose stored variables contain [needle]
     * (the `"snippet":"..."` pair of a deleted message), and their deliveries. Returns how many notifications went.
     */
    @Transactional
    @Query(
        $$"""
        MATCH (n:Notification)
        WHERE n.entityType = 'Case' AND n.entityId = $caseId AND n.typeId = $typeId AND n.variablesJson CONTAINS $needle
        OPTIONAL MATCH (d:NotificationDelivery {notificationId: n.id})
        WITH n, collect(d) AS deliveries
        FOREACH (x IN deliveries | DETACH DELETE x)
        DETACH DELETE n
        RETURN count(*)
        """,
    )
    fun eraseMentionsQuoting(
        caseId: String,
        typeId: String,
        needle: String,
    ): Int
}

/** Spring Data Neo4j repository for [NotificationDeliveryNode]. */
interface NotificationDeliveryNodeNeo4jRepository : Neo4jRepository<NotificationDeliveryNode, String> {
    @Query(
        $$"""
        MATCH (d:NotificationDelivery {notificationId: $notificationId})
        RETURN d ORDER BY d.channelId
        """,
    )
    fun findByNotificationId(notificationId: String): List<NotificationDeliveryNode>
}

/** Spring Data Neo4j repository for [NotificationPreferenceNode]. */
interface NotificationPreferenceNodeNeo4jRepository : Neo4jRepository<NotificationPreferenceNode, String> {
    @Query(
        $$"""
        MATCH (p:NotificationPreference {userId: $userId})
        RETURN p ORDER BY p.typeId, p.channelId
        """,
    )
    fun findByUserId(userId: String): List<NotificationPreferenceNode>

    /**
     * The one write path of a preference: creates or updates the row of the `(user, type, channel)` triple.
     * The `FOR_USER` edge is added when the user node exists.
     */
    @Query(
        $$"""
        MERGE (p:NotificationPreference {userId: $userId, typeId: $typeId, channelId: $channelId})
        ON CREATE SET p.id = randomUUID()
        SET p.enabled = $enabled, p.modifiedAt = $now
        WITH p
        OPTIONAL MATCH (u:User {id: $userId})
        FOREACH (x IN CASE WHEN u IS NULL THEN [] ELSE [u] END | MERGE (p)-[:FOR_USER]->(x))
        RETURN count(DISTINCT p)
        """,
    )
    fun upsert(
        userId: String,
        typeId: String,
        channelId: String,
        enabled: Boolean,
        now: Instant,
    ): Int

    @Query(
        $$"""
        MATCH (p:NotificationPreference {userId: $userId, typeId: $typeId, channelId: $channelId})
        DETACH DELETE p
        RETURN count(*)
        """,
    )
    fun deleteByTriple(
        userId: String,
        typeId: String,
        channelId: String,
    ): Int
}
