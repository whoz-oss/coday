package io.whozoss.agentos.plugins.git

import io.whozoss.agentos.git.core.GitCredentials
import io.whozoss.agentos.git.core.GitExecutionProperties
import io.whozoss.agentos.git.core.GitHubApi
import io.whozoss.agentos.git.core.GitHubRepository
import io.whozoss.agentos.sdk.auth.CredentialProvider
import io.whozoss.agentos.sdk.credential.CredentialType
import java.net.HttpURLConnection

/**
 * The identity of the user running the case, as the GIT integration's auth setting provides it, and the
 * agent running the tool.
 *
 * Push and pull requests use this user's own credentials; there is no fallback to another account.
 * Commits are attributed by one rule: the **author** is the run initiator in a case Git workspace (the
 * service injects it, see [CommitAuthor]) or the user running the case elsewhere, and the **committer**
 * is the executing agent. Neither is ever supplied by the model.
 */
internal class GitForgeAccess(
    private val credentialProvider: CredentialProvider?,
    private val userExternalId: String?,
    private val gitHub: GitHubApi,
    /** The agent running the tools, from the runtime's tool context; null when no agent runs them. */
    private val agentName: String? = null,
    /** Domain of the committer email of an agent. */
    private val committerEmailDomain: String = GitExecutionProperties().agentCommitterEmailDomain,
) {
    data class Identity(val name: String, val email: String)

    /** The user's forge credential, used for Git over HTTPS and for the forge API. It masks its secret. */
    fun token(): GitCredentials.UsernamePassword {
        val credential = credentialProvider?.invoke()
            ?: throw GitToolException(
                "No Git credentials are available for you. Bind an auth setting to this GIT integration and " +
                    "authenticate with your own forge account.",
            )
        val data = credential.data
        val (username, secret) = when (credential.credentialType) {
            CredentialType.OAUTH_TOKENS -> TOKEN_USERNAME to data["accessToken"]
            CredentialType.BEARER_TOKEN -> TOKEN_USERNAME to data["token"]
            CredentialType.API_KEY -> TOKEN_USERNAME to data["key"]
            CredentialType.BASIC_AUTH -> (data["username"] ?: TOKEN_USERNAME) to data["password"]
        }
        if (secret.isNullOrBlank() || (secret + username).any(Character::isISOControl)) {
            throw GitToolException("Your Git credentials cannot be used for Git over HTTPS")
        }
        return GitCredentials.UsernamePassword(username, secret)
    }

    /**
     * The commit author. On GitHub it is the account behind the token, with its no-reply address so
     * the commits are attributed to it; elsewhere, the user's identity-provider email.
     */
    fun identity(repositoryUrl: String): Identity {
        if (GitHubRepository.fromRemoteUrl(repositoryUrl) != null) {
            val response = gitHub.get("user", token().secret)
            val user = response.body
            if (response.status != HttpURLConnection.HTTP_OK || user == null) {
                throw GitToolException("GitHub did not return your account (HTTP ${response.status})")
            }
            val login = user.path("login").asText()
            val id = user.path("id").asLong()
            if (login.isBlank() || id <= 0) throw GitToolException("GitHub did not return your account")
            val name = user.path("name").takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() } ?: login
            return Identity(name, "$id+$login@users.noreply.github.com")
        }
        val email = userExternalId?.takeIf { '@' in it && it.none(Character::isISOControl) }
            ?: throw GitToolException("Cannot determine the commit author: your account has no email address")
        return Identity(email, email)
    }

    /**
     * The author of a commit: the run initiator of a workspace, refused when the service could not resolve
     * one, or the user running the case outside a workspace (see [identity]).
     */
    fun author(
        author: CommitAuthor,
        repositoryUrl: String,
    ): Identity =
        when (author) {
            is CommitAuthor.Initiator -> author.identity
                ?: throw GitToolException(
                    "Cannot attribute the commit: the run initiator of this workspace has no usable identity (name and email)",
                )
            CommitAuthor.RunningUser -> identity(repositoryUrl)
        }

    /**
     * The committer of a commit: the agent running the tool, under its own name and an address of the
     * configured agent domain. Refused when no agent runs the tool or its name leaves nothing usable.
     */
    fun committer(): Identity {
        val name = agentName?.let(::withoutCrud)?.filterNot { it.isISOControl() || it == '<' || it == '>' }?.let(::withoutCrud).orEmpty()
        val slug = name.lowercase().replace(NOT_IN_EMAIL, "-").trim('-', '.')
        return when {
            name.isEmpty() || slug.isEmpty() -> throw GitToolException("Cannot attribute the commit: no agent is running this tool")
            else -> Identity(name, "$slug@$committerEmailDomain")
        }
    }

    companion object {
        /** Forges accept any username with a token as password; this one keeps the token out of logs. */
        private const val TOKEN_USERNAME = "x-access-token"

        private val NOT_IN_EMAIL = Regex("[^a-z0-9._-]+")

        /** What Git trims from both ends of a name or an email, besides whitespace and control characters. */
        private const val GIT_CRUD = ".,:;<>\"\\'"

        /** [text] as Git records it: without the crud Git strips from both ends of an identity. */
        private fun withoutCrud(text: String): String = text.trim { it.code <= ' '.code || it in GIT_CRUD }

        /**
         * An identity from a name and an email, or null unless both are present and usable as Git identity:
         * Git's crud is stripped from both ends, then no control character or angle bracket remains, and the
         * email contains an `@` and no whitespace.
         */
        fun identityOrNull(
            name: String?,
            email: String?,
        ): Identity? {
            val cleanName = name?.let(::withoutCrud)?.takeIf { it.isNotEmpty() && it.none(::unsafe) }
            val cleanEmail = email?.let(::withoutCrud)?.takeIf { it.isNotEmpty() && '@' in it && it.none { c -> unsafe(c) || c.isWhitespace() } }
            return if (cleanName != null && cleanEmail != null) Identity(cleanName, cleanEmail) else null
        }

        private fun unsafe(c: Char) = c.isISOControl() || c == '<' || c == '>'
    }
}
