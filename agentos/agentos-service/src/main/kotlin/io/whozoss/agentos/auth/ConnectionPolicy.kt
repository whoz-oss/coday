package io.whozoss.agentos.auth

import io.whozoss.agentos.audit.AuditLog
import io.whozoss.agentos.authSetting.*
import io.whozoss.agentos.sdk.auth.ConnectionPolicyDeniedException
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.credential.CredentialType
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.util.UUID

enum class ConnectionPolicyMode { COMPATIBILITY, STRICT }

/** Server-owned ceilings. No policy fields are accepted from tenant configuration. */
@ConfigurationProperties(prefix = "agentos.connections", ignoreUnknownFields = false)
data class ConnectionPolicyProperties(
    val mode: ConnectionPolicyMode = ConnectionPolicyMode.COMPATIBILITY,
    val policies: Map<String, ConnectionPolicy> = emptyMap(),
    val authSettingNames: Map<String, Set<String>> = emptyMap(),
    val authSettingIds: Map<UUID, Set<String>> = emptyMap(),
)

data class ConnectionPolicy(
    val allowedAuthTypes: Set<AuthType> = emptySet(),
    val authorizationUrls: Set<String> = emptySet(),
    val tokenUrls: Set<String> = emptySet(),
    val discoveryUrls: Set<String> = emptySet(),
    val registrationUrls: Set<String> = emptySet(),
    val allowedScopes: Set<String> = emptySet(),
    val allowedIntegrationTypes: Set<String> = emptySet(),
    val resourceOrigins: Set<String> = emptySet(),
    /**
     * Services of a provider and the OAuth scopes each one needs (for example `DRIVE` to its read-only scope).
     * Every scope listed here is part of [allowedScopes], so a scope is declared once. The bound Auth Setting
     * can only narrow it: a service is available to a plugin when the setting requests all of its scopes.
     */
    val serviceScopes: Map<String, Set<String>> = emptyMap(),
    /**
     * Domains of the provider. An Auth Setting with an endpoint (authorization, token, discovery or MCP resource URL)
     * whose host is one of them, or a subdomain of one, is governed by this policy, so judged against its exact
     * endpoints even when it matches none of them, in every mode.
     * Bare DNS names of at least two labels, matched on the parsed host and on a label boundary:
     * `accounts.google.com` matches `google.com`; `evilgoogle.com` and `google.com.evil.io` do not.
     * Two policies cannot declare overlapping domains: one provider, one policy.
     */
    val providerDomains: Set<String> = emptySet(),
    /**
     * The endpoint of a service reached through another protocol than [resourceOrigins] (an MCP server of the provider,
     * for instance), by service name. HTTPS, with a path and without a query, on one of [providerDomains] when the
     * policy lists any. A plugin receives the endpoints of the services offered to the bound Auth Setting, and those of
     * names that are no service of the policy (an auxiliary server such as a profile lookup).
     */
    val serviceEndpoints: Map<String, String> = emptyMap(),
)

/**
 * Immutable startup snapshot; all matching bindings intersect, never override.
 *
 * The configuration is required: a registry is only ever built from the server's [ConnectionPolicyProperties], so a
 * component cannot end up with an empty registry (nothing governed) by default. An empty configuration is legitimate,
 * but it has to be written.
 *
 * A configuration error fails startup with an [IllegalStateException] naming the policy and the rule broken. A refusal
 * at runtime is a [ConnectionPolicyDeniedException] carrying the rule that refused, never a value.
 */
@Component
class ConnectionPolicyRegistry(config: ConnectionPolicyProperties) {
    private val mode = config.mode
    private val policies = config.policies.mapValues { (id, p) -> p.copy(
        allowedAuthTypes = p.allowedAuthTypes.toSet(),
        authorizationUrls = p.authorizationUrls.map { configuredEndpoint(id, "authorization-urls", it) }.toSet(),
        tokenUrls = p.tokenUrls.map { configuredEndpoint(id, "token-urls", it) }.toSet(),
        discoveryUrls = p.discoveryUrls.map { configuredEndpoint(id, "discovery-urls", it) }.toSet(),
        registrationUrls = p.registrationUrls.map { configuredEndpoint(id, "registration-urls", it) }.toSet(),
        allowedScopes = (p.allowedScopes + p.serviceScopes.values.flatten()).toSet(),
        serviceScopes = p.serviceScopes.mapValues { it.value.toSet() },
        providerDomains = p.providerDomains.map { it.lowercase().trimEnd('.') }.toSet(),
        allowedIntegrationTypes = p.allowedIntegrationTypes.toSet(),
        resourceOrigins = p.resourceOrigins.map { configuredOrigin(id, it) }.toSet(),
        serviceEndpoints = p.serviceEndpoints.mapValues { (service, url) -> configuredServiceEndpoint(id, service, url) },
    ) }
    private val names = config.authSettingNames.mapValues { it.value.toSet() }
    private val ids = config.authSettingIds.mapValues { it.value.toSet() }

    init {
        policies.keys.forEach { id -> requireConfig(POLICY_ID.matches(id), id, "a policy id is letters, digits, '.', '_' or '-', starting with a letter or digit") }
        (names + ids.mapKeys { it.key.toString() }).forEach { (setting, binding) ->
            requireConfig(binding.isNotEmpty() && binding.all { it in policies }, "auth-setting binding '$setting'",
                "must name at least one policy, and only policies that are configured")
        }
        policies.forEach { (id, p) ->
            p.serviceScopes.forEach { (service, scopes) ->
                requireConfig(SERVICE_NAME.matches(service), id, "service '$service' must be named with letters, digits and '_'")
                requireConfig(scopes.isNotEmpty() && scopes.all { it.isNotBlank() && it.none(Char::isWhitespace) }, id,
                    "service '$service' must list at least one scope, each without blanks")
            }
            // A provider domain is a bare DNS name: no wildcard, scheme, path, port or userinfo.
            p.providerDomains.forEach { domain ->
                requireConfig(DOMAIN.matches(domain), id, "provider domain '$domain' must be a bare lower-case DNS name such as example.com")
            }
            // A service endpoint is named like a service and stays on the provider's domains.
            p.serviceEndpoints.forEach { (service, url) ->
                requireConfig(SERVICE_NAME.matches(service), id, "service endpoint '$service' must be named with letters, digits and '_'")
                requireConfig(p.providerDomains.isEmpty() || owned(url, p.providerDomains), id,
                    "service endpoint '$service' must be on one of the provider domains")
            }
        }
        // One provider, one policy: overlapping domains would make two policies intersect and both become unusable.
        val declared = policies.flatMap { (id, p) -> p.providerDomains.map { id to it } }
        declared.forEach { (a, da) ->
            declared.firstOrNull { (b, db) -> a != b && (inDomains(da, setOf(db)) || inDomains(db, setOf(da))) }?.let { (b, _) ->
                requireConfig(false, a, "its provider domains overlap those of policy '$b': one provider, one policy")
            }
        }
        // The server-owned ceilings are what every governed connection is judged against: record what was loaded.
        if (policies.isNotEmpty()) {
            AuditLog.record("connection.policy.loaded", "SUCCESS", mapOf(
                "policyId" to policies.keys.sorted().joinToString(","), "mode" to mode,
            ))
        }
    }

    fun isGoverned(setting: AuthSetting): Boolean = selected(setting).isNotEmpty()

    /**
     * The services a plugin may offer through [setting], each with the scopes it needs: the services declared by
     * every governing policy (their scopes intersect), narrowed to those whose scopes the setting requests.
     * Empty when no policy governs the setting.
     */
    fun serviceScopes(setting: AuthSetting): Map<String, Set<String>> {
        requireSetting(setting)
        val selected = selected(setting)
        val requested = scopes(setting.toDataMap()["scopes"])
        return when {
            selected.isEmpty() -> emptyMap()
            else -> selected.map { it.serviceScopes }
                .reduce { a, b -> a.filterKeys { it in b }.mapValues { (service, scopes) -> scopes intersect b.getValue(service) } }
                .filterValues { it.isNotEmpty() && requested.containsAll(it) }
        }
    }

    /** The resource origins every governing policy of [setting] allows, empty when none governs it. */
    fun resourceOrigins(setting: AuthSetting): Set<String> {
        requireSetting(setting)
        return selected(setting).map { it.resourceOrigins }.reduceOrNull { a, b -> a intersect b }.orEmpty()
    }

    /**
     * The service endpoints every governing policy of [setting] gives identically, narrowed to the services offered to
     * the setting ([serviceScopes]) and to the names that are no service of these policies. Empty when none governs it.
     */
    fun serviceEndpoints(setting: AuthSetting): Map<String, String> {
        requireSetting(setting)
        val selected = selected(setting)
        if (selected.isEmpty()) return emptyMap()
        val offered = serviceScopes(setting).keys
        val declared = selected.flatMap { it.serviceScopes.keys }.toSet()
        return selected.map { it.serviceEndpoints }
            .reduce { a, b -> a.filter { (service, url) -> b[service] == url } }
            .filterKeys { it in offered || it !in declared }
    }

    /** Whether any policy is configured: without one nothing is governed, so there is nothing to audit. */
    fun hasPolicies(): Boolean = policies.isNotEmpty()

    /** Whether any policy declares provider domains: only then can an ungoverned connection reach a governed provider. */
    fun hasProviderDomains(): Boolean = policies.values.any { it.providerDomains.isNotEmpty() }

    /**
     * The loaded policies by id, as normalized at startup (the service scopes are part of the allowed scopes). Read
     * only; used to compare them with what the plugins declare ([ConnectionPolicyPluginCheck]).
     */
    fun policies(): Map<String, ConnectionPolicy> = policies

    /** The IDs of the policies that govern [setting], by explicit binding, by its endpoints or by their domain. */
    fun policyIds(setting: AuthSetting): Set<String> = selectedIds(setting)

    /** Whether any policy lets [integrationType] use a governed connection: its configuration is then audited. */
    fun governsIntegrationType(integrationType: String): Boolean = policies.values.any { integrationType in it.allowedIntegrationTypes }

    private fun selected(setting: AuthSetting): List<ConnectionPolicy> =
        selectedIds(setting).map { policies[it] ?: deny("the Auth Setting is bound to a policy that is not configured") }

    private fun selectedIds(setting: AuthSetting): Set<String> {
        val data = setting.toDataMap()
        val explicit = names[setting.name].orEmpty() + ids[setting.metadata.id].orEmpty()
        // Endpoint classification follows aliases, even in compatibility mode. Any one endpoint binds
        // the whole policy, so redirecting only the token endpoint cannot escape its ceiling.
        val classified = policies.filterValues { p ->
            listOf("authorizationUrl" to p.authorizationUrls, "tokenUrl" to p.tokenUrls,
                "discoveryUrl" to p.discoveryUrls).any { (key, allowed) ->
                data[key]?.let { url -> endpointOrNull(url) in allowed } == true
            }
        }.keys
        // Domain classification catches what exact URLs miss: any endpoint on a provider domain binds its policy.
        val byDomain = policies.filterValues { p ->
            p.providerDomains.isNotEmpty() && ENDPOINT_KEYS.any { key -> data[key]?.let { owned(it, p.providerDomains) } == true }
        }.keys
        return explicit + classified + byDomain
    }

    /**
     * Refuses a real endpoint of [setting] (returned by a discovery document, or a redirect hop) on the domain of a
     * policy that does not govern [setting]. No-op for a URL on no provider domain, and for a governed setting.
     */
    fun requireEndpointOwner(setting: AuthSetting, url: String) {
        val owners = policies.filterValues { it.providerDomains.isNotEmpty() && owned(url, it.providerDomains) }.keys
        if (owners.isEmpty()) return
        val selected = selectedIds(setting)
        requireAllowed(owners.all { it in selected }, "the endpoint is on the domain of a provider whose policy does not govern this Auth Setting")
    }

    fun requireSetting(setting: AuthSetting) {
        val selected = selected(setting)
        requireAllowed(selected.isNotEmpty() || mode == ConnectionPolicyMode.COMPATIBILITY,
            "strict mode: the Auth Setting is governed by no connection policy")
        val data = setting.toDataMap()
        selected.forEach { p ->
            requireAllowed(setting.authType in p.allowedAuthTypes, "the policy does not allow this authentication type")
            when (setting) {
                is OAuthRegisteredAuthSetting, is OAuthCustomAuthSetting -> {
                    requireEndpoint(data["authorizationUrl"].orEmpty(), p.authorizationUrls, "authorization")
                    requireEndpoint(data["tokenUrl"].orEmpty(), p.tokenUrls, "token")
                }
                is OAuthDiscoverableAuthSetting -> requireEndpoint(setting.discoveryUrl, p.discoveryUrls, "discovery")
                is OAuthMcpDiscoverableAuthSetting -> deny("MCP discovery is not supported for governed connections")
                else -> Unit
            }
            if (setting.authType in OAUTH_TYPES) {
                val requested = scopes(data["scopes"])
                requireAllowed(requested.isNotEmpty(), "a governed OAuth Auth Setting must request scopes")
                requireAllowed(p.allowedScopes.containsAll(requested), "the Auth Setting requests a scope the policy does not allow")
            }
        }
    }

    fun requireIntegration(setting: AuthSetting, integrationType: String) {
        requireSetting(setting)
        selected(setting).forEach {
            requireAllowed(integrationType in it.allowedIntegrationTypes, "the policy does not allow this integration type to use the Auth Setting")
        }
    }

    fun requireResource(setting: AuthSetting, integrationType: String, destination: String) {
        requireIntegration(setting, integrationType)
        val target = originOrNull(destination) ?: deny("the destination is not a plain HTTPS URL")
        selected(setting).forEach { requireAllowed(target in it.resourceOrigins, "the destination is not a resource origin of the policy") }
    }

    fun requireEndpoint(setting: AuthSetting, kind: String, url: String) {
        requireSetting(setting)
        selected(setting).forEach { p -> requireEndpoint(url, when (kind) {
            "authorization" -> p.authorizationUrls
            "token" -> p.tokenUrls
            "discovery" -> p.discoveryUrls
            "registration" -> p.registrationUrls
            else -> deny("unknown OAuth endpoint kind")
        }, kind) }
    }

    fun requireGrant(setting: AuthSetting, credential: Credential, userId: UUID) {
        requireSetting(setting)
        if (isGoverned(setting)) {
            requireAllowed(credential.userId == userId && credential.authSettingId == setting.metadata.id,
                "the credential belongs to another user or Auth Setting")
            val expected = when (setting.authType) {
                AuthType.API_KEY -> CredentialType.API_KEY
                AuthType.BEARER_TOKEN -> CredentialType.BEARER_TOKEN
                AuthType.BASIC_AUTH -> CredentialType.BASIC_AUTH
                else -> CredentialType.OAUTH_TOKENS
            }
            requireAllowed(credential.credentialType == expected, "the credential type does not match the Auth Setting")
            if (expected == CredentialType.OAUTH_TOKENS) {
                val actual = scopes(credential.data["scope"])
                requireAllowed(actual.isNotEmpty() && scopes(setting.toDataMap()["scopes"]).containsAll(actual) &&
                    selected(setting).all { it.allowedScopes.containsAll(actual) }, "unknown or disallowed OAuth grant; reconnect")
            }
        }
    }

    companion object {
        /** The stable error code of a refusal, the same as [ConnectionPolicyDeniedException.CODE]. */
        const val DENIED = ConnectionPolicyDeniedException.CODE

        /** The Auth Setting fields that hold an endpoint URL, for every OAuth type. */
        val ENDPOINT_KEYS = listOf("authorizationUrl", "tokenUrl", "discoveryUrl", "resourceUrl")

        /** Refuses with [reason]: constant text naming the rule, never a value of the configuration or the caller. */
        fun deny(reason: String): Nothing = throw ConnectionPolicyDeniedException(reason)

        fun requireAllowed(condition: Boolean, reason: String) {
            if (!condition) deny(reason)
        }

        /** A server configuration error: startup fails, naming the policy and the rule, so an administrator can fix it. */
        private fun requireConfig(condition: Boolean, policy: String, rule: String) {
            check(condition) { "Invalid connection policy configuration ($policy): $rule" }
        }

        private val POLICY_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
        private val SERVICE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*")
        private val WHITESPACE = Regex("\\s+")
        /** Ambiguous dot segments and encoded path separators: refused rather than repaired. */
        private val AMBIGUOUS_PATH = Regex("(?i)%2e|%2f|%5c|(?:^|/)\\.\\.?(?:/|$)")

        /** A bare lower-case DNS name of at least two labels (same rule as GooglePolicy.DOMAIN, copied: no plugin dependency). */
        private val DOMAIN = Regex("(?=.{1,253}\$)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+")

        /** Host as the HTTP client connects to it: parsed by OkHttp, lower-cased, final dot removed. */
        private fun hostOf(raw: String): String? = raw.trim().toHttpUrlOrNull()?.host?.lowercase()?.trimEnd('.')

        /** [host] is one of [domains] or a subdomain of one (suffix match on a label boundary only). */
        private fun inDomains(host: String, domains: Set<String>) = domains.any { host == it || host.endsWith(".$it") }

        /** An unparsable URL that names a provider domain counts as the provider's: governed, hence refused. */
        private fun owned(raw: String, domains: Set<String>): Boolean = when (val host = hostOf(raw)) {
            null -> domains.any { raw.contains(it, ignoreCase = true) }
            else -> inDomains(host, domains)
        }
        private val OAUTH_TYPES = setOf(AuthType.OAUTH_REGISTERED, AuthType.OAUTH_CUSTOM, AuthType.OAUTH_DISCOVERABLE, AuthType.OAUTH_MCP_DISCOVERABLE)
        private fun scopes(value: String?) = value?.trim()?.takeIf { it.isNotEmpty() }?.split(WHITESPACE)?.toSet().orEmpty()

        /**
         * The normalized form of an exact HTTPS endpoint, or null when [raw] is not one: no userinfo, fragment, padding,
         * backslash, ambiguous dot segment nor encoded separator. A URL OkHttp accepts but java.net.URI does not
         * (non-ASCII host, for instance) is not one either.
         */
        private fun endpointOrNull(raw: String): String? {
            val url = raw.toHttpUrlOrNull() ?: return null
            val plain = url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
                url.fragment == null && raw == raw.trim() && !raw.contains('\\')
            val unambiguous = runCatching { !AMBIGUOUS_PATH.containsMatchIn(java.net.URI(raw).rawPath.orEmpty()) }.getOrDefault(false)
            return url.toString().takeIf { plain && unambiguous }
        }

        private fun originOrNull(raw: String): String? =
            endpointOrNull(raw)?.toHttpUrlOrNull()?.let { "https://${it.host}:${it.port}" }

        private fun requireEndpoint(raw: String, allowed: Set<String>, kind: String) {
            requireAllowed(endpointOrNull(raw)?.let { it in allowed } == true, "the $kind endpoint is not one the policy allows")
        }

        private fun configuredEndpoint(policy: String, field: String, raw: String): String =
            endpointOrNull(raw) ?: error("Invalid connection policy configuration ($policy): every entry of $field must be an exact HTTPS URL")

        /** A resource origin: `https://host[:port]`, no path, no query. */
        private fun configuredOrigin(policy: String, raw: String): String {
            val url = endpointOrNull(raw)?.toHttpUrlOrNull()
            requireConfig(url != null && url.encodedPath == "/" && url.query == null, policy,
                "every resource origin must be https://host[:port], without path or query")
            return "https://${url!!.host}:${url.port}"
        }

        /** A service endpoint: an exact HTTPS URL with a path (an MCP endpoint is not an origin) and no query. */
        private fun configuredServiceEndpoint(policy: String, service: String, raw: String): String {
            val normalized = endpointOrNull(raw)
            val url = normalized?.toHttpUrlOrNull()
            requireConfig(url != null && url.encodedPath != "/" && url.query == null, policy,
                "service endpoint '$service' must be an exact HTTPS URL with a path and no query")
            return normalized!!
        }
    }
}
