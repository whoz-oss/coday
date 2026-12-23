package io.whozoss.factory.web.security

import io.whozoss.factory.config.FactoryProperties
import io.whozoss.factory.config.SecurityMode
import io.whozoss.factory.web.TokenVerifier
import mu.KotlinLogging
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Registers the [IdentityResolver] selected by `factory.security.mode`
 * (`FACTORY_SECURITY_MODE`, shared with AgentOS):
 *
 *  - `local` (default): [LocalIdentityResolver], the OS username;
 *  - `auth`: [AuthIdentityResolver], a Factory JWT or the headers of a gateway presenting
 *    `factory.security.gateway-token`.
 *
 * The startup checks of each mode are in [SecurityModeBanner].
 * Mirrors `io.whozoss.agentos.security.SecurityConfiguration` of `agentos-service`.
 */
@Configuration
class SecurityConfiguration(
    private val properties: FactoryProperties,
) {
    private val logger = KotlinLogging.logger {}

    @Bean
    fun identityResolver(tokenVerifier: TokenVerifier): IdentityResolver =
        when (properties.security.mode) {
            SecurityMode.AUTH -> {
                logger.info {
                    "[Security] Mode: auth (Factory JWT / gateway-authenticated X-External-User-Id / x-forwarded-email, " +
                        "gateway token ${if (properties.security.gatewayToken.isEmpty()) "not configured" else "configured"})"
                }
                AuthIdentityResolver(tokenVerifier, properties.security.gatewayToken)
            }
            SecurityMode.LOCAL -> {
                logger.info { "[Security] Mode: local (OS username '${LocalIdentityResolver.systemOsUsername()}')" }
                LocalIdentityResolver()
            }
        }
}
