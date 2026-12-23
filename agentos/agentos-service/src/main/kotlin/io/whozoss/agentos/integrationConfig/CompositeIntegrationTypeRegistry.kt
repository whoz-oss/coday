package io.whozoss.agentos.integrationConfig

import io.whozoss.agentos.sdk.api.integrationConfig.IntegrationTypeDescriptor
import io.whozoss.agentos.sdk.tool.ToolPlugin
import mu.KLogging
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

/**
 * Primary implementation of [IntegrationTypeRegistry].
 *
 * Descriptors are contributed at runtime via [registerFromPlugin] as each [ToolPlugin] is
 * loaded by [io.whozoss.agentos.tool.ToolRegistryService].
 *
 * Thread-safety: [ConcurrentHashMap] is used so that plugin registration (which happens
 * during @PostConstruct) is safe even if a read arrives concurrently.
 */
@Component
class CompositeIntegrationTypeRegistry(
    private val integrationsProperties: IntegrationsProperties = IntegrationsProperties(),
) : IntegrationTypeRegistry {

    /** Descriptors contributed by loaded plugins, keyed by integrationType. */
    private val pluginDescriptors = ConcurrentHashMap<String, IntegrationTypeDescriptor>()

    override fun listTypes(): List<IntegrationTypeDescriptor> =
        pluginDescriptors.values.sortedBy { it.type }

    override fun findByType(type: String): IntegrationTypeDescriptor? =
        pluginDescriptors[type]

    override fun registerFromPlugin(plugin: ToolPlugin) {
        val schema = plugin.configSchema ?: run {
            logger.debug { "Plugin '${plugin.integrationType}' has no configSchema -- skipping descriptor registration" }
            return
        }
        val descriptor = IntegrationTypeDescriptor(
            type = plugin.integrationType,
            displayName = plugin.integrationType
                .lowercase()
                .replaceFirstChar { it.uppercase() }
                .replace('_', ' '),
            description = "Configuration for the ${plugin.integrationType} integration.",
            configSchema = schema,
            environmentCapability = (plugin as? io.whozoss.agentos.sdk.tool.EnvironmentConsumer)?.requiredCapability?.name,
            // Derived from the single source of truth rather than restated here, so adding a type to
            // autoGrantableTypes surfaces its toggle in the UI with no further change.
            autoGrantable = integrationsProperties.isAutoGrantable(plugin.integrationType),
        )
        val previous = pluginDescriptors.put(plugin.integrationType, descriptor)
        // A PF4J plugin overriding the Spring bean of the same type is the designed order (see ToolRegistryService):
        // not a warning, and one line per type and per startup is detail.
        if (previous != null) {
            logger.debug { "Integration type '${plugin.integrationType}': descriptor replaced by a later plugin" }
        } else {
            logger.debug { "Registered integration type descriptor from plugin: '${plugin.integrationType}'" }
        }
    }

    override fun registerBuiltIn(descriptor: IntegrationTypeDescriptor) {
        pluginDescriptors[descriptor.type] = descriptor
        logger.debug { "Registered built-in integration type descriptor: '${descriptor.type}'" }
    }

    companion object : KLogging()
}
