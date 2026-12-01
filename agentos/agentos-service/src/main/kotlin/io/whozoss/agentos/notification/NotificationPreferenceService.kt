package io.whozoss.agentos.notification

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.notification.admin.NotificationInstancePolicy
import io.whozoss.agentos.notification.catalog.NotificationCatalogRegistry
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import io.whozoss.agentos.sdk.notification.catalog.NotificationCategoryDescriptor
import io.whozoss.agentos.sdk.notification.catalog.NotificationDefaultPolicy
import io.whozoss.agentos.user.User
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant

/**
 * The catalog as one user sees it, and the changes of their choices.
 *
 * The catalog is built from code and plugins only; the user's explicit choices are laid over it. Reading it never
 * writes, and a choice equal to the default is never stored: sending `enabled = null` deletes the row.
 *
 * What an administrator turned off is not shown and cannot be chosen: a disabled type, and a channel that is disabled,
 * not configured or failing. The choices already stored for them are kept and apply again when it is turned back on.
 */
@Service
@ConditionalOnExpression(NOTIFICATION_NEO4J_CONDITION)
class NotificationPreferenceService(
    private val catalog: NotificationCatalogRegistry,
    private val instancePolicy: NotificationInstancePolicy,
    private val resolver: NotificationPreferenceResolver,
    private val repository: NotificationPreferenceRepository,
    private val clock: Clock,
) {
    fun catalog(user: User): NotificationCatalogDto {
        val policy = instancePolicy.snapshot()
        val available = policy.availableChannels().associateBy { it.descriptor.id }
        val overrides = repository.findByUser(user.id).associate { (it.typeId to it.channelId) to it.enabled }

        val categories =
            catalog.categories().mapNotNull { category ->
                val types =
                    catalog
                        .types()
                        .filter {
                            it.categoryId == category.id && policy.isTypeEnabled(it.id) && resolver.isVisible(it, user)
                        }
                        .mapNotNull { type ->
                            val channels =
                                type.allowedChannels
                                    .filter { it in available }
                                    .sortedBy { it.value }
                                    .map { channelId ->
                                        val override = overrides[type.id to channelId]
                                        val instanceDefault = policy.instanceDefault(type.id, channelId)
                                        NotificationTypeChannelDto(
                                            channelId = channelId.value,
                                            enabled = resolver.effective(category, channelId, override, instanceDefault),
                                            defaultEnabled = resolver.defaultEnabled(category, channelId, instanceDefault),
                                            overridden = override != null,
                                        )
                                    }
                            channels.takeIf { it.isNotEmpty() }?.let {
                                NotificationTypeDto(type.id.value, type.title, type.description, it)
                            }
                        }
                types.takeIf { it.isNotEmpty() }?.let {
                    NotificationCategoryDto(
                        id = category.id.value,
                        title = category.title,
                        description = category.description,
                        subgroup = category.subgroup,
                        policy = policyOf(category, types.flatMap { t -> t.channels.map { it.channelId } }.toSet()),
                        types = it,
                    )
                }
            }

        // Only the channels some visible type actually offers: a column with no cell would be noise.
        val offered = categories.flatMap { c -> c.types.flatMap { t -> t.channels.map { it.channelId } } }.toSet()
        val channels =
            available.values
                .filter { it.descriptor.id.value in offered }
                .map { NotificationChannelDto(it.descriptor.id.value, it.descriptor.title, it.descriptor.description) }
        return NotificationCatalogDto(channels, categories)
    }

    fun overrides(user: User): List<NotificationPreferenceDto> =
        repository.findByUser(user.id).map { NotificationPreferenceDto(it.typeId.value, it.channelId.value, it.enabled) }

    /**
     * Validates every change first, so that a bad pair leaves nothing written, then applies them. Returns the catalog
     * as it is after the update.
     *
     * @throws BadRequestException on a type that is unknown or turned off by an administrator, or a channel the type
     * does not allow or that is not available.
     */
    fun update(
        user: User,
        changes: List<NotificationPreferenceChangeDto>,
    ): NotificationCatalogDto {
        val policy = instancePolicy.snapshot()
        val validated =
            changes.map { change ->
                val type =
                    catalog.type(NotificationTypeId(change.typeId))
                        ?: throw BadRequestException("Unknown notification type '${change.typeId}'")
                val channelId = NotificationChannelId(change.channelId)
                if (channelId !in type.allowedChannels ||
                    !policy.isChannelAvailable(channelId) ||
                    !policy.isTypeEnabled(type.id)
                ) {
                    throw BadRequestException("Channel '${change.channelId}' is not available for '${change.typeId}'")
                }
                Triple(type.id, channelId, change.enabled)
            }
        val now = Instant.now(clock)
        validated.forEach { (typeId, channelId, enabled) ->
            when (enabled) {
                null -> repository.delete(user.id, typeId.value, channelId.value)
                else -> repository.upsert(NotificationPreference(user.id, typeId, channelId, enabled), now)
            }
        }
        return catalog(user)
    }

    private fun policyOf(
        category: NotificationCategoryDescriptor,
        usedChannels: Set<String>,
    ): String {
        val policies =
            usedChannels
                .map { category.defaultPolicyByChannel[NotificationChannelId(it)] ?: NotificationDefaultPolicy.OPT_IN }
                .toSet()
        return when (policies) {
            setOf(NotificationDefaultPolicy.OPT_OUT) -> "OPT_OUT"
            setOf(NotificationDefaultPolicy.OPT_IN) -> "OPT_IN"
            else -> "MIXED"
        }
    }
}
