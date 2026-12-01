package io.whozoss.agentos.notification.channel

import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.channel.NotificationChannel
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailabilityStatus
import jakarta.annotation.PostConstruct
import mu.KLogging
import org.pf4j.PluginManager
import org.springframework.stereotype.Component

/**
 * Every notification channel: the ones the service registers as Spring beans and the PF4J extensions, merged at
 * startup. A duplicate channel id fails the startup.
 *
 * A channel that is not available is invisible: it is not offered to users and never attempted. Runtime configuration
 * belongs to the administration lot, so availability is asked without one.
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

    /** The channels that can deliver right now. A channel whose availability check fails counts as unavailable. */
    fun available(): List<NotificationChannel> =
        byId.values.filter { channel ->
            runCatching { channel.availability(null).status == NotificationChannelAvailabilityStatus.AVAILABLE }
                .getOrElse {
                    logger.warn { "[NotificationChannels] availability check failed for ${channel::class.java.name}" }
                    false
                }
        }

    private fun merge(): Map<NotificationChannelId, NotificationChannel> {
        val channels = LinkedHashMap<NotificationChannelId, NotificationChannel>()
        (springChannels + pluginManager.getExtensions(NotificationChannel::class.java))
            .distinctBy { it::class.java.name to it.descriptor.id }
            .forEach { channel ->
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
