package io.whozoss.agentos.plugins.http.web

import io.whozoss.agentos.plugins.http.openapi.ToolNaming
import io.whozoss.agentos.sdk.logging.errorSafe
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolPlugin
import mu.KLogging
import org.pf4j.Extension
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * Tool provider of the `WEB_FETCH` integration type: one `fetch` tool per integration config, named
 * `<CONFIG>__fetch` (`FETCH__fetch` for the shipped `FETCH` integration, the name of the tool of the server it replaces).
 *
 * The tool needs no credential: a fetch is anonymous and never carries one. A config that cannot be read exposes no
 * tool; the reason is logged without the config and is given to the namespace description.
 */
@Extension
class WebFetchToolProvider @JvmOverloads constructor(
    private val services: () -> WebFetchServices = { WebFetchPluginHolder.services },
) : ToolPlugin {

    override val integrationType: String = INTEGRATION_TYPE

    override val configSchema: JsonNode = WebFetchConfigSchema.schema

    override fun provideTools(config: JsonNode?, configName: String?, context: ToolContext?): List<StandardTool<*>> {
        if (configName == null) {
            logger.error { "$INTEGRATION_TYPE integration without a name: no tools exposed" }
            return emptyList()
        }
        val services = startedServices() ?: return emptyList()
        val namespaceId = context?.namespaceId
        ToolNaming.configNameProblem(configName)?.let { problem ->
            return failed(services, namespaceId, configName, reason = problem)
        }
        val parsed = try {
            WebFetchConfigParser.parse(config)
        } catch (e: IllegalArgumentException) {
            return failed(services, namespaceId, configName, reason = e.message ?: "invalid config", cause = e)
        }
        services.failures.clear(namespaceId, configName)
        val fetcher = WebFetcher(
            client = services.client,
            policy = services.policy,
            config = parsed,
            integrationDomains = DomainAllowlist.of(parsed.allowedDomains),
            platformDomains = services.platform.allowedDomains,
        )
        logger.debug { "$INTEGRATION_TYPE integration '$configName': providing the fetch tool" }
        return listOf(WebFetchTool(configName = configName, fetcher = fetcher, maxRedirects = parsed.maxRedirects))
    }

    /** Only the failure of a config is described: a working integration adds nothing the tool description does not say. */
    override suspend fun describeNamespace(config: JsonNode?, configName: String?, context: ToolContext?): String? {
        if (configName == null) return null
        val services = startedServices() ?: return null
        val failure = services.failures.get(context?.namespaceId, configName) ?: return null
        return "Integration $configName ($INTEGRATION_TYPE): not available ($failure): no tools exposed".take(MAX_DESCRIPTION_LENGTH)
    }

    private fun failed(
        services: WebFetchServices,
        namespaceId: UUID?,
        configName: String,
        reason: String,
        cause: Exception? = null,
    ): List<StandardTool<*>> {
        // The reason names a config key or a bound, never a value of the config: it is safe for the namespace description.
        logger.errorSafe(cause, detail = { reason }) { "$INTEGRATION_TYPE integration '$configName': invalid config: no tools exposed" }
        services.failures.record(namespaceId, configName = configName, message = reason)
        return emptyList()
    }

    /** The plugin services, or null (logged) when the plugin is not started: nothing escapes to the service. */
    private fun startedServices(): WebFetchServices? =
        try {
            services()
        } catch (e: IllegalStateException) {
            logger.errorSafe(e) { "$INTEGRATION_TYPE plugin is not started: no tools exposed" }
            null
        }

    companion object : KLogging() {
        const val INTEGRATION_TYPE = "WEB_FETCH"
        private const val MAX_DESCRIPTION_LENGTH = 300
    }
}
