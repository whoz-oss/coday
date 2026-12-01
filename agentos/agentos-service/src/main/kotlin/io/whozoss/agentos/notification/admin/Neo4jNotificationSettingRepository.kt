package io.whozoss.agentos.notification.admin

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.agentos.encryption.FieldEncryptor
import org.springframework.transaction.annotation.Transactional

/**
 * Neo4j-backed [NotificationSettingRepository].
 *
 * The configuration of a channel may hold secrets, so the whole JSON is encrypted as one unit before it is written and
 * decrypted after it is read, right here around the Spring Data calls: the same pattern as
 * [io.whozoss.agentos.authSetting.Neo4jAuthSettingRepository]. A configuration that cannot be decrypted is read as
 * empty (the channel then reads as not configured) and the failure is not detailed, as it could echo the cipher.
 */
open class Neo4jNotificationSettingRepository(
    private val channelNodeRepository: NotificationChannelSettingNodeNeo4jRepository,
    private val typeNodeRepository: NotificationTypeSettingNodeNeo4jRepository,
    private val encryptor: FieldEncryptor,
    private val objectMapper: ObjectMapper,
) : NotificationSettingRepository {
    override fun findChannelSettings(): List<NotificationChannelSetting> =
        channelNodeRepository.findAllSettings().map { node ->
            val plain = runCatching { encryptor.decrypt(node.configurationJson) }.getOrDefault(EMPTY_JSON)
            node.copy(configurationJson = plain).toDomain(objectMapper)
        }

    override fun findTypeSettings(): List<NotificationTypeSetting> =
        typeNodeRepository.findAllSettings().map { it.toDomain(objectMapper) }

    @Transactional
    override fun saveChannelSetting(setting: NotificationChannelSetting) {
        channelNodeRepository.upsert(
            channelId = setting.channelId.value,
            enabled = setting.enabled,
            configurationJson = encryptor.encrypt(objectMapper.writeValueAsString(setting.configuration)),
            modifiedAt = setting.modifiedAt,
            modifiedBy = setting.modifiedBy,
        )
    }

    @Transactional
    override fun saveTypeSetting(setting: NotificationTypeSetting) {
        typeNodeRepository.upsert(
            typeId = setting.typeId.value,
            enabled = setting.enabled,
            defaultsJson =
                objectMapper.writeValueAsString(setting.defaultByChannel.mapKeys { it.key.value }),
            modifiedAt = setting.modifiedAt,
            modifiedBy = setting.modifiedBy,
        )
    }

    private companion object {
        const val EMPTY_JSON = "{}"
    }
}
