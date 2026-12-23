package io.whozoss.agentos.integrationConfig

import io.whozoss.agentos.sdk.api.integrationConfig.EnvironmentCapability
import io.whozoss.agentos.sdk.tool.EnvironmentOperation

/** Instance-backed capability, not a tool provider. Also check filesystem definitions at use time. */
internal object EnvironmentIntegration {
    const val TYPE = EnvironmentCapability.TYPE

    fun checkBinding(config: IntegrationConfig, target: IntegrationConfig, operation: EnvironmentOperation) {
        validate(config)
        validate(target)
        require(target.integrationType == TYPE && target.name == config.environmentName && target.namespaceId == config.namespaceId)
        val declared = target.parameters?.get("capability")?.asString() ?: "HTTP"
        require(declared == operation.name) { "Environment does not declare ${operation.name}" }
        val params = requireNotNull(config.parameters)
        if (operation == EnvironmentOperation.HTTP) {
            require(!params.has("baseUrl") && (!params.has("allowMutations") ||
                params.path("allowMutations").isBoolean && !params.path("allowMutations").asBoolean())) {
                "Environment HTTP APIs are read-only; remove baseUrl and disable mutations"
            }
        } else {
            require(!params.has("workingDirectory") || params.path("workingDirectory").asString() == "/workspace") {
                "An execution environment uses /workspace, never a host path"
            }
        }
    }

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
            require(!config.environmentName.isNullOrBlank() && config.environmentName != config.name) {
                "Select a distinct named environment"
            }
        }
    }
}
