package io.whozoss.agentos.plugins.http

import io.whozoss.agentos.plugins.http.web.WebFetchPluginHolder
import mu.KLogging
import org.pf4j.Plugin

/**
 * PF4J plugin lifecycle for the HTTP plugin.
 *
 * Hosts two integration types: `HTTP_API` (the operations of an OpenAPI 3.x described HTTP API as agent tools) and
 * `WEB_FETCH` (a tool that fetches a public web page). [start] creates the plugin-wide singletons held by
 * [HttpApiPluginHolder] and [WebFetchPluginHolder]; [stop] releases them.
 */
class HttpApiPlugin : Plugin() {
    override fun start() {
        logger.info { "HTTP plugin started" }
        HttpApiPluginHolder.start()
        WebFetchPluginHolder.start()
    }

    override fun stop() {
        logger.info { "HTTP plugin stopping" }
        HttpApiPluginHolder.shutdown()
        WebFetchPluginHolder.shutdown()
    }

    companion object : KLogging()
}
