package io.whozoss.agentos.sdk.auth

import io.whozoss.agentos.sdk.credential.Credential

/**
 * A [CredentialProvider] that also says whose account the credential is.
 *
 * The service builds the provider of an integration from the auth setting it is bound to, and knows then whether the
 * setting is the user's **own** (user-global or user x namespace scoped, or an OAuth setting whose tokens are stored per
 * user) or a shared one (platform or namespace). That fact is carried here, so that the code deciding who may approve
 * the use of a personal account reads it instead of guessing it from the name of a tool.
 *
 * It is a plain [CredentialProvider] for every plugin: invoking it returns what [supplier] returns.
 *
 * @property userScoped True when the credential is the user's own account.
 */
class ScopedCredentialProvider(
    val userScoped: Boolean,
    private val supplier: CredentialProvider,
) : () -> Credential? {
    override fun invoke(): Credential? = supplier()
}

/** Whether this provider supplies the user's own account: false for a shared one and for a provider that does not say. */
val CredentialProvider.isUserScoped: Boolean get() = (this as? ScopedCredentialProvider)?.userScoped == true
