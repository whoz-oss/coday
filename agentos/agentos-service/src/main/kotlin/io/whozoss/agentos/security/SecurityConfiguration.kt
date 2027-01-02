package io.whozoss.agentos.security

import mu.KLogging
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

/**
 * Registers the [SecurityService] selected by [SecurityConfigProperties.mode], and refuses to start
 * with an unsafe security configuration:
 *
 * - `local`: [LocalSecurityService], the OS username. Every caller acts as that user, so the server
 *   must be bound to a loopback address (`server.address`, 127.0.0.1 by default).
 * - `auth`: [AuthSecurityService], the identity headers of a trusted gateway. Requires a
 *   [SecurityConfigProperties.gatewayToken] of at least
 *   [SecurityConfigProperties.MIN_GATEWAY_TOKEN_LENGTH] characters.
 *
 * A management endpoints server on its own port (`management.server.port`) must listen on a loopback address too, unless
 * the mode is `auth`.
 *
 * Neither implementation depends on [io.whozoss.agentos.user.UserService]. User
 * persistence is handled by [io.whozoss.agentos.user.UserService.getCurrentUser].
 */
@Configuration
@EnableConfigurationProperties(SecurityConfigProperties::class)
class SecurityConfiguration(
    private val props: SecurityConfigProperties,
    private val environment: Environment,
) {
    @Bean
    fun securityService(): SecurityService {
        checkSafe(props, environment.getProperty("server.address"))
        checkManagementSafe(props, environment.getProperty("management.server.port"), environment.getProperty("management.server.address"))
        return when (props.mode) {
            SecurityMode.AUTH -> {
                logger.info { "[Security] Mode: auth (gateway-authenticated X-External-User-Id / x-forwarded-email)" }
                AuthSecurityService(props)
            }
            SecurityMode.LOCAL -> {
                logger.info { "[Security] Mode: local (OS username, loopback only)" }
                LocalSecurityService()
            }
        }
    }

    companion object : KLogging() {
        private val LOOPBACK_ADDRESSES = setOf("127.0.0.1", "::1", "[::1]", "localhost")

        fun isLoopback(address: String?): Boolean = address?.trim()?.lowercase() in LOOPBACK_ADDRESSES

        /**
         * Throws [IllegalStateException] when the management endpoints get their own port on an address other than loopback
         * outside `auth` mode. No port, a blank one or `-1` (management over HTTP disabled) means the endpoints share the
         * main port and [checkSafe] applies. An unset address listens on every interface, so it is not loopback.
         */
        fun checkManagementSafe(
            props: SecurityConfigProperties,
            managementPort: String?,
            managementAddress: String?,
        ) {
            val separatePort = !managementPort.isNullOrBlank() && managementPort.trim() != "-1"
            if (!separatePort || props.mode == SecurityMode.AUTH) return
            check(isLoopback(managementAddress)) {
                "management.server.port gives the management endpoints their own port: outside agentos.security.mode=auth " +
                    "it is only allowed on a loopback address, and management.server.address is " +
                    "'${managementAddress.orEmpty()}'. Set management.server.address=127.0.0.1."
            }
        }

        /** Throws [IllegalStateException] when the configuration would let a caller pick its identity. */
        fun checkSafe(
            props: SecurityConfigProperties,
            serverAddress: String?,
        ) {
            when (props.mode) {
                SecurityMode.LOCAL ->
                    check(isLoopback(serverAddress)) {
                        "agentos.security.mode=local makes every caller the OS user: it is only allowed on a loopback " +
                            "address, and server.address is '${serverAddress.orEmpty()}'. Use AGENTOS_SECURITY_MODE=auth " +
                            "behind an authenticating gateway, or bind to 127.0.0.1."
                    }
                SecurityMode.AUTH ->
                    check(props.gatewayToken.length >= SecurityConfigProperties.MIN_GATEWAY_TOKEN_LENGTH) {
                        "agentos.security.mode=auth needs agentos.security.gateway-token (AGENTOS_SECURITY_GATEWAY_TOKEN), " +
                            "at least ${SecurityConfigProperties.MIN_GATEWAY_TOKEN_LENGTH} characters, shared with the " +
                            "gateway that authenticates the callers."
                    }
            }
        }
    }
}
