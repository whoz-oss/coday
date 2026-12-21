package io.whozoss.agentos.tool

import io.whozoss.agentos.auth.ConnectionPolicyRegistry
import io.whozoss.agentos.auth.ConnectionPolicyRegistry.Companion.deny
import io.whozoss.agentos.auth.ConnectionPolicyRegistry.Companion.requireAllowed
import io.whozoss.agentos.authSetting.AuthSetting
import io.whozoss.agentos.authSetting.AuthSettingService
import io.whozoss.agentos.authSetting.toDataMap
import io.whozoss.agentos.sdk.auth.ConnectionCapability
import io.whozoss.agentos.sdk.auth.CredentialProvider
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.tool.ToolContext
import java.util.UUID

/**
 * The connection an integration uses through its Auth Setting, bound by the host for one tool resolution.
 *
 * Everything a plugin may do with the connection goes through what this binding hands it: the guarded
 * [credentialProvider] and the [capability]. Every access re-resolves the Auth Setting, so a policy or setting change
 * applies to tools already resolved. A governed setting is pinned at resolution: its identity, type and endpoints must
 * stay the same for the life of the tools, or every access is refused.
 *
 * Built only by [ToolResolverService]; never from tool arguments or integration JSON.
 */
internal class GovernedConnection private constructor(
    private val policies: ConnectionPolicyRegistry,
    private val authSettings: AuthSettingService,
    private val namespaceId: UUID,
    private val userId: UUID?,
    private val authSettingName: String,
    private val integrationType: String,
) {
    /** The governed setting as it was at resolution, null when no policy governs it. */
    private var pinned: AuthSetting? = null

    /** The current Auth Setting, refused when a pinned one changed identity, type or endpoints. */
    private fun setting(): AuthSetting {
        val user = userId ?: deny("a governed connection needs an identified user")
        val current = authSettings.resolveAuthSetting(namespaceId, user, authSettingName)
        pinned?.let { base ->
            val old = base.toDataMap()
            val fresh = current.toDataMap()
            requireAllowed(
                current.metadata.id == base.metadata.id && current.authType == base.authType &&
                    ConnectionPolicyRegistry.ENDPOINT_KEYS.all { old[it] == fresh[it] },
                "the Auth Setting changed since the tools were resolved",
            )
        }
        return current
    }

    private fun requireIntegration(): AuthSetting = setting().also { policies.requireIntegration(it, integrationType) }

    /** Wraps the provider of the run: the setting is checked before, the grant after the credential is obtained. */
    private fun guard(provider: CredentialProvider): CredentialProvider = {
        requireIntegration()
        provider()?.also { credential -> policies.requireGrant(setting(), credential, userId!!) }
    }

    /** The audit details of the connection: the pinned setting and the policies that govern it. */
    fun auditDetails(): Map<String, String?> = pinned?.let {
        mapOf("authSettingId" to it.metadata.id.toString(), "policyId" to policies.policyIds(it).sorted().joinToString(","))
    } ?: emptyMap()

    /** The context the plugin receives: the guarded provider and the capability, and nothing of the caller's. */
    fun bind(context: ToolContext, provider: CredentialProvider?): ToolContext {
        val guarded = provider?.let(::guard)
        return context.copy(credentialProvider = guarded, authSettingName = authSettingName, connectionCapability = Capability(guarded))
    }

    private inner class Capability(private val guarded: CredentialProvider?) : ConnectionCapability {
        override fun requireActive() {
            requireIntegration()
        }

        override fun isGoverned(): Boolean = policies.isGoverned(setting())

        override fun allowedServiceScopes(): Map<String, Set<String>> = policies.serviceScopes(setting())

        override fun allowedResourceOrigins(): Set<String> = policies.resourceOrigins(setting())

        override fun allowedServiceEndpoints(): Map<String, String> = policies.serviceEndpoints(setting())

        /**
         * Checks the destination, obtains the credential, then checks again: the setting is the same one, the
         * destination still allowed and the grant valid. A governed connection without a credential is refused.
         */
        override fun authorize(destination: String): Credential? {
            val before = setting()
            policies.requireResource(before, integrationType, destination)
            val credential = guarded?.invoke()
            val after = setting()
            requireAllowed(after.metadata.id == before.metadata.id, "the Auth Setting changed during the call")
            policies.requireResource(after, integrationType, destination)
            if (credential != null) policies.requireGrant(after, credential, userId!!)
            requireAllowed(credential != null || !policies.isGoverned(after), "a governed connection has no credential")
            return credential
        }
    }

    companion object {
        /**
         * Binds the connection of [authSettingName] for [integrationType]. Refused before the plugin is asked for its
         * tools when the policy does not let this integration type use the setting.
         */
        fun open(
            policies: ConnectionPolicyRegistry,
            authSettings: AuthSettingService,
            context: ToolContext,
            authSettingName: String,
            integrationType: String,
        ): GovernedConnection =
            GovernedConnection(policies, authSettings, context.namespaceId, context.userId, authSettingName, integrationType).apply {
                val initial = requireIntegration()
                if (policies.isGoverned(initial)) pinned = initial
            }
    }
}
