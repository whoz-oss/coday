package io.whozoss.agentos.plugins.http.web

import mu.KLogging

/**
 * Platform-wide settings of the `WEB_FETCH` integrations. A plugin has no Spring environment, so they are read from the
 * JVM system property or, failing that, from the environment variable of the same name
 * (`agentos.web-fetch.allowed-domains` / `AGENTOS_WEB_FETCH_ALLOWED_DOMAINS`), once, when the plugin starts.
 *
 * @property allowedDomains Ceiling over every integration: when it restricts, a host must match it AND the allowlist of
 *   the integration. An unreadable value restricts everything ([DomainAllowlist.NONE]): a list that cannot be read must
 *   never widen access.
 * @property allowPlainHttp Accepts `http` URLs. Off by default. A redirect from https to http is refused whatever this says.
 * @property allowPrivateAddresses Lets a fetch reach loopback, private and other non-public addresses and internal host
 *   names. Off by default: the value exists for local development only.
 */
class WebFetchPlatformSettings(
    val allowedDomains: DomainAllowlist = DomainAllowlist.ANY,
    val allowPlainHttp: Boolean = false,
    val allowPrivateAddresses: Boolean = false,
) {
    companion object : KLogging() {
        const val ALLOWED_DOMAINS_PROPERTY = "agentos.web-fetch.allowed-domains"
        const val ALLOWED_DOMAINS_ENV = "AGENTOS_WEB_FETCH_ALLOWED_DOMAINS"
        const val ALLOW_PLAIN_HTTP_PROPERTY = "agentos.web-fetch.allow-plain-http"
        const val ALLOW_PLAIN_HTTP_ENV = "AGENTOS_WEB_FETCH_ALLOW_PLAIN_HTTP"
        const val ALLOW_PRIVATE_ADDRESSES_PROPERTY = "agentos.web-fetch.allow-private-addresses"
        const val ALLOW_PRIVATE_ADDRESSES_ENV = "AGENTOS_WEB_FETCH_ALLOW_PRIVATE_ADDRESSES"

        /**
         * @param property reads a JVM system property, which wins.
         * @param env reads an environment variable, used when the property is absent.
         */
        fun load(
            property: (String) -> String? = System::getProperty,
            env: (String) -> String? = System::getenv,
        ): WebFetchPlatformSettings {
            fun read(propertyName: String, envName: String): String? = property(propertyName) ?: env(envName)
            return WebFetchPlatformSettings(
                allowedDomains = domains(read(ALLOWED_DOMAINS_PROPERTY, ALLOWED_DOMAINS_ENV)),
                allowPlainHttp = flag(read(ALLOW_PLAIN_HTTP_PROPERTY, ALLOW_PLAIN_HTTP_ENV)),
                allowPrivateAddresses = flag(read(ALLOW_PRIVATE_ADDRESSES_PROPERTY, ALLOW_PRIVATE_ADDRESSES_ENV)),
            )
        }

        private fun domains(raw: String?): DomainAllowlist {
            if (raw.isNullOrBlank()) return DomainAllowlist.ANY
            return try {
                DomainAllowlist.of(DomainAllowlist.split(raw))
            } catch (e: IllegalArgumentException) {
                // The entry is not quoted: the setting is refused as a whole and every host is denied.
                logger.error { "$ALLOWED_DOMAINS_ENV holds an entry that is not a host name or a '*.' wildcard: every WEB_FETCH host is denied until it is fixed" }
                DomainAllowlist.NONE
            }
        }

        /** Only an explicit `true` turns a flag on. */
        private fun flag(raw: String?): Boolean = raw?.trim().equals("true", ignoreCase = true)
    }
}
