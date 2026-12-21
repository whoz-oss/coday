package io.whozoss.agentos.security

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Configuration properties for identity resolution.
 *
 * Bound from the `agentos.security` prefix in application.yml.
 *
 * Example (application.yml):
 * ```yaml
 * agentos:
 *   security:
 *     mode: auth
 *     gateway-token: ${AGENTOS_SECURITY_GATEWAY_TOKEN}
 *     allowed-email-domains: example.com
 *     auto-provision-users: false
 * ```
 */
@ConfigurationProperties(prefix = "agentos.security")
data class SecurityConfigProperties(
    /**
     * Identity resolution mode.
     * [SecurityMode.LOCAL]: every caller is the OS user. Only accepted on a loopback bind address
     * (see [SecurityConfiguration]).
     * [SecurityMode.AUTH]: the identity headers of a trusted gateway, only when the request carries
     * the [gatewayToken].
     */
    val mode: SecurityMode = SecurityMode.LOCAL,
    /**
     * Shared secret a trusted gateway (Coday Express, a backend) sends in
     * [AuthSecurityService.GATEWAY_TOKEN_HEADER]. Identity headers of a request without it are ignored.
     * Required in [SecurityMode.AUTH], at least [MIN_GATEWAY_TOKEN_LENGTH] characters.
     */
    val gatewayToken: String = "",
    /**
     * Email domains accepted as identities in [SecurityMode.AUTH] (case-insensitive, without `@`).
     * Empty: any identity is accepted.
     */
    val allowedEmailDomains: List<String> = emptyList(),
    /**
     * Whether an unknown identity is created as a new user on its first request in [SecurityMode.AUTH].
     * Off by default: users are provisioned by an administrator (user groups) or by the bootstrap.
     * [SecurityMode.LOCAL] always provisions its single OS user.
     */
    val autoProvisionUsers: Boolean = false,
) {
    companion object {
        const val MIN_GATEWAY_TOKEN_LENGTH = 32
    }
}

enum class SecurityMode {
    LOCAL,
    AUTH,
}
