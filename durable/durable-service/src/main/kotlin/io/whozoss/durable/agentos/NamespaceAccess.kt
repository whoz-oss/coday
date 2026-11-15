package io.whozoss.durable.agentos

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.LocalSteering
import io.whozoss.durable.pipeline.ForbiddenException
import org.springframework.stereotype.Component

/**
 * Whether an owner may use a namespace for a steering operation (where a watch lives, where its Factory runs go).
 * A namespace id named by the model is an identifier, never a grant.
 */
interface NamespaceAccess {
    /** Returns when [owner] may use [namespaceId], throws [ForbiddenException] when not. */
    fun require(namespaceId: String, owner: String)
}

/**
 * The server-side, per-owner catalogue of namespaces an agent may name: `durable.security.agent-namespaces`, as
 * `<owner>=<namespace>,<namespace>` entries separated by `;` or new lines (the owner exactly as in
 * `agent-credentials`). It is the only authorisation source of [OwnerNamespaceAccess]: an owner without an entry may use
 * NO namespace (fail closed), whatever AgentOS says.
 */
@Component
class NamespaceCatalog(properties: DurableProperties) {
    private val byOwner: Map<String, Set<String>> = parse(properties.security.agentNamespaces)

    val configured: Boolean get() = byOwner.isNotEmpty()

    fun allows(owner: String, namespaceId: String): Boolean =
        byOwner[owner]?.contains(namespaceId.trim().lowercase()) == true

    companion object {
        /** A malformed entry fails the startup. */
        fun parse(raw: String): Map<String, Set<String>> {
            val result = linkedMapOf<String, Set<String>>()
            raw.split(';', '\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach { entry ->
                val at = entry.indexOf('=')
                require(at > 0) { "durable.security.agent-namespaces: every entry must be <owner>=<namespace>[,<namespace>...]" }
                val owner = entry.substring(0, at).trim()
                val ids = entry.substring(at + 1).split(',', '|').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
                require(owner.isNotEmpty() && ids.isNotEmpty()) {
                    "durable.security.agent-namespaces: '$entry' needs an owner and at least one namespace"
                }
                result[owner] = result[owner].orEmpty() + ids
            }
            return result
        }
    }
}

/**
 * The check AgentOS already makes for its apps: `GET /api/apps/connections?namespaceId=` runs as [owner] and answers 403
 * unless the user can READ the namespace. What it does and does not prove: that AgentOS lets that user READ the
 * namespace, IF AgentOS identifies the user from the forwarded header (it does not in `local` mode). It does NOT prove
 * the user may write there, start Factory runs, or that the namespace is a destination the operator meant to offer. It
 * is therefore only a second check, after the catalogue, never a grant by itself.
 */
@Component
class AgentOsReadProbe(private val connections: AppConnections) {
    fun require(namespaceId: String, owner: String) {
        try {
            connections.list(namespaceId, owner)
        } catch (e: AgentOsRefusal) {
            if (e.status in DENIED) {
                throw ForbiddenException("AgentOS does not let you read namespace $namespaceId (it answered ${e.status}).")
            }
            // Any other failure (AgentOS down, 5xx): the check could not be made, so the answer is no.
            throw e
        }
    }

    private companion object {
        val DENIED = setOf(401, 403, 404)
    }
}

/**
 * Catalogue first (fail closed), then the AgentOS READ probe. Both must pass.
 *
 * Only in the explicit local dev mode ([LocalSteering]) with NO catalogue configured, the catalogue step is skipped: the
 * single local owner needs no allowlist, and what remains is the AgentOS probe, which is the check that the namespace exists
 * and can be read (in AgentOS `local` mode it answers for the OS user, whatever the forwarded header). A catalogue that IS
 * configured is still enforced in local mode. In the default mode nothing changes.
 */
@Component
class OwnerNamespaceAccess(
    private val catalog: NamespaceCatalog,
    private val probe: AgentOsReadProbe,
    private val local: LocalSteering = LocalSteering.disabled(),
) : NamespaceAccess {
    override fun require(namespaceId: String, owner: String) {
        val namespace = namespaceId.trim()
        if (local.enabled && !catalog.configured) {
            kotlin.require(namespace.isNotEmpty()) { "namespaceId is required" }
            probe.require(namespace, owner)
            return
        }
        if (!catalog.allows(owner, namespace)) {
            throw ForbiddenException(
                "Namespace $namespace is not in the server-side allowlist of this user (DURABLE_AGENT_NAMESPACES). " +
                    "A namespace named in a conversation is never a grant: ask an administrator to add it.",
            )
        }
        probe.require(namespace, owner)
    }
}
