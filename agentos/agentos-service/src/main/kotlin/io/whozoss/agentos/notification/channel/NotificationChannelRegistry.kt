package io.whozoss.agentos.notification.channel

import io.whozoss.agentos.notification.admin.NotificationChannelConfigurationSchema
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.channel.NotificationChannel
import jakarta.annotation.PostConstruct
import mu.KLogging
import org.pf4j.PluginManager
import org.springframework.stereotype.Component

/**
 * Every notification channel: the ones the service registers as Spring beans and the PF4J extensions, merged at
 * startup. A duplicate channel id fails the startup.
 *
 * A channel whose configuration schema uses more than [NotificationChannelConfigurationSchema] supports fails the
 * startup too. Whether a channel can deliver right now (enabled, configured, available) is decided by
 * [io.whozoss.agentos.notification.admin.NotificationInstancePolicy], which knows the settings of the instance.
 */
@Component
class NotificationChannelRegistry(
    private val springChannels: List<NotificationChannel> = emptyList(),
    private val pluginManager: PluginManager,
) {
    private val byId: Map<NotificationChannelId, NotificationChannel> by lazy { merge() }

    @PostConstruct
    fun initialize() {
        val channels = byId
        logger.info { "[NotificationChannels] registered: ${channels.keys.joinToString { it.value }}" }
    }

    fun all(): List<NotificationChannel> = byId.values.toList()

    fun find(id: NotificationChannelId): NotificationChannel? = byId[id]

    private fun merge(): Map<NotificationChannelId, NotificationChannel> {
        val channels = LinkedHashMap<NotificationChannelId, NotificationChannel>()
        (springChannels + pluginManager.getExtensions(NotificationChannel::class.java))
            .distinctBy { it::class.java.name to it.descriptor.id }
            .forEach { channel ->
                NotificationChannelConfigurationSchema.check(channel.descriptor)
                channels.put(channel.descriptor.id, channel)?.let { previous ->
                    error(
                        "Duplicate notification channel '${channel.descriptor.id.value}' registered by " +
                            "${previous::class.java.name} and ${channel::class.java.name}",
                    )
                }
            }
        return channels
    }

    companion object : KLogging()
}
