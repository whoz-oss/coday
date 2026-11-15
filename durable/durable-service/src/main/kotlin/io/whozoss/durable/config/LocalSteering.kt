package io.whozoss.durable.config

import mu.KLogging
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/**
 * The EXPLICIT LOCAL DEV mode of the steering routes (`durable.security.local-steering-enabled`, env `DURABLE_LOCAL_STEERING`,
 * default OFF). It exists for one case: trying the steering tools against a local AgentOS and Factory that both run in their
 * own `local` security mode (no token anywhere), without creating a personal credential or a namespace allowlist.
 *
 * What it changes, and nothing else: on the steering routes the caller is no longer identified by a bearer token
 * but is the fixed [owner], configured on the server (`durable.security.local-owner`, else the OS user running the
 * service). It is never read from a request, a header or the model. The per-owner namespace catalogue is then only
 * enforced when it is configured; the AgentOS READ probe stays (it is what checks that a namespace exists and is readable).
 * The request-side conditions (loopback only, no proxy marker) live in [io.whozoss.durable.web.SteeringIdentity].
 *
 * What it does NOT give: any multi-user guarantee. Every caller that reaches the port from this machine is the one local
 * owner. It is refused at startup, not silently degraded, when the service does not listen on loopback or when personal
 * credentials are configured as well (one mode or the other).
 */
@Component
class LocalSteering(
    properties: DurableProperties,
    @Value("\${server.address:}") bindAddress: String,
) {
    val enabled: Boolean = properties.security.localSteeringEnabled

    /** The fixed owner of every steering call in local mode; null when the mode is off. */
    val owner: String? = resolveOwner(properties, bindAddress)

    init {
        if (owner != null) {
            logger.warn {
                "[Durable] LOCAL STEERING is ON: /api/durable/steering/** needs no token; every loopback caller is '$owner'. " +
                    "Single user, single machine, no multi-user guarantee. Never enable it on a shared or reachable host."
            }
        }
    }

    companion object : KLogging() {
        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "::1", "[::1]", "localhost")

        /** An empty host (Spring binds every interface) is not loopback. */
        fun isLoopbackHost(host: String): Boolean = host.trim().lowercase() in LOOPBACK_HOSTS

        fun disabled() = LocalSteering(DurableProperties(), "")

        /** Runs the startup checks and returns the fixed local owner, or null when the mode is off. */
        private fun resolveOwner(
            properties: DurableProperties,
            bindAddress: String,
        ): String? {
            if (!properties.security.localSteeringEnabled) return null
            require(isLoopbackHost(bindAddress)) {
                "durable.security.local-steering-enabled needs the service bound to loopback (DURABLE_BIND_HOST=127.0.0.1), " +
                    "but server.address is '${bindAddress.trim()}'. Refusing to start: no-token steering on a reachable interface."
            }
            require(properties.security.agentCredentials.isBlank()) {
                "durable.security.local-steering-enabled and durable.security.agent-credentials are both set: use one mode, " +
                    "not both (local steering needs no credential, secure steering needs one)."
            }
            return properties.security.localOwner.trim().ifEmpty { System.getProperty("user.name").orEmpty().trim() }
                .also { require(it.isNotEmpty()) { "durable.security.local-owner is blank and the OS user cannot be determined" } }
        }
    }
}
