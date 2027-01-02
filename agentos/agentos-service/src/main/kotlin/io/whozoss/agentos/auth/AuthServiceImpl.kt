package io.whozoss.agentos.auth

import io.whozoss.agentos.authSetting.AuthSetting
import io.whozoss.agentos.authSetting.AuthSettingService
import io.whozoss.agentos.credential.CredentialService
import io.whozoss.agentos.sdk.credential.Credential
import java.util.UUID

/**
 * Request-scoped implementation of [AuthService].
 *
 * Created per tool invocation with the resolved (namespaceId, userId) from
 * [io.whozoss.agentos.sdk.tool.ToolContext]. Delegates to the singleton
 * [AuthSettingService] and [CredentialService] for actual data access.
 *
 * Not a Spring bean — instantiated by [AuthServiceFactory].
 */
class AuthServiceImpl(
    private val namespaceId: UUID,
    private val userId: UUID,
    private val authSettingService: AuthSettingService,
    private val credentialService: CredentialService,
) : AuthService {
    override fun resolveAuthSetting(name: String): AuthSetting = authSettingService.resolveAuthSetting(namespaceId, userId, name)

    override fun isPersonalCredential(name: String): Boolean = authSettingService.isPersonalCredential(namespaceId, userId, name)

    override fun resolveCredential(authSettingId: UUID): Credential? = credentialService.resolve(userId, authSettingId)

    override fun storeCredential(credential: Credential): Credential = credentialService.store(credential)

    override fun deleteCredential(authSettingId: UUID): Boolean = credentialService.delete(userId, authSettingId)
}
