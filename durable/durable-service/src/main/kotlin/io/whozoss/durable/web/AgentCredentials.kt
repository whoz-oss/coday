package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.pipeline.UnauthenticatedException
import mu.KLogging
import org.springframework.stereotype.Component
import java.security.MessageDigest

/**
 * Who is calling the agent STEERING routes (every route under the steering prefix): a static bearer token per owner, stored as a
 * SHA-256 in `durable.security.agent-credentials`. It is the only source of the owner on those routes: the model never
 * names it. It is a credential table, not a JWT: no expiry, no scopes.
 *
 * It is NOT the trusted service credential (`DURABLE_API_TOKEN`, used by the scheduled Durablay integration and the
 * cockpit proxy): [ApiTokenFilter] never accepts a personal token on any technical or cockpit route, and the static
 * service token is never a steering credential.
 */
@Component
class AgentCredentials(properties: DurableProperties) {
    private val owners: Map<String, String> = parse(properties.security.agentCredentials)

    val configured: Boolean get() = owners.isNotEmpty()

    init {
        if (configured && properties.security.apiToken.isBlank()) {
            logger.warn {
                "[Durable] personal steering credentials are configured but DURABLE_API_TOKEN is blank: the technical " +
                    "(/api/durable/agent/**) and cockpit routes are open to whoever reaches the port. Keep the service on " +
                    "loopback or behind an authenticating proxy, or set DURABLE_API_TOKEN."
            }
        }
    }

    /** The owner of the `Authorization: Bearer <token>` header; refuses (never guesses) when absent, unknown or unconfigured. */
    fun require(authorization: String?): String {
        if (!configured) {
            throw UnauthenticatedException(
                "Agent steering is disabled: no personal agent credential is configured (DURABLE_AGENT_CREDENTIALS).",
            )
        }
        val token = bearerOf(authorization)
            ?: throw UnauthenticatedException(
                "Missing credential: the CODAY_DURABLE_STEERING_TOKEN of the calling user must be sent as a bearer token.",
            )
        return ownerOf(token) ?: throw UnauthenticatedException("Unknown credential.")
    }

    private fun bearerOf(authorization: String?): String? =
        authorization?.trim()
            ?.takeIf { it.startsWith(BEARER, ignoreCase = true) }
            ?.substring(BEARER.length)?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun ownerOf(token: String): String? {
        val presented = hash(token).toByteArray()
        var owner: String? = null
        for ((stored, who) in owners) {
            // Every entry is compared, in constant time each: the answer does not depend on which one matches.
            if (MessageDigest.isEqual(stored.toByteArray(), presented)) owner = who
        }
        return owner
    }

    companion object : KLogging() {
        private const val BEARER = "Bearer "
        private val HEX_64 = Regex("^[0-9a-f]{64}$")

        fun hash(token: String): String =
            MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

        /** `owner=sha256hex` entries; a malformed entry fails the startup (never silently ignored, never echoed). */
        fun parse(raw: String): Map<String, String> {
            val result = linkedMapOf<String, String>()
            raw.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach { entry ->
                val at = entry.lastIndexOf('=')
                require(at > 0) { "durable.security.agent-credentials: every entry must be <owner>=<sha256 hex of the token>" }
                val owner = entry.substring(0, at).trim()
                val hash = entry.substring(at + 1).trim().lowercase()
                require(owner.isNotEmpty() && HEX_64.matches(hash)) {
                    "durable.security.agent-credentials: the value of '$owner' is not a SHA-256 hex digest (64 hex characters)"
                }
                require(hash !in result) { "durable.security.agent-credentials: two owners share the same credential" }
                result[hash] = owner
            }
            return result
        }
    }
}
