package io.whozoss.agentos.sdk.credential

/**
 * The rule naming the environment variables through which the secret of a bound Auth Setting reaches a process
 * (BASH commands, MCP_STDIO servers). The secret is injected into the process environment, never substituted in a
 * command line or an argument: those are logged and may be echoed, the environment is neither.
 *
 * The variable is named after the Auth Setting (`<NAME>`), so that an integration bound to `GITHUB_TOKEN` gives
 * its process `$GITHUB_TOKEN`:
 * - `<NAME>`: the secret, i.e. the OAuth access token, bearer token, API key or, for a basic-auth setting, the
 *   password (so a process written for a token also works with a forge's username + token setting);
 * - `<NAME>_USERNAME`: the username, basic-auth settings only.
 *
 * Pure rule: it neither resolves a credential nor touches a process. The plugin decides what to do with the
 * [Mapping] (an OAuth setting, for instance, is mapped here but refused by some plugins).
 */
object CredentialEnvironment {
    /** Appended to the Auth Setting name for the username of a basic-auth setting. */
    const val USERNAME_SUFFIX = "_USERNAME"

    private val VALID_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    /**
     * Names an Auth Setting cannot have for its variable, because setting them would change how the shell or
     * the process behaves instead of just carrying a secret: `PATH` would break every command, `BASH_ENV` (or
     * `ENV`) would make a shell source a file named by the secret, `IFS`, `PS4`, `PROMPT_COMMAND`, `SHELLOPTS`
     * and `BASHOPTS` alter how the shell parses or runs, `HOME`, `USER`, `SHELL`, `PWD`, `OLDPWD`, `CDPATH`,
     * `TMPDIR`, `LANG` and `TERM` redirect or reconfigure what commands find and print. Compared case-sensitively
     * and exactly; the prefixes in [RESERVED_PREFIXES] are reserved too.
     */
    val RESERVED_NAMES: Set<String> =
        setOf(
            "PATH", "HOME", "USER", "SHELL", "PWD", "OLDPWD", "IFS", "ENV", "BASH_ENV", "BASHOPTS", "SHELLOPTS",
            "CDPATH", "PS4", "PROMPT_COMMAND", "TMPDIR", "LANG", "TERM",
        )

    /** Prefixes of reserved families: the dynamic loader's (`LD_`, `DYLD_`) and exported bash functions. */
    val RESERVED_PREFIXES: List<String> = listOf("LD_", "DYLD_", "BASH_FUNC_")

    /** The variable holding the username of a basic-auth setting named [name]. */
    fun usernameOf(name: String): String = name + USERNAME_SUFFIX

    /**
     * Why [name] cannot be used as the variable of an Auth Setting, or null when it can. The name of an Auth
     * Setting is not a secret, so the reason may quote it. Check it before invoking a credential provider: a
     * provider may ask the user to authorize.
     */
    fun problemWith(name: String?): String? =
        when {
            name.isNullOrBlank() ->
                "No Auth Setting name was provided by the service, so its credential cannot be passed on."
            !VALID_NAME.matches(name) ->
                "Auth Setting '$name' cannot be used: its name is not a valid environment variable name " +
                    "(letters, digits and underscores, not starting with a digit). Rename the Auth Setting."
            name in RESERVED_NAMES || RESERVED_PREFIXES.any { name.startsWith(it) } ->
                "Auth Setting '$name' cannot be used: its name is reserved. Rename the Auth Setting."
            else -> null
        }

    /** The provider returned no credential for the Auth Setting [name]. */
    fun noCredential(name: String): String =
        "Auth Setting '$name' gave no credential: its secret is empty, " +
            "or it is an OAuth setting whose authorization was not completed."

    /** The credential of type [type] has no usable secret for the Auth Setting [name]. */
    fun noUsableSecret(
        name: String,
        type: CredentialType,
    ): String = "Auth Setting '$name' ($type) carries no usable secret."

    /**
     * Maps the [credential] returned for the Auth Setting [name] (whose name [problemWith] accepted) to the
     * variables to add to the process environment.
     */
    fun variablesOf(
        name: String,
        credential: Credential?,
    ): Mapping {
        if (credential == null) return Mapping.Unusable(noCredential(name))
        val type = credential.credentialType
        val values: Map<String, String> =
            when (type) {
                CredentialType.OAUTH_TOKENS -> token(name, credential, "accessToken")
                CredentialType.BEARER_TOKEN -> token(name, credential, "token")
                CredentialType.API_KEY -> token(name, credential, "key")
                CredentialType.BASIC_AUTH -> basic(name, credential)
            } ?: return Mapping.Unusable(noUsableSecret(name, type))
        return Mapping.Variables(values, secretName = name)
    }

    private fun token(
        name: String,
        credential: Credential,
        key: String,
    ): Map<String, String>? = material(credential, key)?.let { mapOf(name to it) }

    private fun basic(
        name: String,
        credential: Credential,
    ): Map<String, String>? {
        val username = material(credential, "username") ?: return null
        val password = material(credential, "password") ?: return null
        return mapOf(name to password, usernameOf(name) to username)
    }

    private fun material(
        credential: Credential,
        key: String,
    ): String? = credential.data[key]?.takeIf { it.isNotBlank() }

    /** What a credential gives to the environment of a process. `toString` of every variant is redacted. */
    sealed interface Mapping {
        /** The [values] to add to the environment; [secretName] is the one holding the secret. */
        data class Variables(
            val values: Map<String, String>,
            val secretName: String,
        ) : Mapping {
            override fun toString(): String = "Variables(${values.keys.sorted().joinToString()}; values redacted)"
        }

        /** No usable variable could be built; [reason] is safe to surface (it never holds a value). */
        data class Unusable(
            val reason: String,
        ) : Mapping
    }
}
