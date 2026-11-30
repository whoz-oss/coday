package io.whozoss.agentos.git

import io.whozoss.agentos.authSetting.ApiKeyAuthSetting
import io.whozoss.agentos.authSetting.AuthSetting
import io.whozoss.agentos.authSetting.AuthSettingService
import io.whozoss.agentos.authSetting.BasicAuthAuthSetting
import io.whozoss.agentos.authSetting.BearerTokenAuthSetting
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConfigNotFoundException
import io.whozoss.agentos.git.core.GitCredentials
import mu.KLogging
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Resolves the service account used for the namespace's Git operations.
 *
 * The association names an Auth Setting, and that name follows the ordinary by-name resolution
 * order, the one integrations use: user on this namespace > namespace > user > platform. The only
 * Git-specific question is *for whom* it resolves. A family's operations act for the user who
 * created its root case, so the identity stays the same whichever thread runs them. An operation
 * with no user (the namespace clone, or a family created without one) only sees the shared layers,
 * namespace > platform.
 *
 * An association saved before names existed carries the UUID of a namespace-shared setting. It is
 * still read as it always was, by id and refused unless shared by that namespace, until it is saved
 * again by name.
 *
 * Only static secrets are read (bearer token, API key, basic auth): this resolver never consults a
 * per-user `Credential` row.
 */
@Component
class GitServiceAccountResolver(
    private val authSettingService: AuthSettingService,
    @param:Lazy private val associations: GitRepositoryAssociationService? = null,
) {
    /**
     * @param actingUserId the user the operation acts for, null when it acts for nobody.
     * @throws BadRequestException when the referenced auth setting is missing, out of scope, or of
     *   a kind that cannot authenticate an HTTPS Git remote.
     */
    fun resolve(
        settings: GitRepositorySettings,
        actingUserId: UUID?,
    ): GitCredentials.UsernamePassword {
        // A case family's worktree keeps the base commit and settings captured when it was
        // provisioned, but authenticates with the namespace's current service account. Once the
        // association is removed, it falls back to the account captured in that snapshot.
        val association = associations?.findSettings(settings.namespaceId)
        if (association != null && association.repositoryUrl != settings.repositoryUrl) {
            throw BadRequestException("The workspace repository no longer matches the namespace association")
        }
        val reference = association ?: settings
        val authSetting =
            reference.serviceAuthSettingName
                ?.let { resolveByName(settings.namespaceId, it, actingUserId) }
                ?: resolveById(reference, settings)

        return when (authSetting) {
            // Forges accept "any username + token as password" over HTTPS; the conventional
            // placeholder keeps the token out of the username field of any log a forge keeps.
            is BearerTokenAuthSetting -> credentials(TOKEN_USERNAME, authSetting.token, authSetting)
            is ApiKeyAuthSetting -> credentials(TOKEN_USERNAME, authSetting.apiKey, authSetting)
            is BasicAuthAuthSetting -> credentials(authSetting.username, authSetting.password, authSetting)
            else -> throw BadRequestException(
                "Auth setting '${authSetting.name}' is of type ${authSetting.authType}, which cannot authenticate " +
                    "a Git remote from a background worker: OAuth kinds need an interactive per-user flow. " +
                    "Use a BEARER_TOKEN or BASIC_AUTH setting holding a repository-scoped token.",
            )
        }
    }

    /**
     * The setting named [name], through the layers [actingUserId] sees: all four for a user, the
     * shared ones (namespace, platform) for nobody. Every layer is legitimate here.
     */
    private fun resolveByName(
        namespaceId: UUID,
        name: String,
        actingUserId: UUID?,
    ): AuthSetting =
        when (actingUserId) {
            null ->
                authSettingService.resolveSharedAuthSetting(namespaceId, name)
                    ?: throw BadRequestException(
                        "No shared auth setting named '$name' is defined " +
                            "(layers searched for an operation without a user: namespace, platform)",
                    )
            else ->
                try {
                    authSettingService.resolveAuthSetting(namespaceId, actingUserId, name)
                } catch (e: ConfigNotFoundException) {
                    throw BadRequestException(
                        "No auth setting named '$name' is defined for this namespace or its user " +
                            "(layers searched: user on this namespace, namespace, user, platform)",
                    )
                }
        }

    /** The legacy reference: the setting of that UUID, which must be shared by the namespace. */
    private fun resolveById(
        reference: GitRepositorySettings,
        settings: GitRepositorySettings,
    ): AuthSetting {
        val authSettingId =
            reference.serviceAuthSettingId
                ?: throw BadRequestException("The namespace's Git association references no auth setting")
        val authSetting =
            authSettingService.findById(authSettingId)
                ?: throw BadRequestException(
                    "The service account referenced by this namespace's Git association " +
                        "($authSettingId) does not exist. A deleted or recreated auth setting " +
                        "is not the same identity: re-associate the repository explicitly.",
                )
        assertSharedByNamespace(authSetting, settings)
        return authSetting
    }

    /**
     * A legacy reference by id must be the namespace's own shared setting. A platform-level or
     * user-scoped setting would let an identity from outside the namespace, or a member's personal
     * one, act as its service account.
     */
    private fun assertSharedByNamespace(
        authSetting: AuthSetting,
        settings: GitRepositorySettings,
    ) {
        if (authSetting.userId != null || authSetting.namespaceId != settings.namespaceId) {
            throw BadRequestException(
                "Auth setting ${authSetting.id} is not shared by namespace ${settings.namespaceId} " +
                    "(namespaceId=${authSetting.namespaceId}, userId=${authSetting.userId}). The Git service " +
                    "account must be a namespace-shared setting of that same namespace.",
            )
        }
    }

    private fun credentials(
        username: String,
        secret: String,
        authSetting: AuthSetting,
    ): GitCredentials.UsernamePassword {
        if (secret.isBlank()) {
            throw BadRequestException("Auth setting '${authSetting.name}' holds no secret")
        }
        if (secret.any(Character::isISOControl) || username.any(Character::isISOControl)) {
            throw BadRequestException("Git service account credentials must not contain control characters")
        }
        return GitCredentials.UsernamePassword(username = username, secret = secret)
    }

    companion object : KLogging() {
        /** Conventional placeholder username for token authentication over HTTPS. */
        private const val TOKEN_USERNAME = "x-access-token"
    }
}
