package io.whozoss.agentos.security

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Configuration properties for identity resolution mode.
 *
 * Bound from the `agentos.security` prefix in application.yml.
 *
 * Example (application.yml):
 * ```yaml
 * agentos:
 *   security:
 *     mode: local   # or: auth
 * ```
 *
 * Override with environment variable (Spring Boot relaxed binding):
 * - FACTORY_SECURITY_MODE
 */
@ConfigurationProperties(prefix = "agentos.security")
data class SecurityConfigProperties(
    /**
     * Identity resolution mode.
     * [SecurityMode.LOCAL] is the default — suitable for single-user local development.
     * [SecurityMode.AUTH] requires an upstream proxy (Coday Express behind an authenticating proxy) that
     * populates the X-External-User-Id or x-forwarded-email header on every request.
     */
    val mode: SecurityMode = SecurityMode.LOCAL,
)

enum class SecurityMode {
    LOCAL,
    AUTH,
}
