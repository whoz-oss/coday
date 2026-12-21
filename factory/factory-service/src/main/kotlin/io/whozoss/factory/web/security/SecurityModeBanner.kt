package io.whozoss.factory.web.security

import io.whozoss.factory.config.FactoryProperties
import io.whozoss.factory.config.SecurityMode
import io.whozoss.factory.web.FakeIdp
import mu.KotlinLogging
import org.springframework.beans.factory.InitializingBean
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

/**
 * Startup checks and notice of the security mode. Startup is refused when:
 *
 *  - the removed `FACTORY_INSECURE_MODE` / `factory.security.insecure-mode` is still set, to any
 *    value: ignoring it would silently turn an explicit `false` (secure) into the open `local` default;
 *  - the mode is `local` and `server.address` is not a loopback address: every caller reaching
 *    Factory would act as the OS user;
 *  - the mode is `auth` and the Factory JWT secret is empty or one of the public development
 *    defaults: anyone could mint a token for any user;
 *  - the mode is `auth` and a gateway token is set but shorter than [MIN_GATEWAY_TOKEN_LENGTH].
 */
@Component
class SecurityModeBanner(
    private val environment: Environment,
    private val properties: FactoryProperties,
) : InitializingBean {

    private val logger = KotlinLogging.logger {}

    override fun afterPropertiesSet() {
        // containsProperty, not getProperty: an explicit `false` or an empty value must fail too.
        // The dotted name also matches FACTORY_SECURITY_INSECURE_MODE through the relaxed lookup of
        // the system environment property source.
        if (LEGACY_PROPERTIES.any { environment.containsProperty(it) }) {
            throw IllegalStateException(LEGACY_MESSAGE)
        }
        val mode = properties.security.mode
        logger.info { "[Security] Factory security mode: ${mode.name.lowercase()}" }
        when (mode) {
            SecurityMode.LOCAL -> {
                val address = environment.getProperty("server.address")
                check(isLoopback(address.orEmpty())) {
                    "FACTORY_SECURITY_MODE=local makes every caller the OS user: it is only allowed on a loopback " +
                        "address, and server.address is '${address.orEmpty()}'. Use FACTORY_SECURITY_MODE=auth behind an " +
                        "authenticating gateway, or bind to 127.0.0.1."
                }
            }
            SecurityMode.AUTH -> {
                check(properties.security.fakeIdpSecret.trim() !in PUBLIC_SECRETS) {
                    "FACTORY_SECURITY_MODE=auth with an empty or public FACTORY_FAKE_IDP_SECRET: anyone could sign a token " +
                        "for any user. Set a random secret."
                }
                val gatewayToken = properties.security.gatewayToken
                check(gatewayToken.isEmpty() || gatewayToken.length >= MIN_GATEWAY_TOKEN_LENGTH) {
                    "factory.security.gateway-token must be at least $MIN_GATEWAY_TOKEN_LENGTH characters."
                }
            }
        }
    }

    companion object {
        const val MIN_GATEWAY_TOKEN_LENGTH = 32

        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "::1", "[::1]", "localhost")

        /** Secrets anyone can read in this repository: never acceptable in `auth` mode. */
        private val PUBLIC_SECRETS = setOf("", FakeIdp.DEFAULT_SECRET, "dev-fake-idp-secret-key-change-in-prod-32bytes")

        private val LEGACY_PROPERTIES = listOf("factory.security.insecure-mode", "FACTORY_INSECURE_MODE")

        private const val LEGACY_MESSAGE =
            "FACTORY_INSECURE_MODE / factory.security.insecure-mode was removed. " +
                "Use FACTORY_SECURITY_MODE=local|auth (default local)."

        fun isLoopback(host: String): Boolean = host.trim().lowercase() in LOOPBACK_HOSTS
    }
}
