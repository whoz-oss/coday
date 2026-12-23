package io.whozoss.agentos.plugins.mcp

import io.whozoss.agentos.sdk.credential.CredentialEnvironment
import io.whozoss.agentos.sdk.credential.CredentialType
import io.whozoss.agentos.sdk.tool.ToolContext
import mu.KLogging

/**
 * What the Auth Setting bound to an MCP_STDIO integration adds to the environment of the server process, resolved
 * once per [McpToolProvider.provideTools] because the process needs its environment when it starts.
 * `toString` of every variant is redacted.
 *
 * The variables are named after the Auth Setting by the rule shared with the BASH plugin ([CredentialEnvironment]).
 */
sealed interface McpStdioAuth {
    /** No credential provider on the context (no Auth Setting bound): the process environment is unchanged. */
    data object None : McpStdioAuth

    /** The variables to add to the process environment, the setting winning over `env`. Names only in `toString`. */
    data class Variables(
        val values: Map<String, String>,
    ) : McpStdioAuth {
        override fun toString(): String = "Variables(${values.keys.sorted().joinToString()}; values redacted)"
    }

    /** An Auth Setting is bound but gives no usable credential: no process must be started. [reason] is safe to log. */
    data class Refused(
        val reason: String,
    ) : McpStdioAuth

    companion object : KLogging() {
        /**
         * Resolves the credential bound through [context], for the integration named [configName].
         *
         * The name is checked before the provider is invoked (a provider may ask the user to authorize). An OAuth
         * credential is refused: the token would expire inside a process that is shared and long-lived. A provider
         * that throws is answered as [Refused], the detail staying in the service log.
         */
        fun resolve(
            configName: String?,
            context: ToolContext?,
        ): McpStdioAuth {
            if (context == null) return None
            val provider = context.credentialProvider ?: return None
            val name = context.authSettingName
            CredentialEnvironment.problemWith(name)?.let { return Refused(it) }
            checkNotNull(name)

            val credential =
                try {
                    provider()
                } catch (e: Exception) {
                    // The exception is logged, never put in the reason: it can carry ids or other data.
                    logger.error(e) { "MCP_STDIO integration '$configName': credential resolution failed" }
                    return Refused(
                        "Auth Setting '$name' could not be resolved for this run. Check that a setting with exactly " +
                            "this name (case-sensitive) exists for this namespace, for you, or at platform level. " +
                            "The service log has the detail.",
                    )
                }

            if (credential?.credentialType == CredentialType.OAUTH_TOKENS) {
                return Refused(
                    "Auth Setting '$name' is an OAuth setting, which is not supported for MCP_STDIO: " +
                        "use an API_KEY, BEARER_TOKEN or BASIC_AUTH setting.",
                )
            }
            return when (val mapping = CredentialEnvironment.variablesOf(name, credential)) {
                is CredentialEnvironment.Mapping.Variables -> Variables(mapping.values)
                is CredentialEnvironment.Mapping.Unusable -> Refused(mapping.reason)
            }
        }
    }
}
