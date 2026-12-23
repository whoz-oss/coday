package io.whozoss.agentos.plugins.environment

import io.whozoss.agentos.sdk.api.integrationConfig.EnvironmentCapability
import io.whozoss.agentos.sdk.api.integrationConfig.IntegrationTypeDescriptor
import org.pf4j.Extension
import org.pf4j.Plugin
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper

class EnvironmentPlugin : Plugin()

@Extension
class EnvironmentProvider : EnvironmentCapability {
    private val profilePattern = Regex("[a-z][a-z0-9-]{0,40}")
    override val descriptor = IntegrationTypeDescriptor(
        type = EnvironmentCapability.TYPE,
        displayName = "Execution environment",
        description = "Namespace reference to a personal service. Grants no tools on its own.",
        configSchema = jacksonObjectMapper().readTree(
            """{"type":"object","additionalProperties":false,"required":["profile"],
               "properties":{"profile":{"type":"string","title":"Catalogue profile","pattern":"^[a-z][a-z0-9-]{0,40}$"},
               "capability":{"type":"string","title":"Access mode","enum":["HTTP","EXECUTION"],"default":"HTTP"}}}""",
        ),
    )

    override fun resolveProfile(parameters: JsonNode): String {
        val node = parameters.path("profile")
        require(parameters.isObject && parameters.propertyNames().all { it == "profile" || it == "capability" } &&
            (!parameters.has("capability") || parameters.path("capability").asString() in setOf("HTTP", "EXECUTION")) &&
            node.isString && profilePattern.matches(node.asString())) {
            "ENVIRONMENT requires a valid profile and optional HTTP or EXECUTION capability"
        }
        return node.asString()
    }
}
