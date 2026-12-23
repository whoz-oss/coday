package io.whozoss.agentos.tool

import io.whozoss.agentos.configAgent.ConfigAgentIntegration
import io.whozoss.agentos.exchange.ExchangeIntegrationTypes
import io.whozoss.agentos.exchange.ExchangeToolsConfigProperties
import io.whozoss.agentos.integrationConfig.IntegrationTypeRegistry
import io.whozoss.agentos.logging.errorSafe
import io.whozoss.agentos.sdk.tool.ToolPlugin
import jakarta.annotation.PostConstruct
import mu.KLogging
import org.pf4j.PluginManager
import org.springframework.stereotype.Service
import java.util.concurrent.ConcurrentHashMap

/**
 * Central registry for tool plugin discovery and registration.
 *
 * At startup ([initialize]):
 * 1. Discovers all [ToolPlugin] extensions via PF4J.
 * 2. Registers an [IntegrationTypeDescriptor][io.whozoss.agentos.integrationConfig.IntegrationTypeDescriptor]
 *    for each plugin that declares a non-null [ToolPlugin.configSchema].
 * 3. Indexes all plugins by [ToolPlugin.integrationType] for fast lookup at resolution time.
 *
 * Tool resolution (namespace-scoped and user-scoped) is handled by [ToolResolverService].
 */
@Service
class ToolRegistryService(
    private val pluginManager: PluginManager,
    private val integrationTypeRegistry: IntegrationTypeRegistry,
    private val exchangeToolsConfigProperties: ExchangeToolsConfigProperties,
    /**
     * Spring-managed [ToolPlugin] beans (internal integrations such as REDIRECT).
     * Registered alongside PF4J-loaded plugins; Spring injects all implementations
     * automatically via the list constructor parameter.
     */
    private val springToolPlugins: List<ToolPlugin> = emptyList(),
) {
    private val pluginsByType = ConcurrentHashMap<String, ToolPlugin>()

    fun findPlugin(integrationType: String): ToolPlugin? = pluginsByType[integrationType]

    fun findConfigLessPlugins(): List<ToolPlugin> = pluginsByType.values.filter { it.configSchema == null }

    @PostConstruct
    fun initialize() {
        logger.info { "Initializing Tool Registry" }
        loadPlugins()
        registerBuiltInExchangeTypes()
        // Built into the service, so always available; granted by io.whozoss.agentos.configAgent.ConfigToolGrantService.
        integrationTypeRegistry.registerBuiltIn(ConfigAgentIntegration.descriptor())
        logger.info { "Tool Registry initialized with ${pluginsByType.size} plugin(s): ${pluginsByType.keys.sorted().joinToString()}" }
    }

    /**
     * Surface the built-in file-exchange integration types in the catalogue — but only when the
     * file-plugin (FILE_ACCESS) is loaded, since the exchange tools are built on top of it.
     */
    private fun registerBuiltInExchangeTypes() {
        if (findPlugin(ExchangeIntegrationTypes.FILE_ACCESS) != null) {
            ExchangeIntegrationTypes
                .builtInDescriptors(
                    caseEnabledByDefault = exchangeToolsConfigProperties.caseEnabledByDefault,
                    namespaceEnabledByDefault = exchangeToolsConfigProperties.namespaceEnabledByDefault,
                    projectEnabledByDefault = exchangeToolsConfigProperties.projectEnabledByDefault,
                ).forEach(integrationTypeRegistry::registerBuiltIn)
        } else {
            logger.info { "File-plugin (FILE_ACCESS) not loaded — built-in exchange integration types not registered" }
        }
    }

    private fun loadPlugins() {
        val pf4jPlugins = pluginManager.getExtensions(ToolPlugin::class.java)
        logger.info { "Found ${pf4jPlugins.size} PF4J ToolPlugin extension(s) and ${springToolPlugins.size} Spring ToolPlugin bean(s)" }

        // Spring-managed internal plugins are registered first so PF4J plugins can
        // override them by type if needed (last-write-wins in pluginsByType).
        springToolPlugins.forEach { toolPlugin ->
            logger.debug { "Registering Spring plugin: ${toolPlugin::class.simpleName} (integrationType='${toolPlugin.integrationType}')" }
            try {
                integrationTypeRegistry.registerFromPlugin(toolPlugin)
                pluginsByType[toolPlugin.integrationType] = toolPlugin
            } catch (e: Exception) {
                // The only line about this failure: CompositeIntegrationTypeRegistry throws without logging. Our class
                // name and the exception class above DEBUG; the message (it can quote a schema value or a path) at DEBUG.
                logger.errorSafe(e) { "Error loading Spring plugin ${toolPlugin::class.simpleName}" }
            }
        }

        if (pf4jPlugins.isEmpty() && springToolPlugins.isEmpty()) {
            logger.warn { "No ToolPlugin extensions found." }
            return
        }

        pf4jPlugins.forEach { toolPlugin ->
            val pluginWrapper = pluginManager.whichPlugin(toolPlugin::class.java)
            val pluginId = pluginWrapper?.pluginId ?: run {
                logger.warn { "Could not determine plugin ID for ToolPlugin: ${toolPlugin::class.simpleName}" }
                "unknown"
            }

            logger.debug { "Registering PF4J plugin: $pluginId (integrationType='${toolPlugin.integrationType}')" }

            try {
                integrationTypeRegistry.registerFromPlugin(toolPlugin)
                pluginsByType[toolPlugin.integrationType] = toolPlugin

                if (toolPlugin.configSchema == null) {
                    logger.debug { "Plugin '$pluginId' requires no config — will be instantiated per agent run" }
                } else {
                    logger.debug { "Plugin '$pluginId' requires config — tools will be resolved per namespace" }
                }
            } catch (e: Exception) {
                // The plugin id and the extension class are ours to log; the message can quote a path of the plugin
                // directory (with the OS user name) or a schema value, so it stays at DEBUG.
                logger.errorSafe(e) { "Error loading PF4J plugin $pluginId (extension ${toolPlugin::class.simpleName})" }
            }
        }
    }

    companion object : KLogging()
}
