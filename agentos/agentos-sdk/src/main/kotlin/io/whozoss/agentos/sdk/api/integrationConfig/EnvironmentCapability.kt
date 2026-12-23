package io.whozoss.agentos.sdk.api.integrationConfig

import org.pf4j.ExtensionPoint
import tools.jackson.databind.JsonNode

/** Declarative capability, never an agent tool. The host alone authorizes and signs access. */
interface EnvironmentCapability : ExtensionPoint {
    val descriptor: IntegrationTypeDescriptor
    fun resolveProfile(parameters: JsonNode): String

    companion object { const val TYPE = "ENVIRONMENT" }
}
