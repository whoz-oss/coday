package io.whozoss.agentos.integrationConfig

import io.whozoss.agentos.sdk.api.integrationConfig.EnvironmentCapability
import jakarta.annotation.PostConstruct
import org.pf4j.PluginManager
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode

@Component
class EnvironmentCapabilities(private val manager: PluginManager, private val registry: IntegrationTypeRegistry) {
    private var provider: EnvironmentCapability? = null

    @PostConstruct
    fun initialize() {
        try {
            discover()
        } catch (e: Exception) {
            disabled(e)
        } catch (e: LinkageError) {
            disabled(e)
        }
    }

    private fun disabled(error: Throwable) {
        provider = null
        org.slf4j.LoggerFactory.getLogger(javaClass).warn("Environment capability unavailable ({})", error.javaClass.simpleName)
    }

    private fun discover() {
        val extensions = manager.getExtensions(EnvironmentCapability::class.java)
        check(extensions.size <= 1) { "Ambiguous environment capability" }
        val extension = extensions.singleOrNull() ?: return
        val descriptor = extension.descriptor
        require(descriptor.type == EnvironmentCapability.TYPE && !descriptor.builtIn && !descriptor.autoGrantable)
        registry.registerBuiltIn(descriptor)
        provider = extension
    }

    fun allowsDirectUnbind(type: String): Boolean = registry.findByType(type)?.environmentCapability == "HTTP"

    fun operation(type: String): io.whozoss.agentos.sdk.tool.EnvironmentOperation {
        val name = requireNotNull(registry.findByType(type)?.environmentCapability) { "Integration does not support environments" }
        return io.whozoss.agentos.sdk.tool.EnvironmentOperation.valueOf(name)
    }

    fun resolve(parameters: JsonNode): String =
        requireNotNull(provider) { "Environment plugin not installed" }.resolveProfile(parameters)
}
