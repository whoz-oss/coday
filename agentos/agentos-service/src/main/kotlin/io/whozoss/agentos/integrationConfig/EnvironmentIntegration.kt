package io.whozoss.agentos.integrationConfig

import io.whozoss.agentos.sdk.api.integrationConfig.EnvironmentCapability

/** Instance-backed capability, not a tool provider. Also check filesystem definitions at use time. */
internal object EnvironmentIntegration {
    const val TYPE = EnvironmentCapability.TYPE

    fun validate(config: IntegrationConfig) {
        if (config.integrationType != TYPE && config.environmentName == null) return
        require(config.namespaceId != null && config.userId == null && !config.autoGrant && config.authSettingName == null) {
            "Environments require namespace scope, without autoGrant or an Auth Setting"
        }
        val params = requireNotNull(config.parameters) { "Missing parameters" }
        require(params.isObject)
        if (config.integrationType == TYPE) {
            require(config.environmentName == null) { "An environment cannot reference another environment" }
        } else {
            require(config.integrationType == "HTTP_API" && !config.environmentName.isNullOrBlank() && config.environmentName != config.name) {
                "Only HTTP_API can reference a distinct named environment"
            }
            require(!params.has("baseUrl") && (!params.has("allowMutations") ||
                params.path("allowMutations").isBoolean && !params.path("allowMutations").asBoolean())) {
                "Environment HTTP APIs are read-only; remove baseUrl and disable mutations"
            }
        }
    }
}
