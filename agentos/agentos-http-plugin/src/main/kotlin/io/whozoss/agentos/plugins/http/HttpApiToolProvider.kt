package io.whozoss.agentos.plugins.http

import tools.jackson.databind.JsonNode
import io.whozoss.agentos.plugins.http.auth.AuthHeaderSpec
import io.whozoss.agentos.plugins.http.auth.RunAuth
import io.whozoss.agentos.plugins.http.cache.Catalogue
import io.whozoss.agentos.plugins.http.cache.CatalogueOutcome
import io.whozoss.agentos.plugins.http.config.HttpApiConfigParser
import io.whozoss.agentos.plugins.http.openapi.ToolNaming
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolPlugin
import mu.KLogging
import org.pf4j.Extension
import java.util.UUID

/**
 * Tool provider for the `HTTP_API` integration type: one [HttpApiTool] per curated operation of the
 * OpenAPI document named by the config.
 *
 * [provideTools] parses the config, obtains the catalogue from the plugin-wide cache (fetching and curating
 * the document only when needed) and builds the tools. It never resolves the credential of the bound Auth
 * Setting: the first call of one of the tools does ([RunAuth]), since for an OAuth Auth Setting that may ask
 * the user to authorize, which a run that never calls them must not do. Every failure is logged, recorded
 * in the [LastFailureRegistry] (scoped to the namespace of the run) for [describeNamespace] and answered with
 * an empty list: nothing escapes, not even a plugin that is not started.
 *
 * [describeNamespace] is called for every config of a namespace with a context that carries no credential
 * provider: it answers from the cache and the registry only, without network access.
 */
@Extension
class HttpApiToolProvider @JvmOverloads constructor(
    private val services: () -> HttpApiPluginServices = { HttpApiPluginHolder.services },
) : ToolPlugin {

    override val integrationType: String = INTEGRATION_TYPE

    override val configSchema: JsonNode = HttpApiConfigSchema.schema

    override fun provideTools(config: JsonNode?, configName: String?, context: ToolContext?): List<StandardTool<*>> {
        if (config == null || config.isNull) {
            logger.warn { "$INTEGRATION_TYPE integration '$configName': no config provided, no tools exposed" }
            return emptyList()
        }
        if (configName == null) {
            logger.error { "$INTEGRATION_TYPE integration without a name: no tools exposed" }
            return emptyList()
        }
        val services = startedServices() ?: return emptyList()
        val namespaceId = context?.namespaceId
        return try {
            tools(services, config, configName, context)
        } catch (e: Exception) {
            failed(
                services,
                namespaceId,
                configName = configName,
                reason = UNEXPECTED_ERROR,
                logReason = "$UNEXPECTED_ERROR (${e::class.simpleName})",
                cause = e,
            )
        }
    }

    private fun tools(
        services: HttpApiPluginServices,
        config: JsonNode,
        configName: String,
        context: ToolContext?,
    ): List<StandardTool<*>> {
        val namespaceId = context?.namespaceId
        ToolNaming.configNameProblem(configName)?.let { problem ->
            // fixed text written by us, it never quotes the config
            return failed(services, namespaceId, configName = configName, reason = problem, logReason = problem)
        }
        val parsed = try {
            HttpApiConfigParser.parse(config, services.urlPolicy)
        } catch (e: IllegalArgumentException) {
            // The parser messages quote config values (header names, operation ids, hosts): the reason is recorded for
            // the namespace description, the log gets the class name and the message goes to DEBUG.
            logger.debug { "$INTEGRATION_TYPE integration '$configName': invalid config — ${e.message}" }
            return failed(
                services,
                namespaceId,
                configName = configName,
                reason = e.message ?: "invalid config",
                logReason = "invalid config (${e::class.simpleName})",
            )
        }
        val catalogue = when (val outcome = services.catalogueCache.getOrLoad(configName, parsed)) {
            is CatalogueOutcome.Failed -> {
                // The reason can carry the words of the document server or of the document itself: DEBUG only.
                logger.debug { "$INTEGRATION_TYPE integration '$configName': document not available — ${outcome.reason}" }
                return failed(
                    services,
                    namespaceId,
                    configName = configName,
                    reason = outcome.reason,
                    logReason = "the OpenAPI document is not available (${outcome.kind})",
                )
            }
            is CatalogueOutcome.Ready -> {
                val reason = outcome.staleReason
                if (reason == null) {
                    services.failures.clear(namespaceId, configName)
                } else {
                    // The reason can quote the document server or the document: above DEBUG the integration only. It is
                    // recorded below for the namespace description.
                    logger.warn { "$INTEGRATION_TYPE integration '$configName': document refresh failed, serving the previous catalogue" }
                    logger.debug { "$INTEGRATION_TYPE integration '$configName': $reason, serving the previous catalogue" }
                    services.failures.record(namespaceId, configName = configName, message = reason)
                }
                outcome.catalogue
            }
        }
        val provider = context?.credentialProvider
        if (provider == null && catalogue.apiKeyPlacementInEffect) {
            logger.warn {
                "$INTEGRATION_TYPE integration '$configName': an API key placement is in effect (config or document " +
                    "security scheme) but no credential provider is bound to this run (no Auth Setting, or no user " +
                    "identity): calls are sent unauthenticated"
            }
        }
        val authConfig = catalogue.auth
        val auth = RunAuth(configName) {
            AuthHeaderSpec.from(provider?.invoke(), authConfig, providerBound = provider != null)
        }
        val runtime = HttpApiRuntime(
            configName = configName,
            baseUrl = catalogue.baseUrl,
            auth = auth,
            defaultHeaders = parsed.defaultHeaders,
            timeoutSeconds = parsed.timeoutSeconds,
            semaphore = services.limiters.limiterFor(namespaceId, configName, parsed.maxConcurrentCalls),
            urlPolicy = services.urlPolicy,
            client = services.client,
        )
        // DEBUG: one line per integration and per agent run (the total is logged by AgentServiceImpl).
        logger.debug {
            "$INTEGRATION_TYPE integration '$configName': providing ${catalogue.operations.size} tool(s), " +
                "auth=${if (provider == null) "none" else "resolved by the first call"}"
        }
        return catalogue.operations.map { HttpApiTool(it, runtime) }
    }

    /**
     * Logs the failure, records [reason] for the namespace and exposes nothing.
     *
     * [reason] is recorded for the namespace description, which the agent and the user read: it may quote the config.
     * [logReason] is what the log says above DEBUG: metadata only, never a config value, a document word or an
     * exception message, and stated at every call site. The throwable of [cause], if any, goes to DEBUG.
     */
    private fun failed(
        services: HttpApiPluginServices,
        namespaceId: UUID?,
        configName: String,
        reason: String,
        logReason: String,
        cause: Exception? = null,
    ): List<StandardTool<*>> {
        logger.error { "$INTEGRATION_TYPE integration '$configName': $logReason: no tools exposed" }
        if (cause != null) logger.debug(cause) { "$INTEGRATION_TYPE integration '$configName': $reason: ${cause.message}" }
        services.failures.record(namespaceId, configName = configName, message = reason)
        return emptyList()
    }

    override suspend fun describeNamespace(config: JsonNode?, configName: String?, context: ToolContext?): String? {
        if (config == null || config.isNull || configName == null) return null
        val services = startedServices() ?: return null
        val cached = try {
            services.catalogueCache.peek(HttpApiConfigParser.parse(config, services.urlPolicy))
        } catch (e: IllegalArgumentException) {
            null
        }
        val failure = services.failures.get(context?.namespaceId, configName)
        val line = when {
            cached != null -> describe(configName, cached, failure)
            failure != null -> "Integration $configName ($INTEGRATION_TYPE): not available ($failure): no tools exposed"
            else -> null
        }
        return line?.take(MAX_DESCRIPTION_LENGTH)
    }

    /** The plugin services, or null (logged) when the plugin is not started: nothing escapes to the service. */
    private fun startedServices(): HttpApiPluginServices? =
        try {
            services()
        } catch (e: IllegalStateException) {
            logger.error { "$INTEGRATION_TYPE plugin is not started: no tools exposed (${e::class.simpleName})" }
            logger.debug(e) { "$INTEGRATION_TYPE plugin is not started" }
            null
        }

    private fun describe(configName: String, catalogue: Catalogue, refreshFailure: String?): String {
        val document = listOfNotNull(catalogue.title, catalogue.version)
            .joinToString(" ")
            .ifEmpty { "OpenAPI document" }
        val mode = (if (catalogue.readOnly) "read-only" else "read/write") +
            (if (catalogue.apiKeyPlacementInEffect) ", api key" else "")
        val count = catalogue.operations.size
        val stale = refreshFailure?.let { " (document refresh failing: $it)" }.orEmpty()
        return "Integration $configName ($INTEGRATION_TYPE): $document — $count operations exposed ($mode)$stale"
    }

    companion object : KLogging() {
        const val INTEGRATION_TYPE = "HTTP_API"
        private const val MAX_DESCRIPTION_LENGTH = 300
        private const val UNEXPECTED_ERROR = "unexpected error while preparing the tools, see the service logs"
    }
}
