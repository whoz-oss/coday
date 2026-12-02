package io.whozoss.agentos.notification.admin

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.notification.NOTIFICATION_NEO4J_CONDITION
import io.whozoss.agentos.notification.NotificationPreferenceResolver
import io.whozoss.agentos.notification.catalog.NotificationCatalogRegistry
import io.whozoss.agentos.notification.channel.NotificationChannelRegistry
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import io.whozoss.agentos.user.User
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Instant

/**
 * What a super-admin sees and changes of the notifications of the instance: channels (on or off, configuration) and
 * types (on or off, defaults per channel).
 *
 * Secrets never leave this class: the configuration is read through [NotificationChannelConfigurationSchema], which
 * keeps only `{field, configured}` for the fields marked `writeOnly`. Every change is audited by name: who, which
 * channel or type, what changed, never a value.
 */
@Service
@ConditionalOnExpression(NOTIFICATION_NEO4J_CONDITION)
class NotificationAdminService(
    private val catalog: NotificationCatalogRegistry,
    private val channelRegistry: NotificationChannelRegistry,
    private val instancePolicy: NotificationInstancePolicy,
    private val settings: NotificationSettingRepository,
    private val resolver: NotificationPreferenceResolver,
    private val clock: Clock,
) {
    fun configuration(): NotificationAdminConfigurationDto {
        val policy = instancePolicy.snapshot()
        val channels =
            channelRegistry.all().map { channel ->
                val descriptor = channel.descriptor
                val schema = descriptor.configurationSchema
                val stored = policy.channelSetting(descriptor.id)?.configuration ?: mapper.createObjectNode()
                val status = policy.channelStatus(descriptor.id)
                NotificationAdminChannelDto(
                    id = descriptor.id.value,
                    title = descriptor.title,
                    description = descriptor.description,
                    enabled = policy.channelSetting(descriptor.id)?.enabled ?: true,
                    status = status.status.name,
                    reasonCode = status.reasonCode,
                    configurationSchema = schema,
                    values = NotificationChannelConfigurationSchema.publicValues(schema, stored),
                    secrets =
                        NotificationChannelConfigurationSchema
                            .secretStates(schema, stored)
                            .map { NotificationAdminSecretStateDto(it.field, it.configured) },
                )
            }
        val categories =
            catalog.categories().map { category ->
                NotificationAdminCategoryDto(
                    id = category.id.value,
                    title = category.title,
                    description = category.description,
                    subgroup = category.subgroup,
                    types =
                        catalog.types().filter { it.categoryId == category.id }.map { type ->
                            NotificationAdminTypeDto(
                                id = type.id.value,
                                title = type.title,
                                description = type.description,
                                enabled = policy.isTypeEnabled(type.id),
                                channels =
                                    type.allowedChannels.sortedBy { it.value }.map { channelId ->
                                        val instanceDefault = policy.instanceDefault(type.id, channelId)
                                        NotificationAdminTypeChannelDto(
                                            channelId = channelId.value,
                                            registered = channelRegistry.find(channelId) != null,
                                            available = policy.isChannelAvailable(channelId),
                                            catalogDefault = resolver.defaultEnabled(category, channelId),
                                            instanceDefault = instanceDefault,
                                            effectiveDefault =
                                                resolver.defaultEnabled(
                                                    category,
                                                    channelId,
                                                    instanceDefault,
                                                ),
                                        )
                                    },
                            )
                        },
                )
            }
        return NotificationAdminConfigurationDto(channels, categories)
    }

    /**
     * @throws ResourceNotFoundException on an unknown channel.
     * @throws NotificationConfigurationInvalidException when the configuration is refused; nothing is written then.
     */
    fun updateChannel(
        actor: User,
        channelId: String,
        request: NotificationChannelUpdateRequest,
    ): NotificationAdminConfigurationDto {
        val id = NotificationChannelId(channelId)
        val channel =
            channelRegistry.find(id) ?: throw ResourceNotFoundException("Unknown notification channel '$channelId'")
        val schema = channel.descriptor.configurationSchema
        val secrets = NotificationChannelConfigurationSchema.secretFields(schema)
        val current = instancePolicy.snapshot().channelSetting(id)
        val stored = current?.configuration ?: mapper.createObjectNode()

        val submitted =
            request.configuration?.takeUnless { it.isNull }?.also { node ->
                if (schema == null) {
                    throw NotificationConfigurationInvalidException("This channel has nothing to configure")
                }
                if (node !is ObjectNode) {
                    throw NotificationConfigurationInvalidException("The configuration must be an object")
                }
            } as ObjectNode?

        val errors = mutableListOf<NotificationFieldError>()
        request.clearSecrets.filter { it !in secrets }.distinct().forEach {
            errors +=
                NotificationFieldError(
                    it,
                    NotificationChannelConfigurationSchema.NOT_A_SECRET,
                    "This field is not a secret",
                )
        }
        val merged = merge(stored, submitted, secrets)
        request.clearSecrets.filter { it in secrets }.forEach { merged.remove(it) }
        if (submitted != null && schema != null) {
            // What the administrator sent, secrets included: a value of the wrong type is refused, not ignored.
            errors += NotificationChannelConfigurationSchema.validate(schema, submitted)
        }
        if (errors.isNotEmpty()) {
            throw NotificationConfigurationInvalidException("The configuration is invalid", errors)
        }

        val updated =
            NotificationChannelSetting(
                channelId = id,
                enabled = request.enabled ?: current?.enabled ?: true,
                configuration = merged,
                modifiedAt = Instant.now(clock),
                modifiedBy = actor.externalId,
            )
        settings.saveChannelSetting(updated)

        val changed = changedFields(stored, merged, secrets)
        val cleared = request.clearSecrets.filter { it in secrets && stored.has(it) }
        logger.info {
            "[NotificationAdmin] ${actor.externalId} updated channel '${id.value}': " +
                "enabled ${current?.enabled ?: true}->${updated.enabled}; " +
                "fields changed: [${changed.joinToString()}]; secrets cleared: [${cleared.joinToString()}]"
        }
        return configuration()
    }

    /**
     * @throws ResourceNotFoundException on an unknown type.
     * @throws BadRequestException on a default for a channel the type does not allow or that is not registered.
     */
    fun updateType(
        actor: User,
        typeId: String,
        request: NotificationTypeUpdateRequest,
    ): NotificationAdminConfigurationDto {
        val id = NotificationTypeId(typeId)
        val type = catalog.type(id) ?: throw ResourceNotFoundException("Unknown notification type '$typeId'")
        request.defaults.forEach { change ->
            val channelId = NotificationChannelId(change.channelId)
            if (channelId !in type.allowedChannels || channelRegistry.find(channelId) == null) {
                throw BadRequestException("Channel '${change.channelId}' is not available for '$typeId'")
            }
        }
        val current = instancePolicy.snapshot().typeSetting(id)
        val defaults = LinkedHashMap(current?.defaultByChannel.orEmpty())
        request.defaults.forEach { change ->
            val channelId = NotificationChannelId(change.channelId)
            when (val value = change.enabled) {
                null -> defaults.remove(channelId)
                else -> defaults[channelId] = value
            }
        }
        val updated =
            NotificationTypeSetting(
                typeId = id,
                enabled = request.enabled ?: current?.enabled ?: true,
                defaultByChannel = defaults,
                modifiedAt = Instant.now(clock),
                modifiedBy = actor.externalId,
            )
        settings.saveTypeSetting(updated)

        val defaultsLog = request.defaults.joinToString { "${it.channelId}=${it.enabled ?: "inherit"}" }
        logger.info {
            "[NotificationAdmin] ${actor.externalId} updated type '${id.value}': " +
                "enabled ${current?.enabled ?: true}->${updated.enabled}; defaults: [$defaultsLog]"
        }
        return configuration()
    }

    /**
     * The configuration after a change. With [submitted], the non-secret fields are exactly the submitted ones and a
     * secret is replaced only by a non-empty string; without it, the stored configuration is kept.
     */
    private fun merge(
        stored: ObjectNode,
        submitted: ObjectNode?,
        secrets: Set<String>,
    ): ObjectNode {
        val merged = mapper.createObjectNode()
        when (submitted) {
            null -> {
                merged.setAll(stored)
            }

            else -> {
                submitted
                    .properties()
                    .forEach { (name, value) -> if (name !in secrets) merged.set(name, value) }
                secrets.forEach { name ->
                    val sent = submitted.get(name)
                    val replacement = sent?.takeIf { it.isString && it.asString().isNotEmpty() }
                    (replacement ?: stored.get(name))?.let { merged.set(name, it) }
                }
            }
        }
        return merged
    }

    /** Names of the fields whose value differs, a secret being flagged: never a value. */
    private fun changedFields(
        before: ObjectNode,
        after: ObjectNode,
        secrets: Set<String>,
    ): List<String> =
        (before.propertyNames().asSequence() + after.propertyNames().asSequence())
            .distinct()
            .filter { before.get(it) != after.get(it) }
            .sorted()
            .map { if (it in secrets) "$it (secret)" else it }
            .toList()

    private val mapper = ObjectMapper()

    companion object : KLogging()
}
