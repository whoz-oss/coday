package io.whozoss.agentos.app

import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.RunIntegrationCustomizer
import io.whozoss.agentos.auth.AuthServiceFactory
import io.whozoss.agentos.auth.OAuthFlowService
import io.whozoss.agentos.auth.StaticCredentialFactory
import io.whozoss.agentos.authSetting.AuthSetting
import io.whozoss.agentos.authSetting.AuthType
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.tool.ToolResolverService
import io.whozoss.agentos.user.User
import mu.KLogging
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Runs one integration tool for an app, on behalf of a user, with no agent and no case.
 *
 * Differences with the debug [io.whozoss.agentos.tool.ToolInvokeService]:
 * - only the integration that owns the tool is instantiated (no MCP connection to every server of the
 *   namespace for one call);
 * - the user's credential is resolved **non-interactively**: a stored OAuth token, refreshed when it
 *   expired, or the static secret of a key/token setting. Nobody is there to answer an authorization
 *   question, so a missing credential is returned as [AUTHORIZATION_REQUIRED] instead of a prompt: the
 *   user authorizes once from any agent chat, and every app call after that reuses the stored token.
 *
 * Grants (which app may call which tool, in which namespace) are checked by the caller,
 * [AppToolCallController]; this service only executes.
 */
@Service
class AppToolCallService(
    private val integrationConfigService: IntegrationConfigService,
    private val toolResolverService: ToolResolverService,
    private val authServiceFactory: AuthServiceFactory,
    private val oAuthFlowService: OAuthFlowService,
    private val staticCredentialFactory: StaticCredentialFactory,
    private val caseService: CaseService,
    /** The same per-run adjustments as an agent run in [caseId]'s case (e.g. GIT bound to the family worktree). */
    private val runIntegrationCustomizers: List<RunIntegrationCustomizer> = emptyList(),
) {
    /**
     * @param caseId optional case the call runs in: integrations are adjusted exactly as for an agent run of
     *   that case, so a `GIT` integration works in the case family's worktree. The caller has already been
     *   checked for READ on it; the case must belong to [namespaceId].
     */
    suspend fun call(
        app: String,
        namespaceId: UUID,
        user: User,
        toolName: String,
        payloadJson: String?,
        caseId: UUID? = null,
    ): ToolExecutionResult {
        val integrationName = toolName.substringBefore("__", missingDelimiterValue = "")
        val case =
            caseId?.let { id ->
                caseService.findById(id, false)?.takeIf { it.namespaceId == namespaceId }
                    ?: return failure(TOOL_NOT_AVAILABLE, "No case $id in namespace $namespaceId")
            }
        val runContext = AgentExecutionContext(namespaceId = namespaceId, caseId = case?.id, caseCreatedAt = case?.metadata?.created, userId = user.id)
        val effective =
            try {
                runIntegrationCustomizers.fold(integrationConfigService.findEffective(namespaceId = namespaceId, userId = user.id)) { configs, customizer ->
                    customizer.customize(configs, runContext)
                }
            } catch (e: Exception) {
                // e.g. the case family's worktree is still being prepared or failed.
                return failure(TOOL_NOT_AVAILABLE, "Integrations unavailable for case $caseId: ${e.message}")
            }
        val config =
            integrationName.takeIf { it.isNotBlank() }?.let { name -> effective.firstOrNull { it.name == name } }
                ?: return failure(TOOL_NOT_AVAILABLE, "No integration '$integrationName' in namespace $namespaceId for this user")

        val credential =
            when (val resolved = resolveCredential(config, namespaceId, user.id)) {
                is CredentialResolution.Missing -> return failure(AUTHORIZATION_REQUIRED, resolved.reason)
                is CredentialResolution.Found -> resolved.credential
                CredentialResolution.NotNeeded -> null
            }
        val context =
            ToolContext(
                namespaceId = namespaceId,
                userId = user.id,
                userExternalId = user.externalId,
                caseEvents = emptyList(),
                agentName = "app:$app",
                credentialProvider = credential?.let { found -> { found } },
            )
        val resolution =
            toolResolverService.resolveToolsForRun(
                agentIntegrations = mapOf(config.name to listOf(toolName)),
                context = context,
                allIntegrationConfigs = listOf(config),
                credentialProviderFactory = { _ -> context.credentialProvider },
            )
        val tool =
            resolution.tools.firstOrNull { it.name == toolName }
                ?: return if (config.name in resolution.failedIntegrations) {
                    failure(TOOL_ERROR, "Integration '${config.name}' failed to load (see server logs)")
                } else {
                    failure(TOOL_NOT_AVAILABLE, "Integration '${config.name}' provides no tool '$toolName'")
                }

        logger.info { "[AppToolCall] app=$app user=${user.id} namespace=$namespaceId case=$caseId tool=$toolName" }
        val result =
            try {
                tool.executeWithJson(payloadJson, context)
            } catch (e: Exception) {
                logger.warn(e) { "[AppToolCall] app=$app tool=$toolName threw" }
                return failure(TOOL_ERROR, e.message ?: e.javaClass.simpleName)
            }
        logger.info { "[AppToolCall] app=$app tool=$toolName success=${result.success} errorType=${result.errorType}" }
        return result
    }

    /**
     * Where [app]'s integrations stand for [user] in [namespaceId]: one entry per integration its grants
     * touch, so an app can show "connected / to authorize" and offer a Connect button.
     */
    fun connections(
        app: AppProperties.Registration,
        namespaceId: UUID,
        user: User,
    ): List<AppConnection> {
        val effective = integrationConfigService.findEffective(namespaceId = namespaceId, userId = user.id)
        return app.integrations.map { name ->
            val config = effective.firstOrNull { it.name == name }
            if (config == null) {
                AppConnection(name, status = AppConnection.NOT_CONFIGURED, detail = "No integration '$name' in namespace $namespaceId for this user")
            } else {
                val setting = authSettingOf(config, namespaceId, user.id)
                val base = AppConnection(name, authSettingName = config.authSettingName, authType = setting?.authType?.name)
                when (val resolved = resolveCredential(config, namespaceId, user.id)) {
                    CredentialResolution.NotNeeded -> base.copy(status = AppConnection.NOT_NEEDED)
                    is CredentialResolution.Found ->
                        base.copy(status = AppConnection.CONNECTED, expiresAt = resolved.credential.data["expiresAt"])
                    is CredentialResolution.Missing ->
                        base.copy(
                            status = AppConnection.AUTHORIZATION_REQUIRED,
                            detail = resolved.reason,
                            canAuthorize = setting != null && setting.authType in OAUTH_AUTH_TYPES,
                        )
                }
            }
        }
    }

    /**
     * Starts the OAuth authorization of [integrationName] for [user] and returns the URL to open; the
     * token lands in the user's stored credentials, the same ones agent runs and app calls use.
     */
    suspend fun authorize(
        namespaceId: UUID,
        user: User,
        integrationName: String,
    ): AuthorizationStart {
        val config =
            integrationConfigService.findEffective(namespaceId = namespaceId, userId = user.id).firstOrNull { it.name == integrationName }
                ?: return AuthorizationStart(null, "No integration '$integrationName' in namespace $namespaceId for this user")
        val setting =
            authSettingOf(config, namespaceId, user.id)
                ?: return AuthorizationStart(null, "Integration '$integrationName' has no usable auth setting")
        if (setting.authType !in OAUTH_AUTH_TYPES) {
            return AuthorizationStart(null, "Auth setting '${setting.name}' is ${setting.authType}: nothing to authorize, its secret is configured in AgentOS")
        }
        val url =
            oAuthFlowService.startAuthorization(user.id, setting)
                ?: return AuthorizationStart(
                    null,
                    "The authorization could not start for '${setting.name}' (AGENTOS_OAUTH_REDIRECT_URI set? provider discoverable?)",
                )
        logger.info { "[AppConnection] authorization started user=${user.id} integration=$integrationName" }
        return AuthorizationStart(url, null)
    }

    /** The tools of [integrationName] that [app] may call, with their input schemas, as the provider exposes them. */
    fun tools(
        app: AppProperties.Registration,
        namespaceId: UUID,
        user: User,
        integrationName: String,
    ): List<AppToolDescription> {
        val config =
            integrationConfigService.findEffective(namespaceId = namespaceId, userId = user.id).firstOrNull { it.name == integrationName }
                ?: return emptyList()
        val credential = (resolveCredential(config, namespaceId, user.id) as? CredentialResolution.Found)?.credential
        val context =
            ToolContext(
                namespaceId = namespaceId,
                userId = user.id,
                userExternalId = user.externalId,
                caseEvents = emptyList(),
                agentName = "app:${app.name}",
                credentialProvider = credential?.let { found -> { found } },
            )
        return toolResolverService
            .resolveToolsForRun(
                agentIntegrations = mapOf(config.name to null),
                context = context,
                allIntegrationConfigs = listOf(config),
                credentialProviderFactory = { _ -> context.credentialProvider },
            ).tools
            .filter { app.grants(it.name) }
            .map { AppToolDescription(it.name, it.description, it.inputSchema) }
    }

    private fun authSettingOf(
        config: IntegrationConfig,
        namespaceId: UUID,
        userId: UUID,
    ): AuthSetting? {
        val settingName = config.authSettingName?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { authServiceFactory.create(namespaceId, userId).resolveAuthSetting(settingName) }.getOrNull()
    }

    private sealed interface CredentialResolution {
        data object NotNeeded : CredentialResolution

        data class Found(val credential: Credential) : CredentialResolution

        data class Missing(val reason: String) : CredentialResolution
    }

    private fun resolveCredential(
        config: IntegrationConfig,
        namespaceId: UUID,
        userId: UUID,
    ): CredentialResolution {
        val settingName = config.authSettingName?.takeIf { it.isNotBlank() } ?: return CredentialResolution.NotNeeded
        val authService = authServiceFactory.create(namespaceId, userId)
        val setting =
            runCatching { authService.resolveAuthSetting(settingName) }.getOrElse {
                return CredentialResolution.Missing("Auth setting '$settingName' of integration '${config.name}' not found")
            }
        val credential =
            if (setting.authType in OAUTH_AUTH_TYPES) {
                oAuthFlowService.resolveStoredOAuthCredential(userId, setting)
            } else {
                authService.resolveCredential(setting.metadata.id) ?: staticCredentialFactory.fromAuthSetting(userId, setting)
            }
        return credential?.let { CredentialResolution.Found(it) }
            ?: CredentialResolution.Missing(
                "No usable '$settingName' credential for this user: authorize integration '${config.name}' once (the app's Connect " +
                    "button or an agent chat in this namespace), later calls reuse (and refresh) the stored token",
            )
    }

    private fun failure(
        type: String,
        message: String,
    ) = ToolExecutionResult(output = message, success = false, errorType = type, errorMessage = message)

    companion object : KLogging() {
        const val TOOL_NOT_AVAILABLE = "TOOL_NOT_AVAILABLE"
        const val AUTHORIZATION_REQUIRED = "AUTHORIZATION_REQUIRED"
        const val TOOL_ERROR = "TOOL_ERROR"

        private val OAUTH_AUTH_TYPES =
            setOf(
                AuthType.OAUTH_DISCOVERABLE,
                AuthType.OAUTH_REGISTERED,
                AuthType.OAUTH_CUSTOM,
                AuthType.OAUTH_MCP_DISCOVERABLE,
            )
    }
}

/** One integration an app depends on, as seen by the calling user. */
data class AppConnection(
    val integration: String,
    val status: String = NOT_CONFIGURED,
    val authSettingName: String? = null,
    val authType: String? = null,
    /** Whether the Connect button can start an OAuth authorization for it. */
    val canAuthorize: Boolean = false,
    /** Expiry of the stored access token when known (it is refreshed on use). */
    val expiresAt: String? = null,
    val detail: String? = null,
) {
    companion object {
        const val CONNECTED = "CONNECTED"
        const val AUTHORIZATION_REQUIRED = "AUTHORIZATION_REQUIRED"
        const val NOT_NEEDED = "NOT_NEEDED"
        const val NOT_CONFIGURED = "NOT_CONFIGURED"
    }
}

data class AuthorizationStart(val authorizationUrl: String?, val error: String?)

data class AppToolDescription(val name: String, val description: String, val inputSchema: String)
