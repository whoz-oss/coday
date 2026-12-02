package io.whozoss.agentos.notification.admin

import org.springframework.data.neo4j.repository.Neo4jRepository
import org.springframework.data.neo4j.repository.query.Query
import java.time.Instant

/** Spring Data Neo4j repository for [NotificationChannelSettingNode]. */
interface NotificationChannelSettingNodeNeo4jRepository : Neo4jRepository<NotificationChannelSettingNode, String> {
    @Query(
        $$"""
        MATCH (s:NotificationChannelSetting)
        RETURN s ORDER BY s.channelId
        """,
    )
    fun findAllSettings(): List<NotificationChannelSettingNode>

    /** The one write path: creates or updates the row of the channel. */
    @Query(
        $$"""
        MERGE (s:NotificationChannelSetting {channelId: $channelId})
        ON CREATE SET s.id = randomUUID()
        SET s.enabled = $enabled, s.configurationJson = $configurationJson,
            s.modifiedAt = $modifiedAt, s.modifiedBy = $modifiedBy
        RETURN count(s)
        """,
    )
    fun upsert(
        channelId: String,
        enabled: Boolean,
        configurationJson: String,
        modifiedAt: Instant,
        modifiedBy: String?,
    ): Int
}

/** Spring Data Neo4j repository for [NotificationTypeSettingNode]. */
interface NotificationTypeSettingNodeNeo4jRepository : Neo4jRepository<NotificationTypeSettingNode, String> {
    @Query(
        $$"""
        MATCH (s:NotificationTypeSetting)
        RETURN s ORDER BY s.typeId
        """,
    )
    fun findAllSettings(): List<NotificationTypeSettingNode>

    /** The one write path: creates or updates the row of the type. */
    @Query(
        $$"""
        MERGE (s:NotificationTypeSetting {typeId: $typeId})
        ON CREATE SET s.id = randomUUID()
        SET s.enabled = $enabled, s.defaultsJson = $defaultsJson,
            s.modifiedAt = $modifiedAt, s.modifiedBy = $modifiedBy
        RETURN count(s)
        """,
    )
    fun upsert(
        typeId: String,
        enabled: Boolean,
        defaultsJson: String,
        modifiedAt: Instant,
        modifiedBy: String?,
    ): Int
}
