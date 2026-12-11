package io.whozoss.agentos.auth

import io.whozoss.agentos.tool.ToolRegistryService
import jakarta.annotation.PostConstruct
import mu.KLogging
import org.springframework.stereotype.Component

/**
 * Compares, at startup, the server connection policies with the services the plugins declare
 * ([io.whozoss.agentos.sdk.tool.ToolPlugin.requiredServiceScopes]).
 *
 * The policy stays the authority: nothing here grants a scope. The plugin knows what its code calls, the policy
 * what the platform allows, and the two are written in different places; this check makes a mismatch visible when
 * the service starts instead of as a refusal at the first tool call.
 *
 * - **Error** (startup fails): the policy names a service that no plugin of its integration types declares (a typo,
 *   or a service removed from the plugin), or it does not allow a scope a declared service needs (the service could
 *   never work).
 * - **Warning**: a declared service the policy does not offer (it will never be available), or a policy allowing
 *   more scopes for a service than the plugin needs (least privilege).
 *
 * A policy is compared only with the plugins of its `allowed-integration-types` that are loaded and declare
 * something: a plugin that is not deployed, or an older JAR that declares nothing, is not checked.
 */
@Component
class ConnectionPolicyPluginCheck(
    private val policyRegistry: ConnectionPolicyRegistry,
    private val toolRegistry: ToolRegistryService,
) {
    @PostConstruct
    fun verify() {
        val report = compare(policyRegistry.policies(), ::declared)
        report.warnings.forEach { logger.warn { it } }
        check(report.errors.isEmpty()) {
            "Connection policies do not match the services the plugins declare:\n" + report.errors.joinToString("\n") { "- $it" }
        }
        if (report.checked.isNotEmpty()) logger.info { "Connection policies checked against plugin declarations: ${report.checked.joinToString(", ")}" }
    }

    /** What the loaded plugin of [integrationType] declares, null when no plugin of that type is loaded. */
    private fun declared(integrationType: String): Map<String, Set<String>>? = try {
        toolRegistry.findPlugin(integrationType)?.requiredServiceScopes()
    } catch (e: LinkageError) {
        // A plugin JAR compiled against an SDK without the method: it declares nothing, like the default.
        logger.warn { "Plugin of integration type '$integrationType' predates service declarations; its policies are not checked" }
        emptyMap()
    } catch (e: Exception) {
        logger.warn(e) { "Plugin of integration type '$integrationType' failed to declare its services; its policies are not checked" }
        emptyMap()
    }

    data class Report(val errors: List<String>, val warnings: List<String>, val checked: List<String>)

    companion object : KLogging() {
        /** The comparison itself, without Spring: [declared] answers what the plugin of an integration type declares. */
        fun compare(policies: Map<String, ConnectionPolicy>, declared: (String) -> Map<String, Set<String>>?): Report {
            val errors = mutableListOf<String>()
            val warnings = mutableListOf<String>()
            val checked = mutableListOf<String>()
            policies.toSortedMap().forEach { (policyId, policy) ->
                val declarations = policy.allowedIntegrationTypes.sorted()
                    .mapNotNull { type -> declared(type)?.takeIf { it.isNotEmpty() }?.let { type to it } }
                if (declarations.isEmpty()) return@forEach
                checked.add(policyId)
                val known = declarations.flatMap { it.second.keys }.toSet()
                policy.serviceScopes.keys.sorted().filter { it !in known }.forEach { service ->
                    errors.add("policy '$policyId' lists service '$service', which no plugin of ${declarations.map { it.first }} declares")
                }
                declarations.forEach { (type, services) ->
                    services.toSortedMap().forEach { (service, required) ->
                        val allowed = policy.serviceScopes[service]
                        when {
                            allowed == null ->
                                warnings.add("policy '$policyId' does not offer service '$service' of $type: it will never be available")
                            !allowed.containsAll(required) ->
                                errors.add("policy '$policyId' does not allow ${(required - allowed).sorted()} for service '$service' of $type, " +
                                    "which the plugin needs: the service could never work")
                            allowed != required ->
                                warnings.add("policy '$policyId' allows ${(allowed - required).sorted()} for service '$service' of $type " +
                                    "beyond what the plugin needs")
                        }
                    }
                }
            }
            return Report(errors, warnings, checked)
        }
    }
}
