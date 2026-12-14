package io.whozoss.agentos.notification.admin

import io.whozoss.agentos.notification.NOTIFICATION_NEO4J_CONDITION
import io.whozoss.agentos.notification.channel.NotificationChannelRegistry
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import io.whozoss.agentos.sdk.notification.channel.NotificationChannel
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailability
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailabilityStatus
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory

/**
 * What the instance allows: which channels can deliver, with which configuration, and which types are enabled.
 *
 * Every call to [snapshot] reads the settings again. There is deliberately no cache: a change of an administrator
 * applies to the next publication, on this instance and on any other one.
 */
@Service
@ConditionalOnExpression(NOTIFICATION_NEO4J_CONDITION)
class NotificationInstancePolicy(
    private val channelRegistry: NotificationChannelRegistry,
    private val settings: NotificationSettingRepository,
) {
    fun snapshot(): NotificationPolicySnapshot =
        NotificationPolicySnapshot(
            channelRegistry,
            settings.findChannelSettings().associateBy { it.channelId },
            settings.findTypeSettings().associateBy { it.typeId },
        )

    companion object : KLogging()
}

/**
 * The instance policy as read at one moment. Use it for the whole of one operation so that the answers agree with
 * each other.
 */
class NotificationPolicySnapshot(
    private val channelRegistry: NotificationChannelRegistry,
    private val channelSettings: Map<NotificationChannelId, NotificationChannelSetting>,
    private val typeSettings: Map<NotificationTypeId, NotificationTypeSetting>,
) {
    private val statuses = HashMap<NotificationChannelId, NotificationChannelAvailability>()

    /**
     * Why a channel can or cannot deliver. Never throws and never exposes configuration: a channel whose check fails
     * is [NotificationChannelAvailabilityStatus.INVALID_CONFIGURATION].
     */
    fun channelStatus(id: NotificationChannelId): NotificationChannelAvailability = statuses.getOrPut(id) { computeStatus(id) }

    fun isChannelAvailable(id: NotificationChannelId): Boolean = channelStatus(id).status == NotificationChannelAvailabilityStatus.AVAILABLE

    /** The channels that can deliver now, in registry order. */
    fun availableChannels(): List<NotificationChannel> = channelRegistry.all().filter { isChannelAvailable(it.descriptor.id) }

    /** The decrypted configuration, for the channel adapter only; null when none is stored. */
    fun configuration(id: NotificationChannelId): JsonNode? = channelSettings[id]?.configuration?.takeIf { it.size() > 0 }

    /** No setting means enabled. */
    fun isTypeEnabled(typeId: NotificationTypeId): Boolean = typeSettings[typeId]?.enabled ?: true

    /** The instance default set by an administrator for the pair, or null to keep the default of the catalog. */
    fun instanceDefault(
        typeId: NotificationTypeId,
        channelId: NotificationChannelId,
    ): Boolean? = typeSettings[typeId]?.defaultByChannel?.get(channelId)

    fun channelSetting(id: NotificationChannelId): NotificationChannelSetting? = channelSettings[id]

    fun typeSetting(typeId: NotificationTypeId): NotificationTypeSetting? = typeSettings[typeId]

    private fun computeStatus(id: NotificationChannelId): NotificationChannelAvailability {
        val channel = channelRegistry.find(id)
        val setting = channelSettings[id]
        val schema = channel?.descriptor?.configurationSchema
        return when {
            channel == null -> {
                NotificationChannelAvailability(NotificationChannelAvailabilityStatus.DISABLED, NOT_REGISTERED)
            }

            setting?.enabled == false -> {
                NotificationChannelAvailability(NotificationChannelAvailabilityStatus.DISABLED, DISABLED_BY_ADMIN)
            }

            schema != null &&
                NotificationChannelConfigurationSchema.missingRequired(
                    schema,
                    setting?.configuration ?: JsonNodeFactory.instance.objectNode(),
                ) -> {
                NotificationChannelAvailability(NotificationChannelAvailabilityStatus.NOT_CONFIGURED)
            }

            else -> {
                try {
                    channel.availability(configuration(id))
                } catch (e: Exception) {
                    // Only the class: the message may carry configuration.
                    NotificationInstancePolicy.logger.warn {
                        "[NotificationPolicy] availability check of '${id.value}' threw ${e::class.java.simpleName}"
                    }
                    NotificationChannelAvailability(
                        NotificationChannelAvailabilityStatus.INVALID_CONFIGURATION,
                        EXCEPTION,
                    )
                }
            }
        }
    }

    private companion object {
        const val NOT_REGISTERED = "NOT_REGISTERED"
        const val DISABLED_BY_ADMIN = "DISABLED_BY_ADMIN"
        const val EXCEPTION = "EXCEPTION"
    }
}
