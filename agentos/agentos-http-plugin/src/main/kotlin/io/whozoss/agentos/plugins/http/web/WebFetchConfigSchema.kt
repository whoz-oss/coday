package io.whozoss.agentos.plugins.http.web

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * JSON Schema of the `WEB_FETCH` integration config, rendered as a form by the admin UI. It declares exactly the keys of
 * [WebFetchConfig], with its defaults (a unit test keeps them in sync), and refuses any other key, as
 * [WebFetchConfigParser] does.
 */
object WebFetchConfigSchema {

    private val nodes = JsonNodeFactory.instance

    val schema: JsonNode = property(
        "object",
        title = "Web fetch integration",
        description = "A tool that fetches a public web page and returns it as markdown. Private and internal addresses " +
            "are never reachable, redirects are followed by hand with the same checks, and a platform setting can " +
            "restrict the reachable domains further.",
    ).apply {
        put("additionalProperties", false)
        putObject("properties").apply {
            set(
                "allowedDomains",
                property(
                    "array",
                    title = "Allowed domains",
                    description = "Exact hosts (docs.example.com) or subdomain wildcards (*.example.com, which does not " +
                        "include example.com itself). When not empty, only these hosts are reachable, redirect " +
                        "targets included. Empty allows any public host.",
                ).apply { putObject("items").put("type", "string") },
            )
            set(
                "maxRedirects",
                property("integer", title = "Maximum redirects", description = "Redirects followed, each one checked like the first URL.")
                    .put("default", WebFetchConfig.DEFAULT_MAX_REDIRECTS)
                    .put("minimum", 0)
                    .put("maximum", WebFetchConfig.MAX_REDIRECTS_UPPER_BOUND),
            )
            set(
                "maxResponseBytes",
                property(
                    "integer",
                    title = "Maximum response size (bytes)",
                    description = "Bytes of the response body that are read; the rest is not downloaded.",
                )
                    .put("default", WebFetchConfig.DEFAULT_MAX_RESPONSE_BYTES)
                    .put("minimum", WebFetchConfig.MIN_MAX_RESPONSE_BYTES)
                    .put("maximum", WebFetchConfig.MAX_RESPONSE_BYTES_UPPER_BOUND),
            )
            set(
                "timeoutSeconds",
                property("integer", title = "Fetch timeout (seconds)", description = "Budget of the whole fetch, redirects included.")
                    .put("default", WebFetchConfig.DEFAULT_TIMEOUT_SECONDS)
                    .put("minimum", 1)
                    .put("maximum", WebFetchConfig.TIMEOUT_UPPER_BOUND_SECONDS),
            )
            set(
                "connectTimeoutSeconds",
                property("integer", title = "Connect timeout (seconds)", description = "Budget of one connection.")
                    .put("default", WebFetchConfig.DEFAULT_CONNECT_TIMEOUT_SECONDS)
                    .put("minimum", 1)
                    .put("maximum", WebFetchConfig.STEP_TIMEOUT_UPPER_BOUND_SECONDS),
            )
            set(
                "readTimeoutSeconds",
                property("integer", title = "Read timeout (seconds)", description = "Longest wait for the server between two reads.")
                    .put("default", WebFetchConfig.DEFAULT_READ_TIMEOUT_SECONDS)
                    .put("minimum", 1)
                    .put("maximum", WebFetchConfig.STEP_TIMEOUT_UPPER_BOUND_SECONDS),
            )
        }
    }

    private fun property(type: String, title: String, description: String): ObjectNode =
        nodes.objectNode().put("type", type).put("title", title).put("description", description)
}
