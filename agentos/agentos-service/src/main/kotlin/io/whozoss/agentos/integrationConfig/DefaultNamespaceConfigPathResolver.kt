package io.whozoss.agentos.integrationConfig

import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.namespace.NamespaceService
import org.springframework.stereotype.Component

/**
 * Resolves `{{NAMESPACE_CONFIG_PATH}}` to the `configPath` of the run's namespace, whatever the case.
 *
 * This is what the token has always meant: the directory a namespace's committed configuration lives in.
 * It is a class, not only a bean of the port, so that a more specific [NamespaceConfigPathResolver] (the
 * `@Primary` one) can take it as a delegate and fall back on it.
 *
 * A namespace without a `configPath` (or an unknown one) has nothing to point the token at, which is
 * [NamespaceConfigPathResolution.Unavailable]: the integrations carrying the token are left out of the run
 * rather than handed a literal `{{NAMESPACE_CONFIG_PATH}}` that a plugin would read as a relative path.
 */
@Component
class DefaultNamespaceConfigPathResolver(
    private val namespaceService: NamespaceService,
) : NamespaceConfigPathResolver {
    override fun resolve(context: AgentExecutionContext): NamespaceConfigPathResolution =
        when (val configPath = namespaceService.findById(context.namespaceId)?.configPath?.takeIf { it.isNotBlank() }) {
            null -> NamespaceConfigPathResolution.Unavailable("namespace ${context.namespaceId} has no configPath")
            else -> NamespaceConfigPathResolution.Resolved(configPath)
        }
}
