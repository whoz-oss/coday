package io.whozoss.agentos.auth

import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import io.whozoss.agentos.authSetting.AuthSetting
import io.whozoss.agentos.authSetting.AuthSettingService
import io.whozoss.agentos.authSetting.toDataMap
import io.whozoss.agentos.authSetting.OAuthCustomAuthSetting
import io.whozoss.agentos.authSetting.OAuthDiscoverableAuthSetting
import io.whozoss.agentos.authSetting.OAuthMcpDiscoverableAuthSetting
import io.whozoss.agentos.authSetting.OAuthRegisteredAuthSetting
import io.whozoss.agentos.credential.CredentialService
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.credential.CredentialType
import io.whozoss.agentos.sdk.entity.EntityMetadata
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mu.KLogging
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.springframework.stereotype.Service
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@Service
class OAuthFlowService(
    private val pendingRegistry: OAuthPendingRegistry,
    private val credentialService: CredentialService,
    private val httpClient: OkHttpClient,
    private val objectMapper: ObjectMapper,
    private val config: OAuthConfigProperties,
    /** Required: the OAuth flow of a governed setting is always judged against the policies, never skipped. */
    private val connectionPolicies: ConnectionPolicyRegistry,
    /** Required: a governed setting is re-read before each step, so a change made during the flow is refused. */
    private val authSettingService: AuthSettingService,
) {
    private val redirectUri: String get() = config.redirectUri

    /** Runs the flows started without a case (see [startInteractiveConnection]); they outlive the request that started them. */
    private val connectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun resolveOAuthCredential(
        userId: UUID,
        authSetting: AuthSetting,
        namespaceId: UUID,
        caseId: UUID,
        agentId: UUID,
        agentName: String,
        emitEvent: (CaseEvent) -> CaseEvent,
    ): Credential? = resolveCredential(userId, authSetting, namespaceId, caseId, agentId, agentName, emitEvent)

    private suspend fun resolveCredential(
        userId: UUID,
        authSetting: AuthSetting,
        namespaceId: UUID,
        caseId: UUID,
        agentId: UUID,
        agentName: String,
        emitEvent: (CaseEvent) -> CaseEvent,
    ): Credential? {
        requireCurrent(authSetting, userId, namespaceId)
        connectionPolicies.requireSetting(authSetting)
        val authSettingId = authSetting.metadata.id
        logger.debug { "[OAuth] resolveOAuthCredential: authSetting=${authSetting.name} (${authSetting.authType}), userId=$userId" }

        val existing = credentialService.resolve(userId, authSettingId)
        if (existing != null) connectionPolicies.requireGrant(authSetting, existing, userId)
        if (existing != null && !isExpired(existing)) {
            logger.debug { "[OAuth] resolveOAuthCredential: returning existing valid credential for ${authSetting.name}" }
            requireCurrent(authSetting, userId, namespaceId)
            return existing
        }

        if (existing != null) {
            logger.debug { "[OAuth] resolveOAuthCredential: existing credential expired for ${authSetting.name}, attempting refresh" }
            val refreshToken = existing.data["refreshToken"]?.takeIf { it.isNotBlank() }
            if (refreshToken != null) {
                val endpoints = resolveEndpoints(authSetting)
                if (endpoints == null) {
                    logger.warn {
                        "[OAuth] resolveOAuthCredential: endpoint resolution failed for ${authSetting.name}, cannot refresh — falling through to interactive flow"
                    }
                } else {
                    // For MCP discoverable, check for stored dynamic client credentials
                    val (effectiveClientId, effectiveClientSecret) = resolveClientCredentials(authSetting, existing)
                    requireCurrent(authSetting, userId, namespaceId)
                    val refreshed = refreshAccessToken(endpoints.tokenEndpoint, refreshToken, effectiveClientId, effectiveClientSecret, policyClient(authSetting))
                    if (refreshed != null) {
                        logger.debug { "[OAuth] resolveOAuthCredential: token refreshed successfully for ${authSetting.name}" }
                        val dynamicInfo = extractDynamicClientInfo(existing)
                        // A refresh response may omit the refresh token (Google always does): the current one
                        // stays valid and is kept, otherwise the next expiry would ask the user again.
                        val kept = refreshed.copy(
                            refreshToken = refreshed.refreshToken ?: refreshToken,
                            // The validated row supplies this exact refresh grant; omitted scope means unchanged.
                            // Never substitute requested configuration or preserve an unvalidated grant.
                            scope = if (connectionPolicies.isGoverned(authSetting) && refreshed.scope == null) existing.data["scope"] else refreshed.scope,
                        )
                        val replacement = buildCredential(userId, authSettingId, kept, dynamicInfo)
                        requireCurrent(authSetting, userId, namespaceId)
                        connectionPolicies.requireGrant(authSetting, replacement, userId)
                        val stored = credentialService.store(replacement)
                        requireCurrent(authSetting, userId, namespaceId)
                        connectionPolicies.requireGrant(authSetting, stored, userId)
                        return stored
                    } else {
                        logger.warn {
                            "[OAuth] resolveOAuthCredential: token refresh failed for ${authSetting.name}, falling through to interactive flow"
                        }
                    }
                }
            } else {
                logger.debug {
                    "[OAuth] resolveOAuthCredential: no refresh token for ${authSetting.name}, falling through to interactive flow"
                }
            }
        } else {
            logger.debug { "[OAuth] resolveOAuthCredential: no existing credential for ${authSetting.name}" }
        }

        requireCurrent(authSetting, userId, namespaceId)
        return runInteractiveFlow(userId, authSetting, namespaceId, caseId, agentId, agentName, emitEvent)
    }

    /** Whether an interactive authorization can run at all: it needs the redirect URI the provider calls back. */
    fun isInteractiveAvailable(): Boolean = redirectUri.isNotBlank()

    /**
     * The user's stored connection to [authSettingId] when it can still serve a run: its access token is
     * valid, or expired but refreshable. Null otherwise, which is where a run would ask for an authorization.
     */
    fun findUsableCredential(
        userId: UUID,
        authSettingId: UUID,
    ): Credential? =
        credentialService
            .resolve(userId, authSettingId)
            ?.takeIf { !isExpired(it) || !it.data["refreshToken"].isNullOrBlank() }

    /**
     * Starts an authorization for [userId] outside any case and returns the URL the user must open.
     *
     * The flow then goes on in the background exactly as one started by an agent: the popup hands the code
     * to `/api/oauth/callback`, which unblocks the flow, which exchanges it and stores the credential
     * (replacing the previous one, so an abandoned reconnection leaves the existing connection untouched).
     * The caller learns the outcome by reading the connection state, not from this call.
     *
     * @return the authorization URL, or null when the flow could not start (endpoints not resolvable, dynamic
     *   registration refused...): the cause is in the logs.
     */
    suspend fun startInteractiveConnection(
        userId: UUID,
        authSetting: AuthSetting,
        namespaceId: UUID? = null,
    ): String? {
        // Null intentionally means the raw row; base provenance is not the resolution context.
        requireCurrent(authSetting, userId, namespaceId)
        connectionPolicies.requireSetting(authSetting)
        val authorizationUrl = CompletableDeferred<String?>()
        connectScope.launch {
            try {
                runInteractiveFlowCore(userId, authSetting, namespaceId = namespaceId) { authorizationUrl.complete(it) }
                // A flow that ended before announcing any URL failed to start: release the caller.
                authorizationUrl.complete(null)
            } catch (e: CancellationException) {
                authorizationUrl.complete(null)
                throw e
            } catch (e: Exception) {
                logger.error("[OAuth] Connection flow failed for ${authSetting.name}", e)
                authorizationUrl.complete(null)
            }
        }
        return authorizationUrl.await()
    }

    @PreDestroy
    fun shutdown() {
        connectScope.cancel()
    }

    private suspend fun runInteractiveFlow(
        userId: UUID,
        authSetting: AuthSetting,
        namespaceId: UUID,
        caseId: UUID,
        agentId: UUID,
        agentName: String,
        emitEvent: (CaseEvent) -> CaseEvent,
    ): Credential? =
        runInteractiveFlowCore(userId, authSetting, namespaceId) { authorizationUrl ->
            emitEvent(
                QuestionEvent(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    agentId = agentId,
                    agentName = agentName,
                    question = authorizationUrl,
                    options = null,
                    questionType = QuestionType.OAUTH_AUTHORIZE,
                ),
            )
        }

    /**
     * The interactive authorization itself, whoever started it. [announce] is handed the authorization URL
     * once the flow is registered and waiting for the code: an agent run puts it in a [QuestionEvent], a
     * direct connection returns it to the caller.
     */
    private suspend fun runInteractiveFlowCore(
        userId: UUID,
        authSetting: AuthSetting,
        namespaceId: UUID?,
        announce: (String) -> Unit,
    ): Credential? {
        connectionPolicies.requireSetting(authSetting)
        logger.debug { "[OAuth] runInteractiveFlow: starting for ${authSetting.name}, userId=$userId" }

        if (redirectUri.isBlank()) {
            logger.warn {
                "[OAuth] runInteractiveFlow: redirectUri is blank, OAuth interactive flows disabled. Set AGENTOS_OAUTH_REDIRECT_URI."
            }
            return null
        }

        val endpoints = resolveEndpoints(authSetting)
        if (endpoints == null) {
            logger.warn { "[OAuth] runInteractiveFlow: endpoint resolution failed for ${authSetting.name}" }
            return null
        }

        val authSettingId = authSetting.metadata.id

        // Resolve client credentials — may trigger dynamic registration for MCP discoverable
        val existing = credentialService.resolve(userId, authSettingId)
        var dynamicClientInfo: DynamicClientInfo? = extractDynamicClientInfo(existing)
        val effectiveClientId: String
        val effectiveClientSecret: String

        if (authSetting is OAuthMcpDiscoverableAuthSetting && authSetting.clientId.isBlank()) {
            // Dynamic registration needed
            if (dynamicClientInfo == null && endpoints.registrationEndpoint != null) {
                dynamicClientInfo =
                    registerDynamicClient(
                        registrationEndpoint = endpoints.registrationEndpoint,
                        redirectUri = redirectUri,
                        clientName = authSetting.name,
                        client = policyClient(authSetting),
                    )
                if (dynamicClientInfo == null) {
                    logger.error { "[OAuth] Dynamic client registration failed for ${authSetting.name}" }
                    return null
                }
            }
            effectiveClientId = dynamicClientInfo?.clientId ?: ""
            effectiveClientSecret = dynamicClientInfo?.clientSecret ?: ""
            if (effectiveClientId.isBlank()) {
                logger.warn {
                    "[OAuth] runInteractiveFlow: no client ID available for ${authSetting.name} (dynamic registration not available or failed)"
                }
                return null
            }
        } else {
            effectiveClientId = clientIdOf(authSetting)
            effectiveClientSecret = clientSecretOf(authSetting)
        }

        val pkce = generatePkce()
        val state = UUID.randomUUID().toString()
        val authorizationUrl =
            buildAuthorizationUrl(
                authorizationEndpoint = endpoints.authorizationEndpoint,
                clientId = effectiveClientId,
                redirectUri = redirectUri,
                state = state,
                codeChallenge = pkce.codeChallenge,
                scopes = scopesOf(authSetting),
                resource = endpoints.resource,
            )
        val future = pendingRegistry.register(state, userId)
        announce(authorizationUrl)
        logger.info { "[OAuth] Interactive flow started for user=$userId state=$state" }

        val code: String? =
            withContext(Dispatchers.IO) {
                try {
                    future.get(config.flowTimeoutMinutes, TimeUnit.MINUTES)
                } catch (
                    e: TimeoutException,
                ) {
                    pendingRegistry.cancel(state)
                    null
                } catch (
                    e: CancellationException,
                ) {
                    null
                } catch (e: Exception) {
                    logger.error("[OAuth] Error waiting for callback", e)
                    null
                }
            }
        if (code == null) {
            logger.warn { "[OAuth] runInteractiveFlow: no authorization code received for ${authSetting.name} (timeout or cancellation)" }
            return null
        }

        requireCurrent(authSetting, userId, namespaceId)
        val tokenResponse =
            exchangeCodeForTokens(endpoints.tokenEndpoint, code, effectiveClientId, effectiveClientSecret, redirectUri, pkce.codeVerifier, policyClient(authSetting))
        if (tokenResponse == null) {
            logger.warn { "[OAuth] runInteractiveFlow: token exchange failed for ${authSetting.name}" }
            return null
        }

        val candidate = buildCredential(userId, authSettingId, tokenResponse, dynamicClientInfo)
        requireCurrent(authSetting, userId, namespaceId)
        connectionPolicies.requireGrant(authSetting, candidate, userId)
        val credential = credentialService.store(candidate)
        requireCurrent(authSetting, userId, namespaceId)
        connectionPolicies.requireGrant(authSetting, credential, userId)
        logger.info { "[OAuth] runInteractiveFlow: credential obtained and stored for ${authSetting.name}" }
        return credential
    }

    private fun resolveEndpoints(authSetting: AuthSetting): OAuthEndpoints? =
        when (authSetting) {
            is OAuthDiscoverableAuthSetting -> discoverEndpoints(authSetting.discoveryUrl, policyClient(authSetting))
            is OAuthRegisteredAuthSetting -> OAuthEndpoints(authSetting.authorizationUrl, authSetting.tokenUrl)
            is OAuthCustomAuthSetting -> OAuthEndpoints(authSetting.authorizationUrl, authSetting.tokenUrl)
            is OAuthMcpDiscoverableAuthSetting -> discoverMcpEndpoints(authSetting.resourceUrl)
            else -> null
        }?.also { endpoints ->
            // A setting outside a provider's policy never uses that provider's endpoints, even when a third-party
            // discovery document names them. No-op for a governed setting.
            connectionPolicies.requireEndpointOwner(authSetting, endpoints.authorizationEndpoint)
            connectionPolicies.requireEndpointOwner(authSetting, endpoints.tokenEndpoint)
            endpoints.registrationEndpoint?.let { connectionPolicies.requireEndpointOwner(authSetting, it) }
            connectionPolicies.requireEndpoint(authSetting, "authorization", endpoints.authorizationEndpoint)
            connectionPolicies.requireEndpoint(authSetting, "token", endpoints.tokenEndpoint)
            endpoints.registrationEndpoint?.let { connectionPolicies.requireEndpoint(authSetting, "registration", it) }
        }

    private fun requireCurrent(setting: AuthSetting, user: UUID, namespace: UUID?) {
        if (connectionPolicies.isGoverned(setting)) {
            val current = when (namespace) {
                null -> authSettingService.findById(setting.metadata.id)
                else -> authSettingService.resolveAuthSetting(namespace, user, setting.name)
            }
            ConnectionPolicyRegistry.requireAllowed(
                current != null && current.metadata.id == setting.metadata.id && current.authType == setting.authType &&
                    current.toDataMap() == setting.toDataMap(),
                "the Auth Setting changed during the OAuth flow",
            )
            connectionPolicies.requireSetting(current!!)
        }
    }

    private fun policyClient(setting: AuthSetting): OkHttpClient = when {
        connectionPolicies.isGoverned(setting) -> governedClient(setting)
        !connectionPolicies.hasProviderDomains() -> httpClient
        // Not governed: redirects stay allowed, but a network interceptor sees every hop. A 307/308 keeps POST and its
        // body, so a third-party token endpoint redirecting to a provider would have AgentOS send the code there itself.
        else -> httpClient.newBuilder().addNetworkInterceptor { chain ->
            connectionPolicies.requireEndpointOwner(setting, chain.request().url.toString())
            chain.proceed(chain.request())
        }.build()
    }

    private fun governedClient(setting: AuthSetting): OkHttpClient =
        httpClient.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(20, TimeUnit.SECONDS).addInterceptor { chain ->
                val url = chain.request().url.toString()
                val kind = when (chain.request().method) { "GET" -> "discovery"; else -> "token" }
                connectionPolicies.requireEndpoint(setting, kind, url)
                chain.proceed(chain.request())
            }.build()

    private fun discoverEndpoints(discoveryUrl: String, client: OkHttpClient): OAuthEndpoints? =
        try {
            client
                .newCall(
                    Request
                        .Builder()
                        .url(discoveryUrl)
                        .get()
                        .build(),
                ).execute()
                .use { response ->
                    if (!response.isSuccessful) {
                        logger.error { "[OAuth] Discovery HTTP ${response.code}" }
                        return null
                    }
                    val body = response.body?.string() ?: return null
                    val json = objectMapper.readTree(body)
                    val auth = json["authorization_endpoint"]?.asText()?.takeIf { it.isNotBlank() } ?: return null
                    val token = json["token_endpoint"]?.asText()?.takeIf { it.isNotBlank() } ?: return null
                    OAuthEndpoints(auth, token)
                }
        } catch (e: Exception) {
            logger.error("[OAuth] Discovery failed", e)
            null
        }

    private fun discoverMcpEndpoints(resourceUrl: String): OAuthEndpoints? {
        return try {
            logger.debug { "[OAuth] discoverMcpEndpoints: starting discovery for $resourceUrl" }

            val resourceUri = java.net.URI.create(resourceUrl)
            val origin = "${resourceUri.scheme}://${resourceUri.authority}"
            val path = resourceUri.path.takeIf { it.isNotBlank() && it != "/" } ?: ""

            var authServerUrl: String? = null
            var resource: String? = null

            // Step 1: RFC 9728 — Protected Resource Metadata (optional, may not be implemented)
            val protectedResourceMetadataUrl = "$origin/.well-known/oauth-protected-resource$path"
            logger.debug { "[OAuth] discoverMcpEndpoints: fetching PRM from $protectedResourceMetadataUrl" }
            val protectedResourceMetadataJson = fetchJson(protectedResourceMetadataUrl)
            if (protectedResourceMetadataJson != null) {
                authServerUrl =
                    protectedResourceMetadataJson["authorization_servers"]
                        ?.firstOrNull()
                        ?.asText()
                        ?.takeIf { it.isNotBlank() }
                resource = protectedResourceMetadataJson["resource"]?.asText()?.takeIf { it.isNotBlank() }
                if (authServerUrl != null) {
                    logger.debug { "[OAuth] discoverMcpEndpoints: PRM resolved authorization server = $authServerUrl" }
                } else {
                    logger.warn { "[OAuth] discoverMcpEndpoints: PRM response had no authorization_servers" }
                }
            } else {
                logger.info {
                    "[OAuth] discoverMcpEndpoints: PRM not available at $protectedResourceMetadataUrl (RFC 9728 not implemented), falling back to direct ASM discovery"
                }
            }

            // Step 2: RFC 8414 — Authorization Server Metadata
            // If PRM gave us an auth server URL, use it. Otherwise fall back to the resource origin.
            val authorizationServerMetadata: String
            val authorizationServerMetadataPath: String
            if (authServerUrl != null) {
                val asUri = java.net.URI.create(authServerUrl)
                authorizationServerMetadata = "${asUri.scheme}://${asUri.authority}"
                authorizationServerMetadataPath = asUri.path.takeIf { it.isNotBlank() && it != "/" } ?: ""
            } else {
                // Fallback: try ASM directly on the resource origin (no path suffix)
                authorizationServerMetadata = origin
                authorizationServerMetadataPath = ""
            }
            val authorizationServerMetadataUrl = "$authorizationServerMetadata/.well-known/oauth-authorization-server$authorizationServerMetadataPath"
            logger.debug { "[OAuth] discoverMcpEndpoints: fetching ASM from $authorizationServerMetadataUrl" }

            val authorizationServerMetadataJson = fetchJson(authorizationServerMetadataUrl)
            if (authorizationServerMetadataJson == null) {
                logger.warn { "[OAuth] discoverMcpEndpoints: ASM fetch failed for $authorizationServerMetadataUrl" }
                return null
            }

            val authEndpoint = authorizationServerMetadataJson["authorization_endpoint"]?.asText()?.takeIf { it.isNotBlank() }
            val tokenEndpoint = authorizationServerMetadataJson["token_endpoint"]?.asText()?.takeIf { it.isNotBlank() }
            if (authEndpoint == null || tokenEndpoint == null) {
                logger.warn {
                    "[OAuth] discoverMcpEndpoints: ASM response missing required endpoints (auth=$authEndpoint, token=$tokenEndpoint)"
                }
                return null
            }
            val registrationEndpoint = authorizationServerMetadataJson["registration_endpoint"]?.asText()?.takeIf { it.isNotBlank() }
            logger.debug {
                "[OAuth] discoverMcpEndpoints: resolved auth=$authEndpoint token=$tokenEndpoint registration=${registrationEndpoint ?: "(none)"}"
            }

            OAuthEndpoints(
                authorizationEndpoint = authEndpoint,
                tokenEndpoint = tokenEndpoint,
                registrationEndpoint = registrationEndpoint,
                resource = resource,
            )
        } catch (e: Exception) {
            logger.error("[OAuth] MCP discovery failed for $resourceUrl", e)
            null
        }
    }

    private fun fetchJson(url: String, client: OkHttpClient = httpClient): JsonNode? =
        try {
            client
                .newCall(
                    Request
                        .Builder()
                        .url(url)
                        .get()
                        .build(),
                ).execute()
                .use { response ->
                    if (!response.isSuccessful) {
                        logger.error { "[OAuth] Fetch $url HTTP ${response.code}" }
                        return null
                    }
                    val body = response.body?.string() ?: return null
                    objectMapper.readTree(body)
                }
        } catch (e: Exception) {
            logger.error("[OAuth] Fetch failed: $url", e)
            null
        }

    private fun registerDynamicClient(
        registrationEndpoint: String,
        redirectUri: String,
        clientName: String,
        client: OkHttpClient,
    ): DynamicClientInfo? =
        try {
            val requestBody =
                objectMapper.writeValueAsString(
                    mapOf(
                        "client_name" to clientName,
                        "redirect_uris" to listOf(redirectUri),
                        "grant_types" to listOf("authorization_code", "refresh_token"),
                        "response_types" to listOf("code"),
                        "token_endpoint_auth_method" to "client_secret_post",
                    ),
                )
            val mediaType = "application/json".toMediaType()
            val body = requestBody.toRequestBody(mediaType)
            client
                .newCall(
                    Request
                        .Builder()
                        .url(registrationEndpoint)
                        .post(body)
                        .build(),
                ).execute()
                .use { response ->
                    if (!response.isSuccessful) {
                        logger.error { "[OAuth] Dynamic registration HTTP ${response.code}" }
                        return null
                    }
                    val json = objectMapper.readTree(response.body?.string() ?: return null)
                    val clientId = json["client_id"]?.asText()?.takeIf { it.isNotBlank() } ?: return null
                    val clientSecret = json["client_secret"]?.asText()?.takeIf { it.isNotBlank() } ?: ""
                    DynamicClientInfo(clientId, clientSecret)
                }
        } catch (e: Exception) {
            logger.error("[OAuth] Dynamic registration failed", e)
            null
        }

    private fun extractDynamicClientInfo(credential: Credential?): DynamicClientInfo? {
        val clientId = credential?.data?.get("dynamicClientId")?.takeIf { it.isNotBlank() } ?: return null
        val clientSecret = credential.data["dynamicClientSecret"] ?: ""
        return DynamicClientInfo(clientId, clientSecret)
    }

    /**
     * Resolve the effective client ID and secret for token refresh.
     * For MCP discoverable with empty clientId, checks stored dynamic client credentials.
     */
    private fun resolveClientCredentials(
        authSetting: AuthSetting,
        existing: Credential,
    ): Pair<String, String> {
        if (authSetting is OAuthMcpDiscoverableAuthSetting && authSetting.clientId.isBlank()) {
            val dynamic = extractDynamicClientInfo(existing)
            if (dynamic != null) return Pair(dynamic.clientId, dynamic.clientSecret)
        }
        return Pair(clientIdOf(authSetting), clientSecretOf(authSetting))
    }

    private fun exchangeCodeForTokens(
        tokenEndpoint: String,
        code: String,
        clientId: String,
        clientSecret: String,
        redirectUri: String,
        codeVerifier: String,
        client: OkHttpClient,
    ): TokenResponse? =
        try {
            val body =
                FormBody
                    .Builder()
                    .add(
                        "grant_type",
                        "authorization_code",
                    ).add(
                        "code",
                        code,
                    ).add(
                        "redirect_uri",
                        redirectUri,
                    ).add("client_id", clientId)
                    .apply { if (clientSecret.isNotBlank()) add("client_secret", clientSecret) }
                    .add("code_verifier", codeVerifier)
                    .build()
            client
                .newCall(
                    Request
                        .Builder()
                        .url(tokenEndpoint)
                        .post(body)
                        .build(),
                ).execute()
                .use {
                    parseTokenResponse(it, "code exchange")
                }
        } catch (e: Exception) {
            logger.error("[OAuth] Token exchange failed", e)
            null
        }

    private fun refreshAccessToken(
        tokenEndpoint: String,
        refreshToken: String,
        clientId: String,
        clientSecret: String,
        client: OkHttpClient,
    ): TokenResponse? =
        try {
            val body =
                FormBody
                    .Builder()
                    .add(
                        "grant_type",
                        "refresh_token",
                    ).add("refresh_token", refreshToken)
                    .add("client_id", clientId)
                    .apply { if (clientSecret.isNotBlank()) add("client_secret", clientSecret) }
                    .build()
            client
                .newCall(
                    Request
                        .Builder()
                        .url(tokenEndpoint)
                        .post(body)
                        .build(),
                ).execute()
                .use {
                    parseTokenResponse(it, "token refresh")
                }
        } catch (e: Exception) {
            logger.error("[OAuth] Token refresh failed", e)
            null
        }

    private fun parseTokenResponse(
        response: okhttp3.Response,
        operation: String,
    ): TokenResponse? {
        if (!response.isSuccessful) {
            logger.error { "[OAuth] $operation HTTP ${response.code}" }
            return null
        }
        val body = response.body?.string() ?: return null
        return try {
            val json = objectMapper.readTree(body)
            val accessToken = json["access_token"]?.asText()?.takeIf { it.isNotBlank() } ?: return null
            TokenResponse(
                accessToken,
                json["refresh_token"]?.asText()?.takeIf {
                    it.isNotBlank()
                },
                json["expires_in"]?.asLong(),
                json["token_type"]?.asText(),
                if (json.has("scope")) json["scope"].takeUnless { it.isNull }?.asText() ?: "" else null,
            )
        } catch (e: Exception) {
            logger.error("[OAuth] Parse failed", e)
            null
        }
    }

    internal fun generatePkce(): PkceParams {
        val randomBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val codeVerifier = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes)
        val digest = MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray(Charsets.US_ASCII))
        val codeChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return PkceParams(codeVerifier, codeChallenge)
    }

    private fun buildAuthorizationUrl(
        authorizationEndpoint: String,
        clientId: String,
        redirectUri: String,
        state: String,
        codeChallenge: String,
        scopes: String?,
        resource: String? = null,
    ): String {
        val params =
            buildList {
                add("response_type=code")
                add("client_id=${encodeUtf8(clientId)}")
                add("redirect_uri=${encodeUtf8(redirectUri)}")
                add("state=${encodeUtf8(state)}")
                add("code_challenge=${encodeUtf8(codeChallenge)}")
                add("code_challenge_method=S256")
                if (!scopes.isNullOrBlank()) add("scope=${encodeUtf8(scopes)}")
                if (!resource.isNullOrBlank()) add("resource=${encodeUtf8(resource)}")
                // Google only returns a refresh token for offline access; other servers must ignore an
                // unknown parameter (RFC 6749, section 3.1), and without a refresh token the user is asked
                // again once the access token expires. An endpoint that already sets it keeps its own value:
                // a parameter must not be sent twice.
                if (ACCESS_TYPE !in queryNamesOf(authorizationEndpoint)) add("$ACCESS_TYPE=offline")
            }
        val separator = if (authorizationEndpoint.contains('?')) "&" else "?"
        return "$authorizationEndpoint$separator${params.joinToString("&")}"
    }

    private fun encodeUtf8(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun queryNamesOf(url: String): Set<String> =
        url.substringAfter('?', "").substringBefore('#').split('&').map { it.substringBefore('=') }.toSet()

    internal fun isExpired(credential: Credential): Boolean {
        val expiration = credential.data["expiresAt"] ?: return true
        return try {
            Instant.now().isAfter(Instant.parse(expiration).minusSeconds(60))
        } catch (e: Exception) {
            true
        }
    }

    private fun buildCredential(
        userId: UUID,
        authSettingId: UUID,
        tokenResponse: TokenResponse,
        dynamicClientInfo: DynamicClientInfo? = null,
    ): Credential {
        val data =
            buildMap {
                put("accessToken", tokenResponse.accessToken)
                put("refreshToken", tokenResponse.refreshToken ?: "")
                put("expiresAt", Instant.now().plusSeconds(tokenResponse.expiresIn ?: 3600L).toString())
                put("tokenType", tokenResponse.tokenType ?: "Bearer")
                put("scope", tokenResponse.scope ?: "")
                if (dynamicClientInfo != null) {
                    put("dynamicClientId", dynamicClientInfo.clientId)
                    put("dynamicClientSecret", dynamicClientInfo.clientSecret)
                }
            }
        return Credential(
            metadata = EntityMetadata(),
            userId = userId,
            authSettingId = authSettingId,
            credentialType = CredentialType.OAUTH_TOKENS,
            data = data,
        )
    }

    private fun clientIdOf(authSetting: AuthSetting): String =
        when (authSetting) {
            is OAuthDiscoverableAuthSetting -> authSetting.clientId
            is OAuthRegisteredAuthSetting -> authSetting.clientId
            is OAuthCustomAuthSetting -> authSetting.clientId
            is OAuthMcpDiscoverableAuthSetting -> authSetting.clientId
            else -> ""
        }

    private fun clientSecretOf(authSetting: AuthSetting): String =
        when (authSetting) {
            is OAuthDiscoverableAuthSetting -> authSetting.clientSecret
            is OAuthRegisteredAuthSetting -> authSetting.clientSecret
            is OAuthCustomAuthSetting -> authSetting.clientSecret
            is OAuthMcpDiscoverableAuthSetting -> authSetting.clientSecret
            else -> ""
        }

    private fun scopesOf(authSetting: AuthSetting): String? =
        when (authSetting) {
            is OAuthDiscoverableAuthSetting -> authSetting.scopes
            is OAuthRegisteredAuthSetting -> authSetting.scopes
            is OAuthCustomAuthSetting -> authSetting.scopes
            is OAuthMcpDiscoverableAuthSetting -> authSetting.scopes
            else -> null
        }

    companion object : KLogging() {
        private const val ACCESS_TYPE = "access_type"
    }
}

private data class OAuthEndpoints(
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val registrationEndpoint: String? = null,
    val resource: String? = null,
)

data class PkceParams(
    val codeVerifier: String,
    val codeChallenge: String,
) {
    /** Never prints [codeVerifier]: it is the proof of possession of the authorization flow. */
    override fun toString(): String = "PkceParams(codeVerifier=***, codeChallenge=$codeChallenge)"
}

private data class TokenResponse(
    val accessToken: String,
    val refreshToken: String?,
    val expiresIn: Long?,
    val tokenType: String?,
    val scope: String?,
) {
    /** Never prints the tokens. */
    override fun toString(): String =
        "TokenResponse(accessToken=***, refreshToken=${if (refreshToken == null) "null" else "***"}, " +
            "expiresIn=$expiresIn, tokenType=$tokenType, scope=$scope)"
}

private data class DynamicClientInfo(
    val clientId: String,
    val clientSecret: String,
) {
    /** Never prints [clientSecret]. */
    override fun toString(): String = "DynamicClientInfo(clientId=$clientId, clientSecret=***)"
}
