package io.whozoss.factory.ci

/**
 * The GitHub token a run may use, with the identity of the key it comes from.
 *
 * Deliberately NOT a data class: a generated `toString()` would print the token. The key name may appear in
 * messages and evidence, the token never.
 */
class GitHubCredential(
    val keyId: String,
    val keyName: String,
    val token: String,
) {
    override fun toString(): String = "GitHubCredential(keyId=$keyId, keyName=$keyName, token=<redacted>)"
}

/** Outcome of resolving the credential of a workstream. There is no variant that falls back to another source. */
sealed interface GitHubCredentialResolution {
    /** The workstream has a key and its token could be opened. */
    data class Resolved(
        val credential: GitHubCredential,
    ) : GitHubCredentialResolution

    /** No key is assigned to the workstream (never assigned, unassigned or its key was deleted). */
    data class Missing(
        val workstreamId: String,
    ) : GitHubCredentialResolution

    /** A key is assigned but its stored token cannot be decrypted (server encryption key changed?). */
    data class Unreadable(
        val keyId: String,
        val keyName: String,
    ) : GitHubCredentialResolution
}

/**
 * Single place where Run -> Workstream -> Key is resolved. Implementations read the current state on every call
 * (no cache), so a replaced token serves the next operation and a deleted key is never used again.
 */
fun interface GitHubCredentialResolver {
    fun resolve(
        organizationId: String,
        workstreamId: String,
    ): GitHubCredentialResolution
}
