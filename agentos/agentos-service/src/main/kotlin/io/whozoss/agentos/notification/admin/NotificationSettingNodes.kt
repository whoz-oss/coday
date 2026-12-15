package io.whozoss.agentos.notification.admin

import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import org.springframework.data.neo4j.core.schema.Id
import org.springframework.data.neo4j.core.schema.Node
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.time.Instant

/**
 * Spring Data Neo4j projection of [NotificationChannelSetting]. [configurationJson] holds the whole configuration as
 * one JSON string; it is encrypted by [Neo4jNotificationSettingRepository] around every write and read, so this class
 * only ever sees what the repository hands it.
 */
@Node("NotificationChannelSetting")
data class NotificationChannelSettingNode(
    @Id val id: String,
    val channelId: String,
    val enabled: Boolean,
    val configurationJson: String,
    val modifiedAt: Instant,
    val modifiedBy: String? = null,
) {
    fun toDomain(objectMapper: ObjectMapper): NotificationChannelSetting =
        NotificationChannelSetting(
            channelId = NotificationChannelId(channelId),
            enabled = enabled,
            configuration =
                (runCatching { objectMapper.readTree(configurationJson) }.getOrNull() as? ObjectNode)
                    ?: objectMapper.createObjectNode(),
            modifiedAt = modifiedAt,
            modifiedBy = modifiedBy,
        )
}

/** Spring Data Neo4j projection of [NotificationTypeSetting]. [defaultsJson] is `{"<channelId>": true|false}`. */
@Node("NotificationTypeSetting")
data class NotificationTypeSettingNode(
    @Id val id: String,
    val typeId: String,
    val enabled: Boolean,
    val defaultsJson: String,
    val modifiedAt: Instant,
    val modifiedBy: String? = null,
) {
    fun toDomain(objectMapper: ObjectMapper): NotificationTypeSetting {
        val defaults = runCatching { objectMapper.readTree(defaultsJson) }.getOrNull()
        return NotificationTypeSetting(
            typeId = NotificationTypeId(typeId),
            enabled = enabled,
            defaultByChannel =
                defaults
                    ?.properties()
                    ?.asSequence()
                    ?.filter { it.value.isBoolean }
                    ?.associate { NotificationChannelId(it.key) to it.value.booleanValue() }
                    .orEmpty(),
            modifiedAt = modifiedAt,
            modifiedBy = modifiedBy,
        )
    }
}
