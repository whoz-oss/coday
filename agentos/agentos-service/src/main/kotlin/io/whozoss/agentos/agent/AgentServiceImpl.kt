package io.whozoss.agentos.agent

import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.agentConfig.AgentDocumentResolver
import io.whozoss.agentos.auth.AuthServiceFactory
import io.whozoss.agentos.auth.OAuthFlowService
import io.whozoss.agentos.auth.StaticCredentialFactory
import io.whozoss.agentos.authSetting.AuthSetting
import io.whozoss.agentos.authSetting.AuthType
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.chat.AiProviderErrorProperties
import io.whozoss.agentos.caseEvent.effectiveConversation
import io.whozoss.agentos.chat.ChatClientProvider
import io.whozoss.agentos.chat.CompressingChatClient
import io.whozoss.agentos.chat.sentTo
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.configAgent.ConfigToolGrantService
import io.whozoss.agentos.delegation.DelegationTool
import io.whozoss.agentos.delegation.SubCaseManager
import io.whozoss.agentos.exchange.ExchangeCapabilityService
import io.whozoss.agentos.exchange.ExchangeGrant
import io.whozoss.agentos.exchange.ExchangeIntegrationTypes
import io.whozoss.agentos.exchange.ExchangeRootResolver
import io.whozoss.agentos.exchange.ExchangeScopeGuidance
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.exchange.ExchangeToolGrantService
import io.whozoss.agentos.exchange.ExchangeTransferTool
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.metrics.ToolMetricsService
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.memory.AgentMemoryContext
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.redirect.RedirectToolPlugin
import io.whozoss.agentos.redirect.globToRegex
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import io.whozoss.agentos.sdk.auth.CredentialProvider
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.util.StringUtils.nullOrNotBlankItems
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.skill.Skill
import io.whozoss.agentos.skill.SkillCatalogRenderer
import io.whozoss.agentos.skill.SkillService
import io.whozoss.agentos.skill.SkillToolGrantService
import io.whozoss.agentos.tool.ToolRegistryService
import io.whozoss.agentos.tool.ToolResolverService
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.IdCompressorService
import io.whozoss.agentos.workflow.LoopWorkflowRunnerService
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import mu.KLogging
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/**
 * Implementation of [AgentService] that resolves agents from namespace-scoped
 * [AgentConfig] entities.
 *
 */
@Service
class AgentServiceImpl(
    private val chatClientProvider: ChatClientProvider,
    private val toolResolverService: ToolResolverService,
    /** The model, provider and effort an agent runs with; shared with the composer's effective settings. */
    private val agentModelResolver: AgentModelResolver,
    private val namespaceService: NamespaceService,
    private val integrationConfigService: IntegrationConfigService,
    private val userService: UserService,
    private val agentConfigService: AgentConfigService,
    private val intentionGenerator: AgentIntentionGenerator,
    private val confirmationManager: ConfirmationManager,
    private val objectMapper: ObjectMapper,
    private val toolRegistryService: ToolRegistryService,
    private val toolMetricsService: ToolMetricsService,
    private val caseEventService: CaseEventService,
    private val oAuthFlowService: OAuthFlowService,
    private val staticCredentialFactory: StaticCredentialFactory,
    private val authServiceFactory: AuthServiceFactory,
    private val idCompressorService: IdCompressorService,
    private val exchangeStorageService: ExchangeStorageService,
    private val exchangeCapabilityService: ExchangeCapabilityService,
    private val exchangeToolGrantService: ExchangeToolGrantService,
    private val agentDocumentResolver: AgentDocumentResolver,
    private val skillService: SkillService,
    private val skillToolGrantService: SkillToolGrantService,
    private val configToolGrantService: ConfigToolGrantService,
    private val agentConfigProperties: AgentConfigProperties,
    private val limitsConfig: LimitsConfigProperties,
    private val exchangeRootResolver: ExchangeRootResolver,
    /** Whether a provider error shown to the case carries the provider response body. */
    private val aiProviderErrorProperties: AiProviderErrorProperties = AiProviderErrorProperties(),
    /** Feature-specific adjustments of a run's integrations; none unless a feature installs one. */
    private val runIntegrationCustomizers: List<RunIntegrationCustomizer> = emptyList(),
    private val loopWorkflowRunnerService: LoopWorkflowRunnerService,
    /**
     * Decides the project file scope of a run in a project case (read, contribute). Optional: a service built by
     * hand without it never grants the project scope, which is what a run without a project gets anyway.
     */
    private val projectAccessPolicy: ProjectAccessPolicy? = null,
    /**
     * The namespace and project memories put in the system prompt of a run. Optional: a service built by hand without it
     * adds no memory, which is what a run with no memory gets anyway.
     */
    private val agentMemoryContext: AgentMemoryContext? = null,
) : AgentService {
    /**
     * Resolves an agent by name for a given [context].
     *
     * **Matching semantics differ by path:**
     * - `userId != null` path: loads all accessible agents (platform + deployed) and filters
     *   client-side with an exact case-insensitive match (`equals(ignoreCase = true)`).
     * - `userId == null` path: delegates to [AgentConfigServiceImpl.findByName] which performs
     *   a case-insensitive exact match, then falls back to platform agents.
     * - [resolveAgentName] with `userId != null` uses a Cypher `STARTS WITH` prefix match
     *   (autocomplete — a different call site from this method).
     *
     * **Scoping / shadowing rule (both paths):**
     * Platform agents (namespaceId = null) are shadowed by namespace-scoped agents with the
     * same name. Uniqueness is enforced *per level*: two configs at the same level (both
     * namespace-scoped, or both platform) with the same name is an error; one config at each
     * level is resolved by preferring the namespace-scoped one.
     */
    override suspend fun findAgentByName(
        namePart: String,
        context: AgentExecutionContext,
        subCaseManager: SubCaseManager?,
    ): Agent {
        require(namePart.isNotBlank()) { "Blank agent name, cannot resolve agent" }
        val agentConfig =
            if (context.userId != null) {
                val agentConfigs =
                    agentConfigService
                        .findDeployedByNamespaceIdAndUserIdAndName(
                            namespaceId = context.namespaceId,
                            userId = context.userId,
                            agentName = namePart.lowercase(),
                        ).filter { it.name.equals(namePart, ignoreCase = true) }
                resolveWithShadowing(agentConfigs, namePart, context.namespaceId)
            } else {
                agentConfigService.findByName(context.namespaceId, namePart)
            } ?: throw IllegalArgumentException(
                "No AgentConfig found for name '$namePart' in namespace ${context.namespaceId}.",
            )
        val resolvedUser = context.userId?.let { runCatching { userService.findById(it) }.getOrNull() }
        val definition = resolveAgentDefinition(agentConfig, context, resolvedUser, subCaseManager)
        return instantiateAgent(definition, context, resolvedUser)
    }

    override suspend fun resolveDefinition(
        agentConfigId: UUID,
        namespaceId: UUID,
        userId: UUID?,
    ): ResolvedAgentDefinition {
        val agentConfig =
            agentConfigService.findById(agentConfigId)
                ?: throw IllegalArgumentException(
                    "No AgentConfig found for id '$agentConfigId' in namespace $namespaceId.",
                )
        val context =
            AgentExecutionContext(
                namespaceId = namespaceId,
                userId = userId,
            )
        val resolvedUser = userId?.let { runCatching { userService.findById(it) }.getOrNull() }
        return resolveAgentDefinition(agentConfig, context, resolvedUser)
    }

    override fun resolveAgentName(
        namePart: String,
        namespaceId: UUID?,
        userId: UUID?,
    ): String? =
        if (userId != null) {
            agentConfigService
                .findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId = namespaceId,
                    userId = userId,
                    agentName = namePart,
                ).firstOrNull()
                ?.name
        } else {
            agentConfigService.findByName(namespaceId, namePart)?.name
        }

    // -------------------------------------------------------------------------
    // Shadowing / uniqueness helpers
    // -------------------------------------------------------------------------

    /**
     * Resolves a single [AgentConfig] from [candidates] applying the platform-vs-namespace
     * shadowing rule:
     * - Namespace-scoped configs shadow platform configs with the same name.
     * - Uniqueness is enforced *per level*: duplicate names at the same level are an error.
     * - Returns null when [candidates] is empty.
     *
     * The precedence order is: namespace > platform.
     *
     * Same rule as [io.whozoss.agentos.agentConfig.shadowedAgentConfig], which the explicit `AGENT` message path of
     * the case service uses without throwing: keep the two aligned.
     */
    private fun resolveWithShadowing(
        candidates: List<AgentConfig>,
        namePart: String,
        namespaceId: UUID,
    ): AgentConfig? {
        val (namespaceCandidates, platformCandidates) = candidates.partition { it.namespaceId != null }

        val duplicatesAtSameLevel = namespaceCandidates.size > 1 || platformCandidates.size > 1
        if (duplicatesAtSameLevel) {
            val culprit = if (namespaceCandidates.size > 1) "namespace" else "platform"
            throw IllegalArgumentException(
                "No unique AgentConfig found for name '$namePart': " +
                    "${if (namespaceCandidates.size > 1) namespaceCandidates.size else platformCandidates.size} " +
                    "$culprit-level configs match in namespace $namespaceId.",
            )
        }

        // Namespace-scoped agent shadows the platform agent when both exist.
        return namespaceCandidates.firstOrNull() ?: platformCandidates.firstOrNull()
    }

    // -------------------------------------------------------------------------
    // Resolution helpers
    // -------------------------------------------------------------------------

    /**
     * Phase 1: resolve all configuration for an [AgentConfig] into a [ResolvedAgentDefinition].
     *
     * Performs model / provider overlay resolution, instruction building, and tool resolution.
     * Does not touch the Spring AI chat client or instantiate any agent object.
     *
     * Throws [IllegalArgumentException] if no model can be resolved.
     */
    private suspend fun resolveAgentDefinition(
        agentConfig: AgentConfig,
        context: AgentExecutionContext,
        resolvedUser: User?,
        subCaseManager: SubCaseManager? = null,
    ): ResolvedAgentDefinition {
        val resolvedModel =
            agentModelResolver.resolve(
                agentModelName = agentConfig.modelName,
                namespaceId = context.namespaceId,
                userId = context.userId,
                caseModelName = context.modelName,
                caseReasoningEffort = context.reasoningEffort,
                caseId = context.caseId,
                agentName = agentConfig.name,
            )

        if (resolvedModel == null && agentConfig.resolvedExecutionMode == ExecutionMode.LOOP) {
            // An AgentLoop never calls an LLM: no model is needed, a sentinel keeps the definition's types intact.
            return resolveAgentDefinitionWith(
                agentConfig = agentConfig,
                context = context,
                resolvedUser = resolvedUser,
                subCaseManager = subCaseManager,
                modelConfig = LOOP_SENTINEL_MODEL,
                providerConfig = LOOP_SENTINEL_PROVIDER,
            )
        }

        val requiredModel =
            resolvedModel
                ?: throw IllegalArgumentException(
                    "AgentConfig '${agentConfig.name}' could not resolve an AiModel " +
                            "(modelName=${agentConfig.modelName}, namespace=${context.namespaceId}).",
                )

        return resolveAgentDefinitionWith(
            agentConfig = agentConfig,
            context = context,
            resolvedUser = resolvedUser,
            subCaseManager = subCaseManager,
            modelConfig = requiredModel.model,
            providerConfig = requiredModel.provider,
        )
    }

    private suspend fun resolveAgentDefinitionWith(
        agentConfig: AgentConfig,
        context: AgentExecutionContext,
        resolvedUser: User?,
        subCaseManager: SubCaseManager?,
        modelConfig: AiModel,
        providerConfig: AiProvider,
    ): ResolvedAgentDefinition {
        val effectiveIntegrationConfigs =
            runIntegrationCustomizers.fold(
                integrationConfigService.findEffective(context.namespaceId, context.userId),
            ) { configs, customizer ->
                customizer.customize(configs, context)
            }
        val namespace = namespaceService.findById(context.namespaceId)
        val namespaceSystemPrompt =
            buildNamespaceSystemPrompt(
                namespace = namespace,
                context = context,
                resolvedUser = resolvedUser,
                effectiveIntegrationConfigs = effectiveIntegrationConfigs,
            )
        val resolvedSkills =
            skillService.findSkills(
                namespaceId = context.namespaceId,
                selectors = agentConfig.skillSelectors,
            )
        val toolContext =
            context.toToolContext(
                userExternalId = context.userId?.let { userService.findById(it) }?.externalId,
                agentName = agentConfig.name,
            )
        val credentialProviderFactory: (String) -> CredentialProvider? = { authSettingName ->
            logger.debug { "CredentialProvider invoked for '$authSettingName'" }
            context.userId?.let { userId ->
                val scopedAuthService = authServiceFactory.create(context.namespaceId, userId)
                val provider: CredentialProvider = {
                    val setting = scopedAuthService.resolveAuthSetting(authSettingName)
                    logger.debug { "CredentialProvider for '$authSettingName': resolved authType=${setting.authType}" }
                    if (setting.authType in OAUTH_AUTH_TYPES && context.caseId != null && context.emitEvent != null) {
                        // OAuth types: delegate to OAuthFlowService for full lifecycle
                        // (check existing -> refresh -> interactive via QuestionEvent).
                        logger.debug { "CredentialProvider for '$authSettingName': using OAuth flow (authType=${setting.authType})" }
                        // NOTE — blocking thread analysis:
                        // The `runBlocking` below is INSIDE the body of the `CredentialProvider`
                        // lambda — not before its creation. The lambda is the trigger for the
                        // interactive OAuth flow, not a passive carrier of an already-obtained
                        // credential.
                        //
                        // Invocation timing: `CredentialProvider` is called once per run and per
                        // MCP integration by `McpHttpToolProvider.provideTools` (via
                        // `ToolResolverService.extractTools`) during the tool-resolution phase,
                        // before the agent processes any message. It establishes the HTTP MCP
                        // connection and is NOT called again on each tool invocation. `HTTP_API`
                        // calls it instead on the first call of one of its tools in the run
                        // (`RunAuth`, on `Dispatchers.IO`), so a run that never uses them is not
                        // asked to authorize.
                        //
                        // Blocked thread: `provideTools` is non-suspend (SDK public contract), so
                        // the call stack at this point is synchronous. The `runBlocking` therefore
                        // blocks a thread from the Kotlin `Dispatchers.IO` pool — NOT a Tomcat/MVC
                        // request thread — for up to `agentos.oauth.flow-timeout-minutes` (default
                        // 2 min) while waiting for the user to complete browser authorization.
                        // The pool ceiling (64 threads by default) implicitly caps the number of
                        // concurrent interactive OAuth flows; see OAuthPendingRegistry for the
                        // capacity and instance constraints.
                        //
                        // Why `runBlocking` cannot be removed without touching the SDK: eliminating
                        // it requires making `suspend` the entire chain `ToolPlugin.provideTools` →
                        // `ToolContext.credentialProvider` → `CredentialProvider` — three elements
                        // of the SDK public contract. Tracked in #1198.
                        //
                        // Non-OAuth types (API_KEY / BEARER_TOKEN / BASIC_AUTH) take the `else`
                        // branch below: the per-user Credential row is looked up first and wins
                        // when present; otherwise the static secret carried by the resolved
                        // AuthSetting is synthesised in memory by `StaticCredentialFactory`.
                        // Nothing is persisted on that path, and OAuth types are never
                        // synthesised — their credentials only ever come from OAuthFlowService.
                        val credential =
                            kotlinx.coroutines.runBlocking {
                                oAuthFlowService.resolveOAuthCredential(
                                    userId = userId,
                                    authSetting = setting,
                                    namespaceId = context.namespaceId,
                                    caseId = context.caseId,
                                    agentId = UUID.nameUUIDFromBytes(agentConfig.name.toByteArray()),
                                    agentName = agentConfig.name,
                                    emitEvent = context.emitEvent,
                                )
                            }
                        if (credential == null) {
                            logger.warn { "CredentialProvider for '$authSettingName': OAuth flow returned null" }
                        } else {
                            logger.debug { "CredentialProvider for '$authSettingName': OAuth credential resolved" }
                        }
                        credential
                    } else {
                        if (setting.authType in OAUTH_AUTH_TYPES) {
                            logger.warn {
                                "CredentialProvider for '$authSettingName': OAuth type ${setting.authType} but " +
                                    "missing caseId=${context.caseId != null} or emitEvent=${context.emitEvent != null}, " +
                                    "falling back to direct lookup"
                            }
                        } else {
                            logger.debug {
                                "CredentialProvider for '$authSettingName': non-OAuth type ${setting.authType}, using direct credential lookup"
                            }
                        }
                        val credential =
                            scopedAuthService.resolveCredential(setting.metadata.id)
                                ?: staticCredentialFor(userId, setting)
                        if (credential == null) {
                            logger.warn {
                                "CredentialProvider for '$authSettingName': no credential found for authSetting ${setting.metadata.id}"
                            }
                        } else {
                            logger.debug {
                                "CredentialProvider for '$authSettingName': credential resolved " +
                                    "(per-user row or static AuthSetting secret)"
                            }
                        }
                        credential
                    }
                }
                provider
            } ?: run {
                logger.debug { "CredentialProvider for '$authSettingName': no userId in context, skipping" }
                null
            }
        }
        // Decided here, granted later: the block describes what the run was granted, and the two
        // decisions carry everything it needs. Keeping them before the tool assembly means a failure
        // in buildInstructions still happens before resolveToolsForRun's side effects -- an
        // interactive OAuth prompt, a pooled MCP child process -- and before the grant creates the
        // scope directories.
        val exchangeScopes =
            ResolvedExchangeScopes(
                case = resolveCaseScope(agentConfig.integrations, context),
                namespace = resolveNamespaceScope(agentConfig.integrations, context),
                project = resolveProjectScope(agentConfig.integrations, context),
            )
        val baseInstructions =
            buildInstructions(
                baseInstructions = agentConfig.instructions,
                agentIntegrations = agentConfig.integrations,
                resolvedUser = resolvedUser,
                effectiveIntegrationConfigs = effectiveIntegrationConfigs,
                docs = agentConfig.docs,
                resolvedSkills = resolvedSkills,
                exchangeScopesBlock =
                    ExchangeScopeGuidance.buildBlock(
                        case = exchangeScopes.case?.access,
                        namespace = exchangeScopes.namespace?.access,
                        project = exchangeScopes.project?.access,
                    ),
            )
        val toolResolution =
            toolResolverService.resolveToolsForRun(
                agentIntegrations = agentConfig.integrations,
                context = toolContext,
                allIntegrationConfigs = effectiveIntegrationConfigs,
                credentialProviderFactory = credentialProviderFactory,
            )
        val baseTools = toolResolution.tools
        val delegation = buildDelegationTools(config = agentConfig, context = context, subCaseManager = subCaseManager)
        // Only names circulate from here on, never the plugin's exception, so a secret in its message cannot
        // reach the model (instructions) or the case (WarnEvent) by construction. The full error is in the logs.
        val instructions =
            listOfNotNull(
                IntegrationLoadFailureNotice
                    .appendTo(
                        instructions = baseInstructions,
                        failedIntegrationNames = toolResolution.failedIntegrations,
                    ).takeUnless { it.isBlank() },
                delegation.notice,
            ).joinToString(separator = "\n")
        warnCaseOfFailedIntegrations(
            failedIntegrationNames = toolResolution.failedIntegrations,
            context = context,
        )
        // Delegation and exchange tools are appended after resolveToolsForRun's own de-dup, so
        // de-dup the combined set by tool name (shared with the resolver) to avoid a duplicate-name
        // collision (e.g. a user FILE_ACCESS integration named "case-exchange") crashing downstream.
        val skillTools =
            if (skillToolGrantService.isGranted(resolvedSkills)) {
                skillToolGrantService.grantTools(resolvedSkills, toolContext)
            } else {
                emptyList()
            }
        val exchangeTools = grantExchangeTools(exchangeScopes, toolContext)
        val configTools =
            configToolGrantService.grantTools(
                integrations = agentConfig.integrations,
                agentName = agentConfig.name,
                namespaceId = context.namespaceId,
                userId = context.userId,
                caseId = context.caseId,
            )
        // The config tools go first so the de-dup keeps them over an integration of the same name: a
        // configuration named AGENTOS_CONFIG must not stand in for the tool that freezes plans
        // (BuiltInNameConfigPolicy also refuses that name; built-ins become an extension point in #1520).
        val tools =
            toolResolverService.dedupToolsByName(
                configTools +
                    baseTools +
                    listOfNotNull(delegation.tool) +
                    exchangeTools +
                    skillTools,
            )
        val redirectGuideline = resolveRedirectGuideline(agentConfig, effectiveIntegrationConfigs)

        return ResolvedAgentDefinition(
            agentConfigId = agentConfig.metadata.id,
            name = agentConfig.name,
            systemPrompt = namespaceSystemPrompt.takeUnless { it.isBlank() },
            instructions = instructions.takeUnless { it.isBlank() },
            resolvedModelApiName = modelConfig.apiModelName,
            resolvedProviderName = providerConfig.name,
            resolvedModelId = modelConfig.metadata.id,
            resolvedProviderId = providerConfig.metadata.id,
            resolvedModel = modelConfig,
            resolvedProvider = providerConfig,
            tools = tools,
            skills = resolvedSkills,
            executionMode = agentConfig.resolvedExecutionMode,
            namespaceId = context.namespaceId,
            userId = context.userId,
            redirectGuideline = redirectGuideline,
            loopConfig = agentConfig.loopConfig,
            maxToolRounds = namespace?.maxToolRounds,
        )
    }

    /**
     * Fails when [definition] asks for ADVANCED execution on a model that does not support it.
     *
     * The agent decides its mode and the model only constrains it: there is no silent downgrade to SIMPLE.
     * SIMPLE and LOOP are never concerned (LOOP makes no LLM call). Deliberately not part of
     * [resolveAgentDefinition]: the definition inspection endpoint must keep working so that an admin
     * can see the misconfiguration.
     *
     * The message is shown to case participants: it names the agent and the model label only, never the
     * provider or the API model name. The failure is logged by the caller, which knows the case id.
     *
     * @throws AdvancedExecutionNotSupportedException naming the agent, the model and the fix
     */
    private fun requireModelSupportsExecutionMode(definition: ResolvedAgentDefinition) {
        val model = definition.resolvedModel
        if (definition.executionMode == ExecutionMode.ADVANCED && !model.supportsAdvancedExecution) {
            throw AdvancedExecutionNotSupportedException(
                "Agent '${definition.name}' is configured in ADVANCED execution mode but its model " +
                    "'${model.alias ?: model.apiModelName}' does not support advanced execution. " +
                    "Ask an administrator to enable supportsAdvancedExecution on the model, " +
                    "or to switch the agent to SIMPLE.",
            )
        }
    }

    /**
     * Persists and emits one [WarnEvent] per failed integration into the live case, with a fixed text that
     * carries the integration name only.
     *
     * Does nothing outside a live case (no [AgentExecutionContext.caseId] or [AgentExecutionContext.emitEvent]),
     * e.g. a definition preview. A failure to emit never fails the run: the notice is best effort.
     */
    private fun warnCaseOfFailedIntegrations(
        failedIntegrationNames: List<String>,
        context: AgentExecutionContext,
    ) {
        val caseId = context.caseId
        val emitEvent = context.emitEvent
        if (caseId != null && emitEvent != null) {
            failedIntegrationNames.sorted().forEach { integrationName ->
                runCatching {
                    emitEvent(
                        WarnEvent(
                            namespaceId = context.namespaceId,
                            caseId = caseId,
                            message = IntegrationLoadFailureNotice.warnMessage(integrationName = integrationName),
                        ),
                    )
                }.onFailure { error ->
                    logger.warn(error) { "Could not emit the load failure notice of integration '$integrationName' for case $caseId" }
                }
            }
        }
    }

    /**
     * Resolves the merged redirect guideline for [agentConfig] from [effectiveIntegrationConfigs].
     *
     * Several [io.whozoss.agentos.integrationConfig.IntegrationConfig] entries of type
     * [RedirectToolPlugin.INTEGRATION_TYPE] can be referenced by the same agent (via
     * [AgentConfig.integrations]). Rather than arbitrarily picking one (the previous
     * `firstNotNullOfOrNull` behaviour, which depended on the unspecified return order of
     * [IntegrationConfigService.findEffective]), all matching, non-blank guidelines are
     * concatenated into a single text.
     *
     * The matching configs are sorted by [io.whozoss.agentos.integrationConfig.IntegrationConfig.name]
     * before concatenation. This is not cosmetic: [IntegrationConfigService.findEffective]'s
     * return order is not a contract, and an agent's resolved prompt must not vary from one
     * resolution to the next for the same configuration — an unstable order would produce a
     * different [redirectGuideline] string on each run, which would defeat prompt caching on
     * the LLM provider side (and make the resolved prompt non-reproducible for debugging).
     * Sorting by name gives a simple, deterministic, and stable order.
     *
     * @return the concatenated guideline text (guidelines joined with a blank line), or `null`
     *   when no referenced REDIRECT config carries a non-blank guideline.
     */
    private fun resolveRedirectGuideline(
        agentConfig: AgentConfig,
        effectiveIntegrationConfigs: List<IntegrationConfig>,
    ): String? =
        effectiveIntegrationConfigs
            .filter {
                it.integrationType == RedirectToolPlugin.INTEGRATION_TYPE && agentConfig.integrations?.containsKey(
                    it.name,
                ) == true
            }.sortedBy { it.name }
            .mapNotNull {
                it.parameters
                    ?.get(RedirectToolPlugin.GUIDELINE_PARAM)
                    ?.asText()
                    ?.takeIf { g -> g.isNotBlank() }
            }.joinToString("\n\n")
            .takeUnless { it.isBlank() }

    /**
     * Phase 2: instantiate a live [Agent] from a [ResolvedAgentDefinition].
     *
     * Constructs the Spring AI chat client and the appropriate agent type
     * ([AgentSimple] or [AgentAdvanced]). Requires the original [context] for
     * the case-scoped providers that cannot be captured in the definition.
     *
     * @throws AdvancedExecutionNotSupportedException when the agent is ADVANCED and its model does not
     *   support it (see [requireModelSupportsExecutionMode])
     */
    private fun instantiateAgent(
        definition: ResolvedAgentDefinition,
        context: AgentExecutionContext,
        resolvedUser: User?,
    ): Agent {
        requireModelSupportsExecutionMode(definition)
        val modelConfig = definition.resolvedModel
        val providerConfig = definition.resolvedProvider

        return createAgentInstance(
            agentName = definition.name,
            agentId = definition.agentConfigId,
            resolvedInstructions = definition.instructions,
            resolvedSystemPrompt = definition.systemPrompt,
            executionMode = definition.executionMode,
            modelConfig = modelConfig,
            providerConfig = providerConfig,
            context = context,
            resolvedTools = definition.tools,
            resolvedUser = resolvedUser,
            redirectGuideline = definition.redirectGuideline,
            loopConfig = definition.loopConfig,
            maxToolRounds = definition.maxToolRounds,
        )
    }

    // -------------------------------------------------------------------------
    // Agent instantiation
    // -------------------------------------------------------------------------

    /**
     * Build a live [AgentSimple] or [AgentAdvanced] instance from fully-resolved inputs.
     *
     * All parameters carry already-resolved values — this method only constructs
     * the Spring AI chat client and the appropriate agent type.
     * [resolvedInstructions] are the final system instructions (built by [resolveAgentDefinition]).
     * [resolvedTools] is the pre-resolved and pre-filtered tool set.
     * [resolvedUser] is the pre-resolved user (may be null for anonymous / system runs).
     *
     * [redirectGuideline] destination depends on [advancedExecution]: for an `AgentAdvanced`
     * it is passed to [AgentAdvancedContext.redirectGuideline] and consumed by
     * [AgentIntentionGenerator]'s planning prompt; for an `AgentSimple` it is appended to
     * [resolvedInstructions] instead (see [withRedirectGuideline]). It is never put in both
     * places for the same agent: [AgentAdvancedContext.buildMessages] already merges
     * [AgentAdvancedContext.instructions] into the last user message, so injecting the
     * guideline there as well would duplicate it in the advanced-mode prompt.
     */
    private fun createAgentInstance(
        agentName: String,
        agentId: UUID,
        resolvedInstructions: String?,
        resolvedSystemPrompt: String?,
        executionMode: ExecutionMode,
        modelConfig: AiModel,
        providerConfig: AiProvider,
        context: AgentExecutionContext,
        resolvedTools: Collection<StandardTool<*>>,
        resolvedUser: User?,
        redirectGuideline: String? = null,
        loopConfig: tools.jackson.databind.JsonNode? = null,
        maxToolRounds: Int? = null,
    ): Agent {
        logger.debug { "Creating agent '$agentName' for namespace ${context.namespaceId} (userId=${context.userId}) mode=$executionMode" }
        // The one line per agent run at INFO: "Running agent" / "Agent finished" (CaseServiceImpl) frame it.
        logger.info { "Loaded ${resolvedTools.size} tool(s) for agent '$agentName' (mode=$executionMode)" }
        logger.debug { "Tools for '$agentName': ${resolvedTools.map { it.name }}" }
        logger.trace { "Tools detail for '$agentName':\n" + resolvedTools.joinToString("\n") { "  - ${it.name}: ${it.description}" } }
        logger.trace { "Final instructions for '$agentName':\n$resolvedInstructions" }
        // Anonymous and system runs keep the default.
        val promptCacheTtl = resolvedUser?.promptCacheTtl ?: PromptCacheTtl.STANDARD

        return when (executionMode) {
            ExecutionMode.LOOP -> {
                AgentLoop(
                    metadata = EntityMetadata(id = agentId),
                    name = agentName,
                    objectMapper = objectMapper,
                    runner = loopWorkflowRunnerService,
                    resolvedTools = resolvedTools,
                    triggerUser = resolvedUser,
                    loopConfig = loopConfig,
                )
            }

            ExecutionMode.ADVANCED -> {
                val chatClient =
                    chatClientProvider.getChatClient(
                        modelConfig,
                        providerConfig,
                        context.caseId?.toString(),
                        context.usageAccumulator,
                        maxToolRounds,
                        promptCacheTtl,
                    )
                val advancedContext =
                    AgentAdvancedContext(
                        chatClient = CompressingChatClient(chatClient, idCompressorService),
                        tools = resolvedTools.toList(),
                        instructions = resolvedInstructions,
                        agentId = agentId,
                        confirmationManager = confirmationManager,
                        systemPrompt = resolvedSystemPrompt,
                        imageCharCost = agentConfigProperties.imageCharCost,
                        maxAttachedImages = agentConfigProperties.maxAttachedImages,
                        redirectGuideline = redirectGuideline,
                    )
                AgentAdvanced(
                    metadata = EntityMetadata(id = agentId),
                    name = agentName,
                    context = advancedContext,
                    intentionGenerator = intentionGenerator,
                    objectMapper = objectMapper,
                    userId = resolvedUser?.metadata?.id,
                    userExternalId = resolvedUser?.externalId,
                    caseEventsProvider = context.caseEventsProvider,
                    maxIterations = maxToolRounds ?: limitsConfig.agentMaxIterations,
                    llmProvider = providerConfig.name,
                    llmModel = modelConfig.apiModelName,
                    reasoningEffort = modelConfig.reasoningEffort?.sentTo(providerConfig.apiType),
                    requestedReasoningEffort = modelConfig.reasoningEffort,
                    toolMetricsService = toolMetricsService,
                    exposeProviderResponseBody = aiProviderErrorProperties.exposeResponseBody,
                )
            }

            ExecutionMode.SIMPLE -> {
                val chatClient =
                    chatClientProvider.getChatClient(
                        modelConfig,
                        providerConfig,
                        context.caseId?.toString(),
                        context.usageAccumulator,
                        maxToolRounds,
                        promptCacheTtl,
                    )
                AgentSimple(
                    metadata = EntityMetadata(id = agentId),
                    name = agentName,
                    chatClient = chatClient,
                    tools = resolvedTools,
                    systemPrompt = resolvedSystemPrompt,
                    instructions = withRedirectGuideline(resolvedInstructions, redirectGuideline),
                    userId = resolvedUser?.metadata?.id,
                    userExternalId = resolvedUser?.externalId,
                    caseEventsProvider = context.caseEventsProvider,
                    llmProvider = providerConfig.name,
                    llmModel = modelConfig.apiModelName,
                    reasoningEffort = modelConfig.reasoningEffort?.sentTo(providerConfig.apiType),
                    requestedReasoningEffort = modelConfig.reasoningEffort,
                    toolMetricsService = toolMetricsService,
                    maxAttachedImages = agentConfigProperties.maxAttachedImages,
                    exposeProviderResponseBody = aiProviderErrorProperties.exposeResponseBody,
                )
            }
        }
    }

    /**
     * Build the namespace context block to be used as a system prompt, separate from
     * the agent's own instructions. Describes the namespace the agent operates in.
     *
     * Each [IntegrationConfig] in the namespace is matched to its [ToolPlugin]. If the
     * plugin implements [io.whozoss.agentos.sdk.tool.ToolPlugin.describeNamespace], its
     * result is appended to the system prompt. Results are collected concurrently;
     * plugins returning null or throwing are silently skipped.
     */
    private suspend fun buildNamespaceSystemPrompt(
        namespace: io.whozoss.agentos.namespace.Namespace?,
        context: AgentExecutionContext,
        resolvedUser: User?,
        effectiveIntegrationConfigs: List<IntegrationConfig>,
    ): String {
        val namespaceId = context.namespaceId
        val toolContext = context.toToolContext(resolvedUser?.externalId, null)
        val integrationDescriptions =
            coroutineScope {
                effectiveIntegrationConfigs
                    .mapNotNull { config ->
                        toolRegistryService.findPlugin(config.integrationType)?.let { config to it }
                    }.map { (config, plugin) ->
                        async {
                            plugin
                                .runCatching { describeNamespace(config.parameters, config.name, toolContext) }
                                .onFailure {
                                    logger.warn(
                                        it,
                                    ) { "describeNamespace failed for '${config.name}' (${config.integrationType})" }
                                }.getOrNull()
                        }
                    }.mapNotNull { it.await() }
                    .filter { it.isNotBlank() }
            }
        val namespaceContext = buildString {
            appendLine("## Context: ${namespace?.name ?: namespaceId}")
            namespace?.description?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
            integrationDescriptions.forEach { appendLine(it) }
        }.trimEnd()
        // The memories come last: an edit of one only invalidates what follows it in the cached prompt. A run with no
        // memory (none written, none readable, or no memory component) gets exactly the context it had before.
        val memories = agentMemoryContext?.sectionsFor(context)
        return if (memories == null) namespaceContext else "$namespaceContext\n\n$memories"
    }

    /**
     * Compose the agent's instructions from [baseInstructions] (the agent's own instructions
     * from [AgentConfig]), an integrations block, a user context block, a docs block, and
     * a skills block.
     *
     * The namespace context is intentionally NOT part of this — it is built separately
     * by [buildNamespaceSystemPrompt] and sent as a system prompt.
     *
     * The integrations block lists [IntegrationConfig] entries whose
     * [name][io.whozoss.agentos.integrationConfig.IntegrationConfig.name] appears in
     * [agentIntegrations], using the static [IntegrationConfig.description] for each.
     * Configs with no description are excluded. The block is omitted entirely when
     * [agentIntegrations] is null (agent has no declared integrations).
     *
     * The user context block is included when [context.userId] resolves to a known [User]
     * with at least one human-readable field.
     *
     * [exchangeScopesBlock] is the already-rendered `## File scopes` block of
     * [io.whozoss.agentos.exchange.ExchangeScopeGuidance], null for every run that was not granted
     * both exchange scopes. It is passed in rather than computed here because the scopes are
     * settled earlier, by [resolveCaseScope] and [resolveNamespaceScope].
     */
    private suspend fun buildInstructions(
        baseInstructions: String?,
        agentIntegrations: Map<String, List<String>?>?,
        resolvedUser: User?,
        effectiveIntegrationConfigs: List<IntegrationConfig>,
        docs: List<String>? = null,
        resolvedSkills: List<Skill> = emptyList(),
        exchangeScopesBlock: String? = null,
    ): String {
        val integrationsBlock =
            when {
                agentIntegrations == null -> {
                    null
                }

                else -> {
                    val listed =
                        effectiveIntegrationConfigs
                            .filter { it.name in agentIntegrations && !it.description.isNullOrBlank() }
                    when {
                        listed.isEmpty() -> {
                            null
                        }

                        else -> {
                            buildString {
                                appendLine()
                                appendLine("## Integrations")
                                listed.forEach { config ->
                                    appendLine("- ${config.name}: ${config.description}")
                                }
                            }.trimEnd()
                        }
                    }
                }
            }

        val userBlock =
            resolvedUser?.let { user ->
                // Only inject a user block when at least one human-readable field is present.
                // Internal UUIDs (id, externalId) are intentionally excluded — they carry no
                // conversational meaning and confuse the LLM about who the interlocutor is.
                val hasIdentity = !user.firstname.isNullOrBlank() || !user.lastname.isNullOrBlank()
                val hasContext = !user.bio.isNullOrBlank() || user.email.isNotBlank()
                if (!hasIdentity && !hasContext) {
                    null
                } else {
                    buildString {
                        appendLine()
                        appendLine("## User")
                        if (!user.firstname.isNullOrBlank()) appendLine("- firstname: ${user.firstname}")
                        if (!user.lastname.isNullOrBlank()) appendLine("- lastname: ${user.lastname}")
                        if (user.email.isNotBlank()) appendLine("- email: ${user.email}")
                        if (!user.bio.isNullOrBlank()) appendLine("- bio: ${user.bio}")
                    }.trimEnd()
                }
            }

        val docsBlock = agentDocumentResolver.buildDocsBlock(docs)
        val skillsBlock = SkillCatalogRenderer.buildBlock(resolvedSkills)

        return listOfNotNull(
            baseInstructions.takeUnless { it.isNullOrBlank() },
            integrationsBlock,
            exchangeScopesBlock,
            userBlock,
            docsBlock,
            skillsBlock,
        ).joinToString("\n")
    }

    /**
     * Appends a `## Redirect Guideline` block to [instructions] when [redirectGuideline] is
     * present, for the `AgentSimple` path only.
     *
     * Mirrors the block style already used by [buildInstructions] (blank line, `##` title,
     * content, `trimEnd()`), and composes with [instructions] the same way [buildInstructions]
     * composes its own blocks: via `listOfNotNull(...).joinToString("\n")`, so a null
     * [instructions] does not produce a leading blank line.
     *
     * Only called from the `else` (non-`advancedExecution`) branch of [createAgentInstance]:
     * for `AgentAdvanced`, the guideline goes exclusively into
     * [AgentAdvancedContext.redirectGuideline] (consumed by [AgentIntentionGenerator]), never
     * here, because [AgentAdvancedContext.buildMessages] already merges [instructions] into the
     * last user message — adding the guideline to both would duplicate it in that mode.
     */
    private fun withRedirectGuideline(
        instructions: String?,
        redirectGuideline: String?,
    ): String? {
        val guidelineBlock =
            redirectGuideline
                ?.takeIf { it.isNotBlank() }
                ?.let {
                    buildString {
                        appendLine()
                        appendLine("## Redirect Guideline")
                        append(it)
                    }.trimEnd()
                }
        return listOfNotNull(instructions.takeUnless { it.isNullOrBlank() }, guidelineBlock)
            .joinToString("\n")
            .takeUnless { it.isBlank() }
    }

    /**
     * What a run gets for delegation: the [DelegationTool], or the [notice] that tells the agent it has none.
     * At most one of the two is set; both are null when the agent has nothing to delegate.
     */
    private data class DelegationGrant(
        val tool: DelegationTool? = null,
        val notice: String? = null,
    )

    /**
     * Decides delegation for [config] in this run, the tool and what the agent is told about it.
     *
     * Resolution steps:
     * 1. Nothing when [config.subAgents] is null/empty, or outside a live case ([context.caseId]
     *    null, e.g. the definition inspection endpoint).
     * 2. No [subCaseManager] in a live case means the case disables delegation
     *    ([io.whozoss.agentos.caseFlow.Case.delegation]): no tool, and a notice that keeps the agent to its
     *    own scope, without taking over what its sub-agents would have done.
     * 3. Fetch the agents accessible to the current user in the namespace.
     * 4. Filter them by matching each accessible agent name against the [config.subAgents]
     *    glob patterns via [globToRegex] (anchored, case-insensitive, `*` = any sequence).
     *    Examples: `"*Fixer"` matches `BugFixer` and `StoryFixer`; `"*"` matches all agents.
     * 5. Build a [DelegationTool] only when the resolved allowlist is non-empty.
     */
    private fun buildDelegationTools(
        config: AgentConfig,
        context: AgentExecutionContext,
        subCaseManager: SubCaseManager?,
    ): DelegationGrant {
        val patterns = config.subAgents?.filter { it.isNotBlank() }
        if (patterns.isNullOrEmpty() || context.caseId == null) return DelegationGrant()
        if (subCaseManager == null) return DelegationGrant(notice = DELEGATION_DISABLED_NOTICE)

        val accessibleConfigs =
            if (context.userId != null) {
                agentConfigService
                    .findDeployedByNamespaceIdAndUserIdAndName(
                        namespaceId = context.namespaceId,
                        userId = context.userId,
                        agentName = null,
                    )
            } else {
                agentConfigService.findByNamespace(context.namespaceId, withDisabled = false)
            }
        val accessibleNames = accessibleConfigs.map { it.name }

        val regexes = patterns.map { globToRegex(it) }
        val allowedAgents = accessibleNames.filter { name -> regexes.any { it.matches(name) } }

        if (allowedAgents.isEmpty()) {
            // The agent is about to run with no delegation tool and no way to say why: to the model,
            // a missing tool and a configuration that resolves to nobody look the same. Name the
            // consequence and the candidates, so this line alone explains a run that answers
            // "I cannot delegate" — the symptom the selectors were misconfigured for.
            logger.warn {
                "DelegationTool: agent '${config.name}' gets no delegation tool — none of the agents it can " +
                    "reach matched its subAgents selectors $patterns. Selectors match agent names, not ids. " +
                    "Reachable names: ${accessibleNames.take(DELEGATION_CANDIDATES_LOGGED)}" +
                    if (accessibleNames.size > DELEGATION_CANDIDATES_LOGGED) {
                        " (+${accessibleNames.size - DELEGATION_CANDIDATES_LOGGED} more)"
                    } else {
                        ""
                    }
            }
            return DelegationGrant()
        }

        logger.info {
            "Delegation timeout for ${config.name}: ${config.delegationTimeoutSeconds ?: agentConfigProperties.delegationTimeoutSeconds}s " +
                "(source=${if (config.delegationTimeoutSeconds == null) "server" else "agent"})"
        }
        logger.info { "Adding DelegationTool for agent '${config.name}' with allowedAgents=$allowedAgents" }
        return DelegationGrant(
            tool =
                DelegationTool(
                    subCaseManager = subCaseManager,
                    parentCaseId = context.caseId,
                    namespaceId = context.namespaceId,
                    allowedAgents = allowedAgents,
                    allowedModels = config.delegationModels.nullOrNotBlankItems().orEmpty(),
                    agentDescriptions = accessibleConfigs.associate { it.name to it.description },
                    loadCaseEvents = { caseId -> caseEventService.findByParent(caseId).effectiveConversation() },
                    timeoutMs =
                        (
                            config.delegationTimeoutSeconds
                                ?: agentConfigProperties.delegationTimeoutSeconds
                        ).toLong() * 1_000L,
                ),
        )
    }

    /**
     * The exchange scopes this run gets, decided by [resolveCaseScope] and [resolveNamespaceScope]
     * before anything is granted.
     *
     * A null side is a scope this run does not get, which is how
     * [io.whozoss.agentos.exchange.ExchangeScopeGuidance.buildBlock] knows to stay silent about it.
     * Deciding first is what lets the instructions name the scopes without waiting for the tool
     * assembly, and each side carries the permission answers that decision already paid for.
     */
    private data class ResolvedExchangeScopes(
        val case: ExchangeScope?,
        val namespace: ExchangeScope?,
        val project: ExchangeScope? = null,
    ) {
        val granted: List<ExchangeScope> get() = listOfNotNull(case, project, namespace)
    }

    /**
     * Builds the file-exchange tools of the scopes [scopes] already holds, and nothing else: who
     * gets which scope, and read-only or not, is settled by [resolveCaseScope] and
     * [resolveNamespaceScope] before this runs.
     *
     * The case/namespace exchange is exposed to the agent as a **built-in integration of the
     * file-plugin** (integration type [ExchangeIntegrationTypes.FILE_ACCESS]): we point the plugin's own tools
     * (list/read/search/edit/move/remove) at the exchange directory for the scope. The per-case
     * root is computed here, where [context.caseId] is available, and passed to the plugin as
     * `rootPath` — so the SDK [ToolContext] never has to carry a case id.
     *
     * Note on confirmation: the plugin's edit/move/remove confirmation gate only applies to
     * advanced-execution agents. A non-advanced agent granted write access (`readOnly=false`)
     * executes these without a prompt — the same behaviour as any other writable FILE_ACCESS
     * integration, not a guarantee specific to the exchange.
     *
     * Note on sensitive files: the file-plugin tools apply their own sensitive-file deny-list
     * (SensitiveFilePatterns.DEFAULT_PATTERNS), so an agent cannot list/read files such as keys or
     * `.env` even when they sit in the exchange. This is intentionally stricter than the user-facing
     * [io.whozoss.agentos.exchange.ExchangeController] path, which applies no deny-list (users manage
     * their own files); the two views of the same directory can therefore differ for such files.
     *
     * Gating lives in two other places, on purpose. What an agent's own
     * [AgentConfig.integrations] map means — key absent and the platform default deciding, present
     * and null, present and filtered, present and empty as an explicit opt-out — is
     * [io.whozoss.agentos.exchange.ExchangeToolGrantService.resolveCaseGrant] and its siblings. Who
     * may reach each directory, and whether the scope is writable, is [resolveCaseScope] and
     * [resolveNamespaceScope]. Neither default is ever written back into
     * [AgentConfig.integrations]: materialising it in the map would leak into the persisted config,
     * the YAML export, and the peer descriptions the redirect tool puts in every agent's prompt.
     */
    private fun grantExchangeTools(
        scopes: ResolvedExchangeScopes,
        toolContext: ToolContext,
    ): List<StandardTool<*>> {
        // The per-tool sentence only makes sense when there are at least two surfaces to arbitrate between,
        // which is why every scope is decided before any is granted. An agent that ends up with
        // a single scope keeps the file-plugin's own descriptions byte for byte, and with them its
        // cached prompt prefix -- the same condition [ExchangeScopeGuidance.buildBlock] applies to the
        // instructions block. A run with only the case and namespace scopes is unchanged.
        val severalGranted = scopes.granted.size >= 2
        val scopeTools = scopes.granted.flatMap { grantScope(it, toolContext, severalGranted) }
        return scopeTools + listOfNotNull(transferTool(scopes))
    }

    /**
     * The cross-scope transfer tool, only when at least two scopes are granted and at least one is writable.
     *
     * A single scope has nothing to transfer to or from, so its tool set stays byte for byte what it was.
     * The writable set comes from [ExchangeScope.access], which already folds the invoking user's right and
     * the agent's own allowlist, so the tool never writes where no per-scope write tool could. The removable
     * set narrows it to the scopes whose allowlist also allows `moveFile` or `remove`, so a move never takes a
     * file out of a scope where the agent could not have removed it.
     */
    private fun transferTool(scopes: ResolvedExchangeScopes): ExchangeTransferTool? {
        val case = scopes.case
        val namespace = scopes.namespace
        val project = scopes.project
        val granted =
            listOfNotNull(
                case?.let { ExchangeTransferTool.Scope.CASE to it },
                project?.let { ExchangeTransferTool.Scope.PROJECT to it },
                namespace?.let { ExchangeTransferTool.Scope.NAMESPACE to it },
            )
        val writable =
            granted
                .filter { (_, scope) -> scope.access == ExchangeScopeGuidance.Access.READ_WRITE }
                .map { (name, _) -> name }
                .toSet()
        val removable =
            granted
                .filter { (name, scope) -> scope.canRemove(name, writable) }
                .map { (name, _) -> name }
                .toSet()
        return when {
            granted.size < 2 || writable.isEmpty() -> null
            else ->
                ExchangeTransferTool(
                    // A scope not granted has no root: the tool refuses it, it never falls back to another one.
                    caseRoot = case?.root,
                    namespaceRoot = namespace?.root,
                    writable = writable,
                    removable = removable,
                    exchangeStorageService = exchangeStorageService,
                    denyPatterns = exchangeToolGrantService.transferDenyPatterns(),
                    projectRoot = project?.root,
                )
        }
    }

    /** Whether a move may take a file out of this scope: it is writable and its allowlist allows removing. */
    private fun ExchangeScope.canRemove(
        self: ExchangeTransferTool.Scope,
        writable: Set<ExchangeTransferTool.Scope>,
    ): Boolean = self in writable && exchangeToolGrantService.grantsRemovingTool(configName, grant.allowedTools)

    /**
     * One exchange scope, decided but not yet granted.
     *
     * [userCanWrite] and [access] answer two different questions and must not be folded into one.
     * The first is the invoking user's right on the directory, and it alone decides what the file
     * plugin builds. The second is what the prompt says about the scope, which also depends on the
     * agent's own allowlist: a scope restricted to read tools is described as read-only, but the
     * tools it did allow are still built from the user's rights. Deriving the plugin's `readOnly`
     * from the stance instead would make a write tool unreachable as soon as the allowlist names
     * one that [ExchangeIntegrationTypes.MUTATING_TOOLS] does not know.
     */
    private data class ExchangeScope(
        val root: Path,
        val configName: String,
        val grant: ExchangeGrant,
        val userCanWrite: Boolean,
        val access: ExchangeScopeGuidance.Access,
        val toolGuidance: String,
    )

    /**
     * The stance to describe for a scope: writable only when the user may write *and* the agent's
     * own allowlist left a tool to write with.
     */
    private fun accessFor(
        userCanWrite: Boolean,
        configName: String,
        grant: ExchangeGrant,
    ): ExchangeScopeGuidance.Access =
        ExchangeScopeGuidance.Access.forWrite(
            userCanWrite && exchangeToolGrantService.grantsMutatingTool(configName, grant.allowedTools),
        )

    private fun grantScope(
        scope: ExchangeScope,
        toolContext: ToolContext,
        withGuidance: Boolean,
    ): List<StandardTool<*>> =
        exchangeToolGrantService.grantTools(
            root = scope.root,
            readOnly = !scope.userCanWrite,
            configName = scope.configName,
            allowedTools = scope.grant.allowedTools,
            toolContext = toolContext,
            scopeGuidance = scope.toolGuidance.takeIf { withGuidance },
        )

    /**
     * The case scope of this run, or null when the agent was not granted it or the run has no live
     * case (a definition preview).
     *
     * The run's own directory needs no permission query: the invoking user already holds Case WRITE
     * on that case to have reached this point. A directory owned by *another* case, a family's
     * shared workspace, additionally requires that user's permission on the owner, and is read-only
     * without WRITE on both, because delegation does not confer its rights.
     */
    private fun resolveCaseScope(
        integrations: Map<String, List<String>?>?,
        context: AgentExecutionContext,
    ): ExchangeScope? {
        val caseGrant = exchangeToolGrantService.resolveCaseGrant(integrations)
        val caseId = context.caseId
        val caseCreatedAt = context.caseCreatedAt
        return when {
            caseGrant == null || caseId == null || caseCreatedAt == null -> null
            else -> caseScope(caseGrant, caseId, caseCreatedAt, context)
        }
    }

    private fun caseScope(
        caseGrant: ExchangeGrant,
        caseId: UUID,
        caseCreatedAt: Instant,
        context: AgentExecutionContext,
    ): ExchangeScope? {
        // The agent gets read/write on the case exchange by design (it produces files during a run).
        // User-facing write is separately gated: the exchange upload/delete endpoints require Case
        // WRITE via @PreAuthorize, and the manifest exposes the computed ExchangeCapability.
        // A directory owned by another case (a family's shared workspace) also requires the
        // invoking user's permission on that owner: delegation does not confer its rights.
        val root = exchangeRootResolver.resolve(caseId, context.namespaceId, caseCreatedAt)
        val userId = context.userId?.toString()
        val canRead =
            root.ownerCaseId == caseId || exchangeCapabilityService.canAccessCase(userId, caseId, root, Action.READ)
        return when {
            !canRead -> {
                null
            }

            else -> {
                val canWrite =
                    root.ownerCaseId == caseId ||
                        exchangeCapabilityService.canAccessCase(userId, caseId, root, Action.WRITE)
                ExchangeScope(
                    root = root.requireUsable(),
                    configName = ExchangeIntegrationTypes.CASE_CONFIG_NAME,
                    grant = caseGrant,
                    userCanWrite = canWrite,
                    access = accessFor(canWrite, ExchangeIntegrationTypes.CASE_CONFIG_NAME, caseGrant),
                    toolGuidance = ExchangeScopeGuidance.CASE_TOOL_GUIDANCE,
                )
            }
        }
    }

    /**
     * The project scope of this run, or null when the agent was not granted it, the case belongs to no project, the
     * run has no identified user, or that user does not read the project. A guest of the project never reaches
     * here in practice (a guest never starts an agent turn), and would get it read-only: the write right is the
     * right to contribute to the project, not the project ADMIN right, because a plain member writes the project
     * memory. Fail-closed: a run without a [projectAccessPolicy] never gets the scope.
     */
    private fun resolveProjectScope(
        integrations: Map<String, List<String>?>?,
        context: AgentExecutionContext,
    ): ExchangeScope? {
        val policy = projectAccessPolicy
        val projectId = context.projectId
        val userId = context.userId
        // The permission queries run only once every condition that is free holds.
        val grant =
            when {
                policy == null || projectId == null || userId == null -> null
                else -> exchangeToolGrantService.resolveProjectGrant(integrations)
            }
        return when {
            grant == null || policy == null || projectId == null || userId == null -> null
            !policy.canRead(userId, projectId) -> null
            else -> {
                val canWrite = policy.canContribute(userId, projectId)
                ExchangeScope(
                    root = exchangeStorageService.projectRoot(context.namespaceId, projectId),
                    configName = ExchangeIntegrationTypes.PROJECT_CONFIG_NAME,
                    grant = grant,
                    userCanWrite = canWrite,
                    access = accessFor(canWrite, ExchangeIntegrationTypes.PROJECT_CONFIG_NAME, grant),
                    toolGuidance = ExchangeScopeGuidance.PROJECT_TOOL_GUIDANCE,
                )
            }
        }
    }

    /**
     * The namespace scope of this run, or null when the agent was not granted it or the invoking
     * user does not hold Namespace READ, the floor every REST namespace-file endpoint enforces via
     * `@PreAuthorize`. A run without an identified user is denied fail-closed, so a definition
     * preview resolved without a user reports no namespace exchange tools. Read/write when that
     * user also holds Namespace WRITE (admin, super-admin included), read-only otherwise.
     */
    private fun resolveNamespaceScope(
        integrations: Map<String, List<String>?>?,
        context: AgentExecutionContext,
    ): ExchangeScope? {
        val namespaceGrant = exchangeToolGrantService.resolveNamespaceGrant(integrations)
        // The agent inherits the invoking user's namespace rights. Namespace READ is the floor the
        // REST namespace-file endpoints already enforce via @PreAuthorize, so the agent path must
        // hold it too: a user with only a direct Case edge must not read the whole namespace
        // exchange through an agent. A run without an identified user is denied fail-closed. The
        // permission queries run only once the grant stands, so a scope nobody was granted costs
        // no permission query.
        val namespaceUserId = context.userId?.toString()
        return when {
            namespaceGrant == null || namespaceUserId == null -> null
            else -> namespaceScope(namespaceGrant, namespaceUserId, context)
        }
    }

    private fun namespaceScope(
        namespaceGrant: ExchangeGrant,
        namespaceUserId: String,
        context: AgentExecutionContext,
    ): ExchangeScope? {
        val userCanReadNamespace =
            exchangeCapabilityService.canRead(
                userId = namespaceUserId,
                entityType = EntityType.NAMESPACE,
                entityId = context.namespaceId.toString(),
            )
        return when {
            !userCanReadNamespace -> {
                null
            }

            else -> {
                // Read/write for a namespace admin (Namespace WRITE, super-admin included),
                // read-only for a plain member.
                val userCanWriteNamespace =
                    exchangeCapabilityService.canWrite(
                        userId = namespaceUserId,
                        entityType = EntityType.NAMESPACE,
                        entityId = context.namespaceId.toString(),
                    )
                ExchangeScope(
                    root = exchangeStorageService.namespaceRoot(context.namespaceId),
                    configName = ExchangeIntegrationTypes.NAMESPACE_CONFIG_NAME,
                    grant = namespaceGrant,
                    userCanWrite = userCanWriteNamespace,
                    access =
                        accessFor(
                            userCanWriteNamespace,
                            ExchangeIntegrationTypes.NAMESPACE_CONFIG_NAME,
                            namespaceGrant,
                        ),
                    toolGuidance = ExchangeScopeGuidance.NAMESPACE_TOOL_GUIDANCE,
                )
            }
        }
    }

    /**
     * Static-secret fallback used when no per-user Credential row exists: synthesised in memory
     * from the resolved [setting], never persisted. OAuth types are never synthesised — their
     * credentials only come from [OAuthFlowService].
     */
    private fun staticCredentialFor(
        userId: UUID,
        setting: AuthSetting,
    ): Credential? = if (setting.authType in OAUTH_AUTH_TYPES) null else staticCredentialFactory.fromAuthSetting(userId, setting)

    companion object : KLogging() {
        private val OAUTH_AUTH_TYPES =
            setOf(
                AuthType.OAUTH_DISCOVERABLE,
                AuthType.OAUTH_REGISTERED,
                AuthType.OAUTH_CUSTOM,
                AuthType.OAUTH_MCP_DISCOVERABLE,
            )

        /** Enough reachable names to correct a selector by hand; a large namespace must not flood the log. */
        private const val DELEGATION_CANDIDATES_LOGGED = 20

        /** Stand-ins for a LOOP agent in a namespace without any AiModel: the loop never reads them. */
        private val LOOP_SENTINEL_PROVIDER =
            AiProvider(
                metadata = EntityMetadata(id = UUID(0, 0)),
                name = AgentLoop.PROVIDER_NAME,
                apiType = AiApiType.OpenAI,
            )
        private val LOOP_SENTINEL_MODEL =
            AiModel(
                aiProviderId = UUID(0, 0),
                apiModelName = AgentLoop.MODEL_NAME,
                alias = AgentLoop.MODEL_NAME,
            )

        /**
         * Appended to the instructions of an agent with `subAgents` that runs in a case without delegation. It only
         * removes a capability: the scope of the work stays the one of the agent and of its task. The agent does with
         * its own tools what belongs to its mission, and must not work around the restriction (another way to start
         * an agent or a case); what it cannot do itself, it reports instead of skipping silently.
         */
        internal const val DELEGATION_DISABLED_NOTICE =
            "\n## Delegation disabled\n" +
                "Delegation to sub-agents is not available in this case: you have no delegation tool. " +
                "Your mission and its scope are unchanged: do yourself, with your own tools, the work that belongs " +
                "to your task. Do not work around this restriction, for example by starting another agent or case " +
                "by other means. If a part of the task can only be done by another agent, leave it out and say in " +
                "your answer which part and which agent or role it belongs to."
    }
}
