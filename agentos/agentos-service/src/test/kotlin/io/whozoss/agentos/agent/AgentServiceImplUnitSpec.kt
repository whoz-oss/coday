package io.whozoss.agentos.agent

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.agentConfig.AgentDocumentResolver
import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.auth.AuthService
import io.whozoss.agentos.auth.AuthServiceFactory
import io.whozoss.agentos.auth.OAuthFlowService
import io.whozoss.agentos.auth.StaticCredentialFactory
import io.whozoss.agentos.authSetting.ApiKeyAuthSetting
import io.whozoss.agentos.authSetting.BearerTokenAuthSetting
import io.whozoss.agentos.authSetting.OAuthRegisteredAuthSetting
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.CaseLiveView
import io.whozoss.agentos.chat.ChatClientProvider
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.configAgent.ConfigToolGrantService
import io.whozoss.agentos.delegation.DelegationTool
import io.whozoss.agentos.delegation.SubCaseManager
import io.whozoss.agentos.exchange.DefaultExchangeRootResolver
import io.whozoss.agentos.exchange.ExchangeCapabilityService
import io.whozoss.agentos.exchange.ExchangeGrant
import io.whozoss.agentos.exchange.ExchangeIntegrationTypes
import io.whozoss.agentos.exchange.ExchangeRootResolver
import io.whozoss.agentos.exchange.ExchangeScopeGuidance
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.exchange.ExchangeToolGrantService
import io.whozoss.agentos.exchange.ExchangeToolsConfigProperties
import io.whozoss.agentos.exchange.ExchangeTransferTool
import io.whozoss.agentos.exchange.ResolvedExchangeRoot
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.metrics.ToolMetricsService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import io.whozoss.agentos.sdk.auth.CredentialProvider
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.credential.CredentialType
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolPlugin
import io.whozoss.agentos.skill.Skill
import io.whozoss.agentos.skill.SkillService
import io.whozoss.agentos.skill.SkillToolGrantService
import io.whozoss.agentos.tool.ToolRegistryService
import io.whozoss.agentos.tool.ToolResolution
import io.whozoss.agentos.tool.ToolResolverService
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.IdCompressorService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.springframework.ai.chat.client.ChatClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AgentServiceImplUnitSpec : StringSpec() {
    private val chatClientProvider: ChatClientProvider = mockk()
    private val toolResolverService: ToolResolverService = mockk()
    private val aiModelService: AiModelService = mockk()
    private val aiProviderService: AiProviderService = mockk()
    private val agentModelResolver = AgentModelResolver(aiModelService, aiProviderService)
    private val namespaceService: NamespaceService = mockk()
    private val integrationConfigService: IntegrationConfigService = mockk(relaxed = true)
    private val userService: UserService = mockk(relaxed = true)
    private val agentConfigService: AgentConfigService = mockk()
    private val intentionGenerator: AgentIntentionGenerator = mockk(relaxed = true)
    private val confirmationManager: ConfirmationManager = mockk(relaxed = true)
    private val testObjectMapper = ObjectMapper()
    private val toolRegistryService: ToolRegistryService = mockk(relaxed = true)
    private val toolMetricsService: ToolMetricsService = mockk(relaxed = true)
    private val caseEventService: CaseEventService = mockk(relaxed = true)
    private val authServiceFactory: AuthServiceFactory = mockk(relaxed = true)
    private val oAuthFlowService: OAuthFlowService = mockk(relaxed = true)

    // Strict: the static fallback must only run on the exact path under test (non-OAuth type, no
    // per-user row). A relaxed mock would silently return a Credential and mask a wrong dispatch.
    private val staticCredentialFactory: StaticCredentialFactory = mockk()
    private val agentDocumentResolver: AgentDocumentResolver = mockk(relaxed = true)
    private val skillService: SkillService = mockk(relaxed = true)
    private val skillToolGrantService: SkillToolGrantService = SkillToolGrantService()
    private val configToolGrantService: ConfigToolGrantService =
        mockk { every { grantTools(any(), any(), any(), any(), any()) } returns emptyList() }
    private val exchangeStorageService: ExchangeStorageService = mockk(relaxed = true)
    private val exchangeCapabilityService: ExchangeCapabilityService = mockk(relaxed = true)

    // Strict on purpose: only the tests about the project scope declare what it answers.
    private val projectAccessPolicy: io.whozoss.agentos.project.ProjectAccessPolicy = mockk()
    // Default resolution, which a test can replace with a directory owned by another case.
    private var sharedRoot: ResolvedExchangeRoot? = null
    private val defaultRootResolver = DefaultExchangeRootResolver(exchangeStorageService)
    private val exchangeRootResolver: ExchangeRootResolver =
        object : ExchangeRootResolver by defaultRootResolver {
            override fun resolve(
                caseId: UUID,
                namespaceId: UUID,
                caseCreatedAt: java.time.Instant,
            ): ResolvedExchangeRoot = sharedRoot ?: defaultRootResolver.resolve(caseId, namespaceId, caseCreatedAt)
        }

    // Strict on purpose: a relaxed mock would return a non-null ExchangeGrant and silently grant the
    // exchange in every unrelated test. The defaults stubbed in init deny both scopes.
    private val exchangeToolGrantService: ExchangeToolGrantService = mockk()
    private val agentService =
        AgentServiceImpl(
            chatClientProvider = chatClientProvider,
            toolResolverService = toolResolverService,
            agentModelResolver = agentModelResolver,
            namespaceService = namespaceService,
            integrationConfigService = integrationConfigService,
            userService = userService,
            agentConfigService = agentConfigService,
            intentionGenerator = intentionGenerator,
            confirmationManager = confirmationManager,
            objectMapper = testObjectMapper,
            toolRegistryService = toolRegistryService,
            toolMetricsService = toolMetricsService,
            caseEventService = caseEventService,
            authServiceFactory = authServiceFactory,
            oAuthFlowService = oAuthFlowService,
            staticCredentialFactory = staticCredentialFactory,
            exchangeStorageService = exchangeStorageService,
            exchangeCapabilityService = exchangeCapabilityService,
            exchangeToolGrantService = exchangeToolGrantService,
            agentDocumentResolver = agentDocumentResolver,
            skillService = skillService,
            skillToolGrantService = skillToolGrantService,
            configToolGrantService = configToolGrantService,
            idCompressorService = IdCompressorService(),
            agentConfigProperties = AgentConfigProperties(delegationTimeoutSeconds = 2),
            limitsConfig = LimitsConfigProperties(),
            exchangeRootResolver = exchangeRootResolver,
            loopWorkflowRunnerService = mockk(relaxed = true),
            projectAccessPolicy = projectAccessPolicy,
        )

    private val namespaceId: UUID = UUID.randomUUID()
    private val noToolResolution = ToolResolution(tools = emptyList(), failedIntegrations = emptyList())

    /** An [AgentServiceImpl] wired like [agentService] but with the REAL [ToolResolverService] over [toolRegistryService]. */
    private fun realToolResolverAgentService(): AgentServiceImpl =
        AgentServiceImpl(
            chatClientProvider = chatClientProvider,
            toolResolverService = ToolResolverService(toolRegistryService),
            agentModelResolver = agentModelResolver,
            namespaceService = namespaceService,
            integrationConfigService = integrationConfigService,
            userService = userService,
            agentConfigService = agentConfigService,
            intentionGenerator = intentionGenerator,
            confirmationManager = confirmationManager,
            objectMapper = testObjectMapper,
            toolRegistryService = toolRegistryService,
            toolMetricsService = toolMetricsService,
            caseEventService = caseEventService,
            authServiceFactory = authServiceFactory,
            oAuthFlowService = oAuthFlowService,
            staticCredentialFactory = staticCredentialFactory,
            exchangeStorageService = exchangeStorageService,
            exchangeCapabilityService = exchangeCapabilityService,
            exchangeToolGrantService = exchangeToolGrantService,
            agentDocumentResolver = agentDocumentResolver,
            skillService = skillService,
            skillToolGrantService = skillToolGrantService,
            configToolGrantService = configToolGrantService,
            idCompressorService = IdCompressorService(),
            agentConfigProperties = AgentConfigProperties(),
            limitsConfig = LimitsConfigProperties(),
            exchangeRootResolver = exchangeRootResolver,
            loopWorkflowRunnerService = mockk(relaxed = true),
        )

    /** An [AgentServiceImpl] wired like [agentService] but with the given [recorder] of personal integration uses. */
    private fun recorderAgentService(recorder: io.whozoss.agentos.caseFlow.PersonalIntegrationUseRecorder): AgentServiceImpl =
        AgentServiceImpl(
            chatClientProvider = chatClientProvider,
            toolResolverService = toolResolverService,
            agentModelResolver = agentModelResolver,
            namespaceService = namespaceService,
            integrationConfigService = integrationConfigService,
            userService = userService,
            agentConfigService = agentConfigService,
            intentionGenerator = intentionGenerator,
            confirmationManager = confirmationManager,
            objectMapper = testObjectMapper,
            toolRegistryService = toolRegistryService,
            toolMetricsService = toolMetricsService,
            caseEventService = caseEventService,
            authServiceFactory = authServiceFactory,
            oAuthFlowService = oAuthFlowService,
            staticCredentialFactory = staticCredentialFactory,
            exchangeStorageService = exchangeStorageService,
            exchangeCapabilityService = exchangeCapabilityService,
            exchangeToolGrantService = exchangeToolGrantService,
            agentDocumentResolver = agentDocumentResolver,
            skillService = skillService,
            skillToolGrantService = skillToolGrantService,
            configToolGrantService = configToolGrantService,
            idCompressorService = IdCompressorService(),
            agentConfigProperties = AgentConfigProperties(),
            limitsConfig = LimitsConfigProperties(),
            exchangeRootResolver = exchangeRootResolver,
            loopWorkflowRunnerService = mockk(relaxed = true),
            personalIntegrationUseRecorder = recorder,
        )

    /** An [AgentServiceImpl] wired like [agentService] but with the given [memories] component. */
    private fun memoryAgentService(memories: io.whozoss.agentos.memory.AgentMemoryContext): AgentServiceImpl =
        AgentServiceImpl(
            chatClientProvider = chatClientProvider,
            toolResolverService = toolResolverService,
            agentModelResolver = agentModelResolver,
            namespaceService = namespaceService,
            integrationConfigService = integrationConfigService,
            userService = userService,
            agentConfigService = agentConfigService,
            intentionGenerator = intentionGenerator,
            confirmationManager = confirmationManager,
            objectMapper = testObjectMapper,
            toolRegistryService = toolRegistryService,
            toolMetricsService = toolMetricsService,
            caseEventService = caseEventService,
            authServiceFactory = authServiceFactory,
            oAuthFlowService = oAuthFlowService,
            staticCredentialFactory = staticCredentialFactory,
            exchangeStorageService = exchangeStorageService,
            exchangeCapabilityService = exchangeCapabilityService,
            exchangeToolGrantService = exchangeToolGrantService,
            agentDocumentResolver = agentDocumentResolver,
            skillService = skillService,
            skillToolGrantService = skillToolGrantService,
            configToolGrantService = configToolGrantService,
            idCompressorService = IdCompressorService(),
            agentConfigProperties = AgentConfigProperties(),
            limitsConfig = LimitsConfigProperties(),
            exchangeRootResolver = exchangeRootResolver,
            loopWorkflowRunnerService = mockk(relaxed = true),
            agentMemoryContext = memories,
        )

    private val aiProviderId: UUID = UUID.randomUUID()
    private val caseId: UUID = UUID.randomUUID()
    private val caseCreatedAt: Instant = Instant.parse("2025-12-15T10:30:00Z")
    private val context =
        AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, caseCreatedAt = caseCreatedAt)
    private val namespace =
        Namespace(
            metadata = EntityMetadata(id = namespaceId),
            name = "engineering",
            description = "Engineering namespace for backend services",
        )

    private fun providerConfig(
        apiKey: String? = "sk-ant-test",
        apiType: AiApiType = AiApiType.Anthropic,
    ) = AiProvider(
        metadata = EntityMetadata(id = aiProviderId),
        namespaceId = namespaceId,
        name = "anthropic-prod",
        apiType = apiType,
        baseUrl = "https://api.anthropic.com",
        apiKey = apiKey,
    )

    private fun modelConfig(
        apiName: String = "claude-sonnet-4-5",
        alias: String? = "sonnet",
        priority: Int = 0,
        temperature: Double? = null,
        maxCompletionTokens: Int? = null,
        reasoningEffort: ReasoningEffort? = null,
        supportsAdvancedExecution: Boolean = false,
    ) = AiModel(
        metadata = EntityMetadata(id = UUID.randomUUID()),
        aiProviderId = aiProviderId,
        namespaceId = namespaceId,
        apiModelName = apiName,
        alias = alias,
        priority = priority,
        temperature = temperature,
        maxCompletionTokens = maxCompletionTokens,
        reasoningEffort = reasoningEffort,
        supportsAdvancedExecution = supportsAdvancedExecution,
    )

    private fun agentConfig(
        name: String = "my-agent",
        instructions: String? = null,
        modelName: String? = "sonnet",
    ) = AgentConfig(
        metadata = EntityMetadata(id = UUID.randomUUID()),
        namespaceId = namespaceId,
        name = name,
        instructions = instructions,
        modelName = modelName,
    )

    /**
     * Runs [AgentServiceImpl.findAgentByName] with the minimal stubbing needed to reach tool
     * resolution and returns the `credentialProviderFactory` it handed to the resolver.
     */
    private suspend fun captureCredentialProviderFactory(
        context: AgentExecutionContext,
        agentName: String,
    ): (String) -> CredentialProvider? {
        val factorySlot = slot<(String) -> CredentialProvider?>()
        every {
            toolResolverService.resolveToolsForRun(
                agentIntegrations = any(),
                context = any(),
                allIntegrationConfigs = any(),
                credentialProviderFactory = capture(factorySlot),
            )
        } returns noToolResolution
        val config = agentConfig(name = agentName, modelName = "sonnet")
        val userId = context.userId
        if (userId != null) {
            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, agentName)
            } returns listOf(config)
            every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns providerConfig()
            every { userService.findById(userId) } returns null
        } else {
            every { agentConfigService.findByName(namespaceId, agentName) } returns config
        }
        every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
        every { aiProviderService.getById(aiProviderId) } returns providerConfig()
        every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)
        every { integrationConfigService.findEffective(namespaceId, userId) } returns emptyList()

        agentService.findAgentByName(agentName, context)

        return factorySlot.captured
    }

    /**
     * Runs [service]'s [AgentServiceImpl.findAgentByName] with the minimal stubbing needed to reach tool resolution and
     * returns the `credentialProviderFactory` it handed to the resolver. Same as [captureCredentialProviderFactory], for
     * a service other than the shared one.
     */
    private suspend fun captureCredentialProviderFactory(
        service: AgentServiceImpl,
        context: AgentExecutionContext,
        agentName: String,
    ): (String) -> CredentialProvider? {
        val factorySlot = slot<(String) -> CredentialProvider?>()
        every {
            toolResolverService.resolveToolsForRun(
                agentIntegrations = any(),
                context = any(),
                allIntegrationConfigs = any(),
                credentialProviderFactory = capture(factorySlot),
            )
        } returns noToolResolution
        val config = agentConfig(name = agentName, modelName = "sonnet")
        val userId = context.userId
        if (userId != null) {
            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, agentName)
            } returns listOf(config)
            every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns providerConfig()
            every { userService.findById(userId) } returns null
        } else {
            every { agentConfigService.findByName(namespaceId, agentName) } returns config
        }
        every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
        every { aiProviderService.getById(aiProviderId) } returns providerConfig()
        every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)
        every { integrationConfigService.findEffective(namespaceId, userId) } returns emptyList()

        service.findAgentByName(agentName, context)

        return factorySlot.captured
    }

    init {
        every {
            toolResolverService.resolveToolsForRun(
                agentIntegrations = any(),
                context = any(),
                allIntegrationConfigs = any(),
                credentialProviderFactory = any(),
            )
        } returns noToolResolution
        // dedupToolsByName is the shared collision-reconciler; identity is fine (no collisions in these tests).
        every { toolResolverService.dedupToolsByName(any()) } answers { firstArg() }
        // Both exchange scopes are denied unless a test says otherwise, mirroring the shipped defaults.
        every { exchangeToolGrantService.resolveCaseGrant(any()) } returns null
        every { exchangeToolGrantService.resolveNamespaceGrant(any()) } returns null
        every { exchangeToolGrantService.resolveProjectGrant(any()) } returns null
        every { exchangeToolGrantService.grantTools(any(), any(), any(), any(), any(), any()) } returns emptyList()
        every { exchangeToolGrantService.transferDenyPatterns() } returns listOf("*.key")

        every { namespaceService.findById(namespaceId) } returns namespace
        every { integrationConfigService.findByParent(any()) } returns emptyList()
        every { integrationConfigService.findEffective(any(), null) } returns emptyList()
        every { userService.findById(any()) } returns null
        // No plugin contributes a namespace description by default
        every { toolRegistryService.findPlugin(any()) } returns null
        // reconciliation services are relaxed mocks — return the base entity unchanged (passthrough) by default

        // Re-establish the default findEffective(any(), null) stub before EVERY test, not just once
        // at spec construction. Several tests below override this stub with a specific set of
        // IntegrationConfigs to exercise the redirectGuideline merge; without this per-test reset,
        // a test whose assertions fail before it can restore the stub itself would leak that
        // override into whichever test runs next, making test order significant. Scoped strictly to
        // findEffective(any(), null) — this spec does not use a blanket clearAllMocks() because
        // several other mocks (e.g. namespaceService, toolRegistryService) are also stubbed once
        // above and rely on surviving across tests.
        beforeTest {
            every { integrationConfigService.findEffective(any(), null) } returns emptyList()
            // A granted scope has a way to write unless a test says otherwise; the one that does is
            // "a scope restricted to read tools is not named as the write target" below.
            every { exchangeToolGrantService.grantsMutatingTool(any(), any()) } returns true
            // ... and a way to remove a file, which a cross-scope move needs on its source scope.
            every { exchangeToolGrantService.grantsRemovingTool(any(), any()) } returns true
        }

        // -------------------------------------------------------------------------
        // findAgentByName — AgentConfig-first resolution
        // -------------------------------------------------------------------------

        "delegation uses the server budget unless the delegating agent overrides it" {
            for ((overrideSeconds, expectedSeconds) in listOf(null to 2, 1 to 1)) {
                val config =
                    agentConfig(name = "timeout-parent").copy(
                        subAgents = listOf("child"),
                        delegationTimeoutSeconds = overrideSeconds,
                    )
                val model = modelConfig(alias = "sonnet")
                val provider = providerConfig()
                every { agentConfigService.findByName(namespaceId, "timeout-parent") } returns config
                every { agentConfigService.findByNamespace(namespaceId, withDisabled = false) } returns
                    listOf(
                        agentConfig(name = "child"),
                    )
                every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
                every { aiProviderService.getById(aiProviderId) } returns provider
                every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns mockk(relaxed = true)
                val manager = mockk<SubCaseManager>(relaxed = true)
                val runtime = mockk<CaseLiveView>()
                val childId = UUID.randomUUID()
                val status = MutableStateFlow(CaseStatus.RUNNING)
                every { runtime.id } returns childId
                every { runtime.status } returns status
                every { runtime.activityCount } returns 0L
                every { runtime.isToolRunning } returns false
                every { runtime.isRunning } returns false
                every { manager.startSubCase(any(), any(), any(), any(), any()) } returns runtime
                every { manager.interruptCase(childId) } answers { status.value = CaseStatus.IDLE }
                val agent = agentService.findAgentByName("timeout-parent", context, manager)
                val field = AgentSimple::class.java.getDeclaredField("tools").apply { isAccessible = true }
                val tool = (field.get(agent) as Collection<*>).filterIsInstance<DelegationTool>().single()
                runTest {
                    val started = testScheduler.currentTime
                    val result =
                        tool.execute(
                            DelegationTool.Args(listOf(DelegationTool.Delegation("child", "task"))),
                            ToolContext(
                                namespaceId = namespaceId,
                                userId = UUID.randomUUID(),
                                userExternalId = null,
                                caseEvents = emptyList(),
                                toolRequestId = "delegate-request",
                            ),
                        )
                    result.success shouldBe false
                    result.output shouldContain "Sub-case showed no activity for ${expectedSeconds}s and was stopped."
                    (testScheduler.currentTime - started) shouldBe expectedSeconds * 1000L
                    verify(exactly = 1) { manager.interruptCase(childId) }
                }
            }
        }

        "a run without a sub-case manager gets no delegation tool and tells an agent that had sub-agents" {
            for ((delegation, subAgents) in listOf(true to listOf("child"), false to listOf("child"), false to null)) {
                val name = "deleg-$delegation-${subAgents != null}"
                val config = agentConfig(name = name, instructions = "Delegate when useful.").copy(subAgents = subAgents)
                val model = modelConfig(alias = "sonnet")
                val provider = providerConfig()
                every { agentConfigService.findByName(namespaceId, name) } returns config
                every { agentConfigService.findByNamespace(namespaceId, withDisabled = false) } returns
                    listOf(agentConfig(name = "child"))
                every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
                every { aiProviderService.getById(aiProviderId) } returns provider
                every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns
                    mockk(relaxed = true)

                val agent =
                    agentService.findAgentByName(
                        name,
                        context,
                        mockk<SubCaseManager>(relaxed = true).takeIf { delegation },
                    ) as AgentSimple
                val field = AgentSimple::class.java.getDeclaredField("tools").apply { isAccessible = true }
                val delegationTools = (field.get(agent) as Collection<*>).filterIsInstance<DelegationTool>()

                delegationTools.size shouldBe if (delegation && subAgents != null) 1 else 0
                val told = (agent.instructions ?: "").contains("Delegation disabled")
                told shouldBe (!delegation && subAgents != null)
            }
        }

        "findAgentByName resolves from AgentConfig when one exists with matching name" {
            val config = agentConfig(name = "my-agent", instructions = "Be helpful.", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context)

            agent.name shouldBe "my-agent"
        }

        // -------------------------------------------------------------------------
        // File-exchange tool gating — what only AgentServiceImpl knows: the run's case id and the
        // invoking user's Namespace READ/WRITE rights. The enablement rules and the plugin config
        // node belong to ExchangeToolGrantService and are covered by its own spec.
        // -------------------------------------------------------------------------

        "case exchange is granted at the case root with read/write when a live case is present" {
            val caseRootPath = Path.of("/tmp/case-exchange-test")
            every { exchangeToolGrantService.resolveCaseGrant(any()) } returns ExchangeGrant(allowedTools = null)
            every { exchangeStorageService.caseRoot(namespaceId, caseId, any()) } returns caseRootPath

            val config =
                agentConfig(
                    name = "case-agent",
                    modelName = "sonnet",
                ).copy(integrations = mapOf("CASE_FILE_EXCHANGE" to null))
            every { agentConfigService.findByName(namespaceId, "case-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            agentService.findAgentByName("case-agent", context)

            // The agent's own integrations map must reach the grant service verbatim: a regression
            // passing e.g. null instead would let a default-on instance re-grant tools to an agent
            // that opted out.
            verify(exactly = 1) { exchangeToolGrantService.resolveCaseGrant(mapOf("CASE_FILE_EXCHANGE" to null)) }
            verify(exactly = 1) {
                exchangeToolGrantService.grantTools(
                    root = caseRootPath,
                    readOnly = false,
                    configName = "case-exchange",
                    allowedTools = null,
                    toolContext = any(),
                    // A single scope: nothing to arbitrate, so the plugin's own description stands.
                    scopeGuidance = null,
                )
            }
        }

        listOf(false to false, true to false, true to true).forEach { (canRead, canWrite) ->
            "shared case file tools follow the owner's permissions (read=$canRead, write=$canWrite)" {
                val ownerId = UUID.randomUUID()
                val root = ResolvedExchangeRoot(Path.of("/tmp/shared-case-test"), ownerId)
                sharedRoot = root
                try {
                    every { exchangeToolGrantService.resolveCaseGrant(any()) } returns ExchangeGrant(null)
                    every { exchangeCapabilityService.canAccessCase(any(), caseId, root, Action.READ) } returns canRead
                    every {
                        exchangeCapabilityService.canAccessCase(
                            any(),
                            caseId,
                            root,
                            Action.WRITE,
                        )
                    } returns canWrite
                    every { agentConfigService.findByName(namespaceId, "shared-agent") } returns
                        agentConfig(name = "shared-agent", modelName = "sonnet")
                    every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
                    every { aiProviderService.getById(aiProviderId) } returns providerConfig()
                    every {
                        chatClientProvider.getChatClient(
                            any(),
                            any(),
                            any(),
                            promptCacheTtl = any(),
                        )
                    } returns mockk<ChatClient>(relaxed = true)

                    agentService.findAgentByName("shared-agent", context)

                    verify(exactly = if (canRead) 1 else 0) {
                        exchangeToolGrantService.grantTools(
                            root.path,
                            !canWrite,
                            "case-exchange",
                            null,
                            any(),
                            null,
                        )
                    }
                } finally {
                    sharedRoot = null
                }
            }
        }

        "the per-tool allowlist carried by the grant is forwarded to the file-plugin grant" {
            val caseRootPath = Path.of("/tmp/case-exchange-allowlist-test")
            every { exchangeToolGrantService.resolveCaseGrant(any()) } returns ExchangeGrant(allowedTools = listOf("readFile"))
            every { exchangeStorageService.caseRoot(namespaceId, caseId, any()) } returns caseRootPath

            val config =
                agentConfig(name = "case-agent-filtered", modelName = "sonnet")
                    .copy(integrations = mapOf("CASE_FILE_EXCHANGE" to listOf("readFile")))
            every { agentConfigService.findByName(namespaceId, "case-agent-filtered") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            agentService.findAgentByName("case-agent-filtered", context)

            verify(exactly = 1) {
                exchangeToolGrantService.resolveCaseGrant(mapOf("CASE_FILE_EXCHANGE" to listOf("readFile")))
            }
            verify(exactly = 1) {
                exchangeToolGrantService.grantTools(
                    root = caseRootPath,
                    readOnly = false,
                    configName = "case-exchange",
                    allowedTools = listOf("readFile"),
                    toolContext = any(),
                    // A single scope: nothing to arbitrate, so the plugin's own description stands.
                    scopeGuidance = null,
                )
            }
        }

        "namespace exchange is denied without an identified user, and case is fail-closed without a live case id" {
            every { exchangeToolGrantService.resolveCaseGrant(any()) } returns ExchangeGrant(allowedTools = null)
            every { exchangeToolGrantService.resolveNamespaceGrant(any()) } returns ExchangeGrant(allowedTools = null)

            val config =
                agentConfig(name = "ns-agent", modelName = "sonnet").copy(
                    integrations =
                        mapOf(
                            "CASE_FILE_EXCHANGE" to null,
                            "NAMESPACE_FILE_EXCHANGE" to null,
                        ),
                )
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()

            agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null)

            // The grant service still receives the agent's exact integrations map...
            verify(exactly = 1) {
                exchangeToolGrantService.resolveNamespaceGrant(
                    mapOf("CASE_FILE_EXCHANGE" to null, "NAMESPACE_FILE_EXCHANGE" to null),
                )
            }
            // ...but Namespace READ cannot be established without an identified user, so the
            // namespace grant is denied fail-closed before any permission query; and with no live
            // case id the case scope is not granted either. Nothing may be built.
            verify(exactly = 0) { exchangeCapabilityService.canRead(any(), any(), any()) }
            verify(exactly = 0) { exchangeToolGrantService.grantTools(any(), any(), any(), any(), any(), any()) }
        }

        "namespace exchange is granted read-only when the user holds Namespace READ but not WRITE" {
            val nsRootPath = Path.of("/tmp/ns-exchange-ro-test")
            val readerId = UUID.randomUUID()
            every { exchangeToolGrantService.resolveNamespaceGrant(any()) } returns ExchangeGrant(allowedTools = null)
            every { exchangeStorageService.namespaceRoot(namespaceId) } returns nsRootPath
            every {
                exchangeCapabilityService.canRead(readerId.toString(), EntityType.NAMESPACE, namespaceId.toString())
            } returns true
            every {
                exchangeCapabilityService.canWrite(readerId.toString(), EntityType.NAMESPACE, namespaceId.toString())
            } returns false

            val config =
                agentConfig(name = "ns-reader", modelName = "sonnet")
                    .copy(integrations = mapOf("NAMESPACE_FILE_EXCHANGE" to null))
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { aiProviderService.resolveProvider(any(), any(), any()) } returns providerConfig()

            agentService.resolveDefinition(config.metadata.id, namespaceId, userId = readerId)

            verify(exactly = 1) {
                exchangeToolGrantService.grantTools(
                    root = nsRootPath,
                    readOnly = true,
                    configName = "namespace-exchange",
                    allowedTools = null,
                    toolContext = any(),
                    // A single scope: nothing to arbitrate, so the plugin's own description stands.
                    scopeGuidance = null,
                )
            }
        }

        "namespace exchange is denied when the user lacks Namespace READ, before any write check" {
            // The hole this closes: a user holding a direct Case edge without namespace membership
            // must not read the whole namespace exchange through an agent.
            val strangerId = UUID.randomUUID()
            every { exchangeToolGrantService.resolveNamespaceGrant(any()) } returns ExchangeGrant(allowedTools = null)
            every {
                exchangeCapabilityService.canRead(strangerId.toString(), EntityType.NAMESPACE, namespaceId.toString())
            } returns false

            val config =
                agentConfig(name = "ns-stranger", modelName = "sonnet")
                    .copy(integrations = mapOf("NAMESPACE_FILE_EXCHANGE" to null))
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { aiProviderService.resolveProvider(any(), any(), any()) } returns providerConfig()

            agentService.resolveDefinition(config.metadata.id, namespaceId, userId = strangerId)

            verify(exactly = 0) { exchangeCapabilityService.canWrite(any(), any(), any()) }
            verify(exactly = 0) { exchangeToolGrantService.grantTools(any(), any(), any(), any(), any(), any()) }
        }

        "namespace exchange is read/write when the invoking user holds Namespace WRITE" {
            val nsRootPath = Path.of("/tmp/ns-exchange-rw-test")
            val writerId = UUID.randomUUID()
            every { exchangeToolGrantService.resolveNamespaceGrant(any()) } returns ExchangeGrant(allowedTools = null)
            every { exchangeStorageService.namespaceRoot(namespaceId) } returns nsRootPath
            every {
                exchangeCapabilityService.canRead(writerId.toString(), EntityType.NAMESPACE, namespaceId.toString())
            } returns true
            every {
                exchangeCapabilityService.canWrite(writerId.toString(), EntityType.NAMESPACE, namespaceId.toString())
            } returns true

            val config =
                agentConfig(name = "ns-writer", modelName = "sonnet")
                    .copy(integrations = mapOf("NAMESPACE_FILE_EXCHANGE" to null))
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            // A non-null userId drives the provider-reconciliation overlay; keep it returning a real provider.
            every { aiProviderService.resolveProvider(any(), any(), any()) } returns providerConfig()

            agentService.resolveDefinition(config.metadata.id, namespaceId, userId = writerId)

            verify(exactly = 1) {
                exchangeToolGrantService.resolveNamespaceGrant(mapOf("NAMESPACE_FILE_EXCHANGE" to null))
            }
            verify(exactly = 1) {
                exchangeToolGrantService.grantTools(
                    root = nsRootPath,
                    readOnly = false,
                    configName = "namespace-exchange",
                    allowedTools = null,
                    toolContext = any(),
                    // A single scope: nothing to arbitrate, so the plugin's own description stands.
                    scopeGuidance = null,
                )
            }
        }

        // -------------------------------------------------------------------------
        // The `## File scopes` instructions block. The wording itself belongs to
        // ExchangeScopeGuidance and is covered by its own spec; what matters here is that the block
        // is emitted exactly for the runs that can get the choice wrong.
        // -------------------------------------------------------------------------

        /**
         * Grants both scopes to one run: a live case (from [context]) plus an invoking user holding
         * Namespace WRITE. Returns the instantiated agent so a test can read its instructions.
         */
        suspend fun agentWithBothScopes(
            name: String,
            namespaceWrite: Boolean,
        ): AgentSimple {
            val adminId = UUID.randomUUID()
            every { exchangeToolGrantService.resolveCaseGrant(any()) } returns ExchangeGrant(allowedTools = null)
            every { exchangeToolGrantService.resolveNamespaceGrant(any()) } returns ExchangeGrant(allowedTools = null)
            every { exchangeStorageService.caseRoot(namespaceId, caseId, any()) } returns Path.of("/tmp/both-case")
            every { exchangeStorageService.namespaceRoot(namespaceId) } returns Path.of("/tmp/both-ns")
            every {
                exchangeCapabilityService.canRead(adminId.toString(), EntityType.NAMESPACE, namespaceId.toString())
            } returns true
            every {
                exchangeCapabilityService.canWrite(adminId.toString(), EntityType.NAMESPACE, namespaceId.toString())
            } returns namespaceWrite

            val config =
                agentConfig(name = name, modelName = "sonnet").copy(
                    integrations = mapOf("CASE_FILE_EXCHANGE" to null, "NAMESPACE_FILE_EXCHANGE" to null),
                )
            // A context carrying a userId takes the deployed-for-this-user lookup, not findByName.
            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, adminId, name)
            } returns listOf(config)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { aiProviderService.resolveProvider(any(), any(), any()) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            return agentService.findAgentByName(name, context.copy(userId = adminId)) as AgentSimple
        }

        "both scopes granted: the block names them and makes the case the default target" {
            val instructions = agentWithBothScopes("both-scopes-agent", namespaceWrite = true).instructions ?: ""

            instructions shouldContain "## File scopes"
            instructions shouldContain "`case-exchange__`"
            instructions shouldContain "`namespace-exchange__`"
            instructions shouldContain "Work in the case scope by default"
            instructions shouldContain "Reach for the namespace scope only when the user asks you"
        }

        "both scopes granted: each write tool set carries its own scope sentence" {
            // The companion of "no sentence when only one scope is granted" below: the per-tool
            // sentence arbitrates between two surfaces, so it is written exactly when there are two.
            agentWithBothScopes("tool-sentence-agent", namespaceWrite = true)

            verify(exactly = 1) {
                exchangeToolGrantService.grantTools(
                    root = Path.of("/tmp/both-case"),
                    readOnly = false,
                    configName = "case-exchange",
                    allowedTools = null,
                    toolContext = any(),
                    scopeGuidance = ExchangeScopeGuidance.CASE_TOOL_GUIDANCE,
                )
            }
            verify(exactly = 1) {
                exchangeToolGrantService.grantTools(
                    root = Path.of("/tmp/both-ns"),
                    readOnly = false,
                    configName = "namespace-exchange",
                    allowedTools = null,
                    toolContext = any(),
                    scopeGuidance = ExchangeScopeGuidance.NAMESPACE_TOOL_GUIDANCE,
                )
            }
        }

        "a namespace member without WRITE is told the namespace scope is read-only" {
            // The admin case is the one that needs the prose; a member has no writable namespace tool
            // at all, so promising them one would make them try and fail.
            val instructions = agentWithBothScopes("member-scopes-agent", namespaceWrite = false).instructions ?: ""

            instructions shouldContain "## File scopes"
            instructions shouldContain "The namespace scope is read-only for you"
            instructions shouldNotContain "Reach for the namespace scope"
        }

        "a scope restricted to read tools is not named as the write target" {
            // The stance follows the agent's own allowlist, not only the user's rights. Told to write
            // in a case scope whose write tools it filtered out, the model would find no case tool,
            // reach for `namespace-exchange__editFiles`, and produce exactly the cross-scope write
            // this block exists to prevent.
            every {
                exchangeToolGrantService.grantsMutatingTool(ExchangeIntegrationTypes.CASE_CONFIG_NAME, any())
            } returns false

            val instructions = agentWithBothScopes("read-only-case-agent", namespaceWrite = true).instructions ?: ""

            instructions shouldContain "## File scopes"
            instructions shouldContain "The case scope is read-only for you on this run"
            instructions shouldNotContain "Work in the case scope by default"
            // The stance is prose. What the plugin builds still follows the user's rights alone, so a
            // write tool the allowlist did name is still granted: folding the two would make any
            // write tool absent from MUTATING_TOOLS un-grantable.
            verify {
                exchangeToolGrantService.grantTools(
                    any(),
                    false,
                    ExchangeIntegrationTypes.CASE_CONFIG_NAME,
                    any(),
                    any(),
                    any(),
                )
            }
        }

        /** Names of the combined tool set that reached the shared de-dup during [block]. */
        suspend fun combinedToolNames(block: suspend () -> Unit): List<String> {
            val combined = mutableListOf<List<StandardTool<*>>>()
            every { toolResolverService.dedupToolsByName(capture(combined)) } answers { firstArg() }
            block()
            return combined.last().map { it.name }
        }

        "both scopes writable: the transfer tool is granted" {
            val names = combinedToolNames { agentWithBothScopes("transfer-both-agent", namespaceWrite = true) }

            names shouldBe listOf(ExchangeTransferTool.TOOL_NAME)
        }

        "namespace read-only but case writable: the transfer tool is still granted" {
            val names = combinedToolNames { agentWithBothScopes("transfer-case-writable-agent", namespaceWrite = false) }

            names shouldBe listOf(ExchangeTransferTool.TOOL_NAME)
        }

        "a transfer move out of a scope whose allowlist cannot remove files is refused" {
            // [readFile, editFiles] can write into the case scope but not empty it: a move would remove the source.
            every {
                exchangeToolGrantService.grantsRemovingTool(ExchangeIntegrationTypes.CASE_CONFIG_NAME, any())
            } returns false
            val combined = mutableListOf<List<StandardTool<*>>>()
            every { toolResolverService.dedupToolsByName(capture(combined)) } answers { firstArg() }
            agentWithBothScopes("transfer-not-removable-agent", namespaceWrite = true)
            val transfer = combined.last().single { it.name == ExchangeTransferTool.TOOL_NAME } as ExchangeTransferTool
            val toolContext = ToolContext(namespaceId, null, null, emptyList())

            val move =
                transfer.execute(
                    ExchangeTransferTool.Input("case", "a.png", "namespace", "a.png", "move"),
                    toolContext,
                )

            move.success shouldBe false
            move.errorType shouldBe "SCOPE_READ_ONLY"
            // Nothing was touched: the refusal comes before any storage call.
            verify(exactly = 0) { exchangeStorageService.copyFile(any(), any(), any(), any()) }
        }

        "both scopes read-only: no transfer tool" {
            every {
                exchangeToolGrantService.grantsMutatingTool(ExchangeIntegrationTypes.CASE_CONFIG_NAME, any())
            } returns false

            val names = combinedToolNames { agentWithBothScopes("transfer-read-only-agent", namespaceWrite = false) }

            names.shouldBeEmpty()
        }

        "a single scope gets no transfer tool" {
            every { exchangeToolGrantService.resolveCaseGrant(any()) } returns ExchangeGrant(allowedTools = null)
            every { exchangeStorageService.caseRoot(namespaceId, caseId, any()) } returns Path.of("/tmp/case-only-transfer")
            every { agentConfigService.findByName(namespaceId, "transfer-single-agent") } returns
                agentConfig(name = "transfer-single-agent", modelName = "sonnet")
                    .copy(integrations = mapOf("CASE_FILE_EXCHANGE" to null))
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            val names = combinedToolNames { agentService.findAgentByName("transfer-single-agent", context) }

            names.shouldBeEmpty()
        }

        "no block and no tool sentence when only the case scope is granted" {
            // What keeps this change inert for every single-scope agent: with one file surface there
            // is nothing to arbitrate, so the run pays neither the tokens nor the risk, and the
            // write tools keep the file-plugin's own descriptions -- and with them the provider's
            // cached prompt prefix, which a changed description would invalidate.
            every { exchangeToolGrantService.resolveCaseGrant(any()) } returns ExchangeGrant(allowedTools = null)
            every { exchangeStorageService.caseRoot(namespaceId, caseId, any()) } returns Path.of("/tmp/case-only")

            val config =
                agentConfig(name = "case-only-agent", modelName = "sonnet")
                    .copy(integrations = mapOf("CASE_FILE_EXCHANGE" to null))
            every { agentConfigService.findByName(namespaceId, "case-only-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            val agent = agentService.findAgentByName("case-only-agent", context) as AgentSimple

            (agent.instructions ?: "") shouldNotContain "## File scopes"
            verify(exactly = 0) {
                exchangeToolGrantService.grantTools(
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    ExchangeScopeGuidance.CASE_TOOL_GUIDANCE,
                )
            }
        }

        // -------------------------------------------------------------------------
        // The project scope: granted only to a run of a project case whose user reads the project.
        // -------------------------------------------------------------------------

        /**
         * Runs an agent granted the case and project scopes, in a case of project [projectId] when it is not null.
         * [reads] and [contributes] are what the policy answers for the invoking user. Returns the agent.
         */
        suspend fun agentInProject(
            name: String,
            projectId: UUID?,
            reads: Boolean = true,
            contributes: Boolean = true,
        ): AgentSimple {
            val memberId = UUID.randomUUID()
            every { exchangeToolGrantService.resolveCaseGrant(any()) } returns ExchangeGrant(allowedTools = null)
            every { exchangeToolGrantService.resolveProjectGrant(any()) } returns ExchangeGrant(allowedTools = null)
            every { exchangeStorageService.caseRoot(namespaceId, caseId, any()) } returns Path.of("/tmp/proj-case")
            projectId?.let {
                every { exchangeStorageService.projectRoot(namespaceId, it) } returns Path.of("/tmp/proj-root")
                every { projectAccessPolicy.canRead(memberId, it) } returns reads
                every { projectAccessPolicy.canContribute(memberId, it) } returns contributes
            }
            val config =
                agentConfig(name = name, modelName = "sonnet").copy(
                    integrations = mapOf("CASE_FILE_EXCHANGE" to null, "PROJECT_FILE_EXCHANGE" to null),
                )
            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, memberId, name)
            } returns listOf(config)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { aiProviderService.resolveProvider(any(), any(), any()) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            return agentService.findAgentByName(name, context.copy(userId = memberId, projectId = projectId)) as AgentSimple
        }

        "in a project case, a member gets the project scope, writable, and the block names the memory" {
            val projectId = UUID.randomUUID()

            val instructions = agentInProject("project-member-agent", projectId).instructions ?: ""

            instructions shouldContain "## File scopes"
            instructions shouldContain "`project-exchange__`"
            // The exact wording of the memory paragraph, with and without the namespace scope, belongs to
            // ExchangeScopeGuidanceSpec: here, only what both wordings say.
            instructions shouldContain "in your context when"
            instructions shouldContain "`MEMORY.md` at the root of the"
            instructions shouldContain "`project-exchange` scope"
            verify(exactly = 1) {
                exchangeToolGrantService.grantTools(
                    root = Path.of("/tmp/proj-root"),
                    readOnly = false,
                    configName = "project-exchange",
                    allowedTools = null,
                    toolContext = any(),
                    scopeGuidance = ExchangeScopeGuidance.PROJECT_TOOL_GUIDANCE,
                )
            }
        }

        "a project reader who cannot contribute gets the project scope read-only" {
            val projectId = UUID.randomUUID()

            val instructions = agentInProject("project-reader-agent", projectId, contributes = false).instructions ?: ""

            instructions shouldContain "The project scope is read-only for you"
            verify(exactly = 1) {
                exchangeToolGrantService.grantTools(
                    root = Path.of("/tmp/proj-root"),
                    readOnly = true,
                    configName = "project-exchange",
                    allowedTools = any(),
                    toolContext = any(),
                    scopeGuidance = any(),
                )
            }
        }

        "a user who does not read the project gets no project scope" {
            val projectId = UUID.randomUUID()

            val instructions = agentInProject("project-stranger-agent", projectId, reads = false).instructions ?: ""

            instructions shouldNotContain "project-exchange"
            verify(exactly = 0) {
                exchangeToolGrantService.grantTools(any(), any(), "project-exchange", any(), any(), any())
            }
        }

        "a namespace-level case gets no project scope, and no project permission is asked" {
            val instructions = agentInProject("project-none-agent", projectId = null).instructions ?: ""

            instructions shouldNotContain "project-exchange"
            instructions shouldNotContain "## File scopes"
            verify(exactly = 0) { projectAccessPolicy.canRead(any(), any()) }
            verify(exactly = 0) { exchangeToolGrantService.resolveProjectGrant(any()) }
        }

        "namespace permissions are not queried when the namespace grant is denied" {
            // Locks the decision-before-permission order: canRead/canWrite are Neo4j lookups, and a
            // scope nobody was granted must not pay for them. Regressing to computing the rights up
            // front would make this fail.
            val config = agentConfig(name = "no-exchange-agent", modelName = "sonnet")
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { aiProviderService.resolveProvider(any(), any(), any()) } returns providerConfig()

            agentService.resolveDefinition(config.metadata.id, namespaceId, userId = UUID.randomUUID())

            verify(exactly = 0) { exchangeCapabilityService.canRead(any(), any(), any()) }
            verify(exactly = 0) { exchangeCapabilityService.canWrite(any(), any(), any()) }
        }

        "with the real grant service, no integrations key gets case tools on a default-on instance and [] gets none" {
            // Composes the REAL ExchangeToolGrantService so the AgentServiceImpl -> grant-service
            // seam is exercised end to end: a regression passing anything but the agent's own
            // integrations map would surface here as the opted-out agent regaining tools.
            val realGrantService =
                ExchangeToolGrantService(
                    // Namespace default off on purpose: this test is about the case scope, and the
                    // namespace one is separately gated on an identified user and Namespace READ.
                    properties =
                        ExchangeToolsConfigProperties(
                            caseEnabledByDefault = true,
                            namespaceEnabledByDefault = false,
                        ),
                    storageProperties = ExchangeStorageConfigProperties(),
                    reservedEntries = listOf(GitMetadataEntries()),
                    toolRegistryService = toolRegistryService,
                    toolResolverService = toolResolverService,
                    objectMapper = testObjectMapper,
                )
            val composedService =
                AgentServiceImpl(
                    chatClientProvider = chatClientProvider,
                    toolResolverService = toolResolverService,
                    agentModelResolver = agentModelResolver,
                    namespaceService = namespaceService,
                    integrationConfigService = integrationConfigService,
                    userService = userService,
                    agentConfigService = agentConfigService,
                    intentionGenerator = intentionGenerator,
                    confirmationManager = confirmationManager,
                    objectMapper = testObjectMapper,
                    toolRegistryService = toolRegistryService,
                    toolMetricsService = toolMetricsService,
                    oAuthFlowService = oAuthFlowService,
                    staticCredentialFactory = staticCredentialFactory,
                    caseEventService = caseEventService,
                    authServiceFactory = authServiceFactory,
                    exchangeStorageService = exchangeStorageService,
                    exchangeCapabilityService = exchangeCapabilityService,
                    exchangeToolGrantService = realGrantService,
                    agentDocumentResolver = agentDocumentResolver,
                    skillService = skillService,
                    skillToolGrantService = skillToolGrantService,
                    configToolGrantService = configToolGrantService,
                    idCompressorService = IdCompressorService(),
                    agentConfigProperties = AgentConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    exchangeRootResolver = exchangeRootResolver,
                    loopWorkflowRunnerService = mockk(relaxed = true),
                )
            val caseTool = mockk<StandardTool<*>>()
            every { caseTool.name } returns "case-exchange__readFile"
            every { caseTool.description } returns "read a file from the case exchange"
            val filePlugin = mockk<ToolPlugin>()
            every { filePlugin.provideTools(any(), "case-exchange", any()) } returns listOf(caseTool)
            every { toolRegistryService.findPlugin("FILE_ACCESS") } returns filePlugin
            every { toolResolverService.isToolAllowed(any(), any(), any()) } returns true
            // Capture what reaches the shared de-dup: the definitive combined tool set.
            val combinedTools = mutableListOf<List<StandardTool<*>>>()
            every { toolResolverService.dedupToolsByName(capture(combinedTools)) } answers { firstArg() }
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            // No integrations key at all: the platform default grants the case exchange.
            val silentRoot = Files.createTempDirectory("agent-exchange-compose").resolve("case-root")
            every { exchangeStorageService.caseRoot(namespaceId, caseId, any()) } returns silentRoot
            val silentConfig = agentConfig(name = "silent-agent", modelName = "sonnet")
            every { agentConfigService.findByName(namespaceId, "silent-agent") } returns silentConfig

            composedService.findAgentByName("silent-agent", context)

            combinedTools.last().map { it.name } shouldBe listOf("case-exchange__readFile")
            Files.exists(silentRoot) shouldBe true

            // An explicit [] opts out even on the default-on instance: no tools, no scope directory.
            val optedOutRoot = Files.createTempDirectory("agent-exchange-optout").resolve("case-root")
            every { exchangeStorageService.caseRoot(namespaceId, caseId, any()) } returns optedOutRoot
            val optedOutConfig =
                agentConfig(name = "opted-out-agent", modelName = "sonnet")
                    .copy(integrations = mapOf("CASE_FILE_EXCHANGE" to emptyList()))
            every { agentConfigService.findByName(namespaceId, "opted-out-agent") } returns optedOutConfig

            composedService.findAgentByName("opted-out-agent", context)

            combinedTools.last().shouldBeEmpty()
            Files.exists(optedOutRoot) shouldBe false
        }

        // WZ-31596: when advancedExecution=true, AgentAdvancedContext must receive the
        // injected ConfirmationManager + ObjectMapper, otherwise tools opting into the
        // confirmation flow throw IllegalStateException at runtime.
        "findAgentByName with advancedExecution=true wires confirmationManager into AgentAdvancedContext" {
            val config = agentConfig(name = "advanced-agent", modelName = "sonnet").copy(advancedExecution = true)
            val model = modelConfig(alias = "sonnet", supportsAdvancedExecution = true)
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "advanced-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("advanced-agent", context) as AgentAdvanced

            // Use reflection to read the private 'context' field — the wiring is the AC.
            val contextField = AgentAdvanced::class.java.getDeclaredField("context").apply { isAccessible = true }
            val advancedCtx = contextField.get(agent) as AgentAdvancedContext
            advancedCtx.confirmationManager.shouldNotBeNull()
            advancedCtx.confirmationManager shouldBe confirmationManager
        }

        "the built-in config tools come before an integration tool of the same name, so the de-dup keeps them" {
            val builtIn = mockk<StandardTool<*>>()
            every { builtIn.name } returns "AGENTOS_CONFIG__propose"
            val impostor = mockk<StandardTool<*>>()
            every { impostor.name } returns "AGENTOS_CONFIG__propose"
            every {
                toolResolverService.resolveToolsForRun(
                    agentIntegrations = any(),
                    context = any(),
                    allIntegrationConfigs = any(),
                    credentialProviderFactory = any(),
                )
            } returns ToolResolution(tools = listOf(impostor), failedIntegrations = emptyList())
            every { configToolGrantService.grantTools(any(), any(), any(), any(), any()) } returns listOf(builtIn)
            val combinedTools = mutableListOf<List<StandardTool<*>>>()
            every { toolResolverService.dedupToolsByName(capture(combinedTools)) } answers { firstArg() }
            every { agentConfigService.findByName(namespaceId, "config-agent") } returns
                agentConfig(name = "config-agent", modelName = "sonnet")
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            agentService.findAgentByName("config-agent", context)

            combinedTools.last().first { it.name == "AGENTOS_CONFIG__propose" } shouldBe builtIn
        }

        "findAgentByName uses AgentConfig instructions as base of system prompt" {
            val config =
                agentConfig(name = "my-agent", instructions = "Always respond in French.", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context) as AgentSimple

            agent.instructions shouldContain "Always respond in French."
        }

        "findAgentByName resolves model via AgentConfig.modelName" {
            val config = agentConfig(name = "my-agent", modelName = "opus")
            val model = modelConfig(apiName = "claude-opus-4-5", alias = "opus")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "opus") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            agentService.findAgentByName("my-agent", context)

            verify(exactly = 1) { aiModelService.findAiModel(namespaceId, "opus") }
            verify(exactly = 1) { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) }
        }

        "findAgentByName replaces the model reasoning effort with the case override" {
            val config = agentConfig(name = "my-agent", modelName = "astra")
            val model = modelConfig(apiName = "openai/gpt-6-astra", alias = "astra", reasoningEffort = ReasoningEffort.LOW)
            val provider = providerConfig(apiType = AiApiType.OpenAI)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "astra") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any(), promptCacheTtl = any()) } returns mockk(relaxed = true)

            agentService.findAgentByName("my-agent", context.copy(reasoningEffort = ReasoningEffort.XHIGH))

            verify(exactly = 1) {
                chatClientProvider.getChatClient(model.copy(reasoningEffort = ReasoningEffort.XHIGH), provider, any(), promptCacheTtl = any())
            }
        }

        "findAgentByName keeps the model reasoning effort when the case has no override" {
            val config = agentConfig(name = "my-agent", modelName = "astra")
            val model = modelConfig(apiName = "openai/gpt-6-astra", alias = "astra", reasoningEffort = ReasoningEffort.LOW)
            val provider = providerConfig(apiType = AiApiType.OpenAI)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "astra") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any(), promptCacheTtl = any()) } returns mockk(relaxed = true)

            agentService.findAgentByName("my-agent", context)

            verify(exactly = 1) { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) }
        }

        "findAgentByName applies the case reasoning effort to a model kept at NONE" {
            val config = agentConfig(name = "my-agent", modelName = "sol")
            val model = modelConfig(apiName = "gpt-6-sol", alias = "sol", reasoningEffort = ReasoningEffort.NONE)
            val provider = providerConfig(apiType = AiApiType.OpenAI)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sol") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any(), promptCacheTtl = any()) } returns mockk(relaxed = true)

            val agent = agentService.findAgentByName("my-agent", context.copy(reasoningEffort = ReasoningEffort.HIGH))

            agent.reasoningEffort shouldBe ReasoningEffort.HIGH
            agent.requestedReasoningEffort shouldBe ReasoningEffort.HIGH
            verify(exactly = 1) {
                chatClientProvider.getChatClient(model.copy(reasoningEffort = ReasoningEffort.HIGH), provider, any(), promptCacheTtl = any())
            }
        }

        "findAgentByName gives the agent the effort its provider receives, clamped where the API stops at high" {
            val config = agentConfig(name = "my-agent", modelName = "qwen")
            val model = modelConfig(apiName = "qwen3:4b", alias = "qwen", reasoningEffort = ReasoningEffort.LOW)
            val provider = providerConfig(apiType = AiApiType.Ollama)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "qwen") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any(), promptCacheTtl = any()) } returns mockk(relaxed = true)

            val agent = agentService.findAgentByName("my-agent", context.copy(reasoningEffort = ReasoningEffort.MAX))

            agent.reasoningEffort shouldBe ReasoningEffort.HIGH
            agent.requestedReasoningEffort shouldBe ReasoningEffort.MAX
            verify(exactly = 1) {
                chatClientProvider.getChatClient(model.copy(reasoningEffort = ReasoningEffort.MAX), provider, any(), promptCacheTtl = any())
            }
        }

        "findAgentByName applies the case reasoning effort to a model with none configured" {
            // An OpenAI-compatible router (Requesty) takes the effort for any model it routes.
            val config = agentConfig(name = "my-agent", modelName = "opus")
            val model = modelConfig(apiName = "anthropic/claude-opus-5-5", alias = "opus")
            val provider = providerConfig(apiType = AiApiType.OpenAI)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "opus") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any(), promptCacheTtl = any()) } returns mockk(relaxed = true)

            val agent = agentService.findAgentByName("my-agent", context.copy(reasoningEffort = ReasoningEffort.XHIGH))

            agent.reasoningEffort shouldBe ReasoningEffort.XHIGH
            agent.requestedReasoningEffort shouldBe ReasoningEffort.XHIGH
            verify(exactly = 1) {
                chatClientProvider.getChatClient(model.copy(reasoningEffort = ReasoningEffort.XHIGH), provider, any(), promptCacheTtl = any())
            }
        }

        "findAgentByName keeps the case reasoning effort as requested only when the provider takes none" {
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(apiName = "claude-sonnet-4-5", alias = "sonnet")
            val provider = providerConfig(apiType = AiApiType.Anthropic)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any(), promptCacheTtl = any()) } returns mockk(relaxed = true)

            val agent = agentService.findAgentByName("my-agent", context.copy(reasoningEffort = ReasoningEffort.XHIGH))

            agent.reasoningEffort shouldBe null
            agent.requestedReasoningEffort shouldBe ReasoningEffort.XHIGH
        }

        // -------------------------------------------------------------------------
        // Case-level model override: context.modelName -> agent modelName -> default
        // -------------------------------------------------------------------------

        "findAgentByName runs on the case model override instead of the agent's own model" {
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val overrideModel = modelConfig(apiName = "claude-opus-4-5", alias = "opus")
            val provider = providerConfig()

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "opus") } returns overrideModel
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any()) } returns mockk(relaxed = true)

            val agent = agentService.findAgentByName("my-agent", context.copy(modelName = "opus"))

            agent.llmModel shouldBe "claude-opus-4-5"
            verify(exactly = 1) { chatClientProvider.getChatClient(overrideModel, provider, any()) }
            // The agent's own model is not even looked up.
            verify(exactly = 0) { aiModelService.findAiModel(namespaceId, "sonnet") }
        }

        "findAgentByName keeps the agent's own model when the case has no model override" {
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any()) } returns mockk(relaxed = true)

            agentService.findAgentByName("my-agent", context.copy(modelName = null))

            verify(exactly = 1) { chatClientProvider.getChatClient(model, provider, any()) }
        }

        "findAgentByName falls back to the agent's own model when the case model override no longer resolves" {
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "deleted-model") } returns null
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any()) } returns mockk(relaxed = true)

            val agent = agentService.findAgentByName("my-agent", context.copy(modelName = "deleted-model"))

            agent.name shouldBe "my-agent"
            verify(exactly = 1) { chatClientProvider.getChatClient(model, provider, any()) }
        }

        "findAgentByName falls back to the default model when the override is gone and the agent names none" {
            val config = agentConfig(name = "my-agent", modelName = null)
            val defaultModel = modelConfig(alias = "default")
            val provider = providerConfig()

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "deleted-model") } returns null
            every { aiModelService.findAiModel(namespaceId) } returns defaultModel
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any()) } returns mockk(relaxed = true)

            agentService.findAgentByName("my-agent", context.copy(modelName = "deleted-model"))

            verify(exactly = 1) { chatClientProvider.getChatClient(defaultModel, provider, any()) }
        }

        "findAgentByName uses the case model override for an agent that names no model" {
            val config = agentConfig(name = "my-agent", modelName = null)
            val overrideModel = modelConfig(apiName = "claude-opus-4-5", alias = "opus")
            val provider = providerConfig()

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "opus") } returns overrideModel
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any()) } returns mockk(relaxed = true)

            agentService.findAgentByName("my-agent", context.copy(modelName = "opus"))

            verify(exactly = 1) { chatClientProvider.getChatClient(overrideModel, provider, any()) }
        }

        "findAgentByName applies the case reasoning effort on top of the case model override" {
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val overrideModel =
                modelConfig(apiName = "openai/gpt-6-astra", alias = "astra", reasoningEffort = ReasoningEffort.LOW)
            val provider = providerConfig(apiType = AiApiType.OpenAI)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "astra") } returns overrideModel
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(any(), provider, any()) } returns mockk(relaxed = true)

            val agent =
                agentService.findAgentByName(
                    "my-agent",
                    context.copy(modelName = "astra", reasoningEffort = ReasoningEffort.XHIGH),
                )

            agent.llmModel shouldBe "openai/gpt-6-astra"
            agent.reasoningEffort shouldBe ReasoningEffort.XHIGH
            verify(exactly = 1) {
                chatClientProvider.getChatClient(
                    overrideModel.copy(reasoningEffort = ReasoningEffort.XHIGH),
                    provider,
                    any(),
                )
            }
        }

        "an ADVANCED agent still needs the case model override to support advanced execution" {
            val config = agentConfig(name = "my-agent", modelName = "sonnet").copy(executionMode = ExecutionMode.ADVANCED)
            val overrideModel = modelConfig(alias = "small", supportsAdvancedExecution = false)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "small") } returns overrideModel
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()

            shouldThrow<AdvancedExecutionNotSupportedException> {
                agentService.findAgentByName("my-agent", context.copy(modelName = "small"))
            }.message shouldContain "'small'"
        }

        // -------------------------------------------------------------------------
        // Maximum tool rounds: the namespace override wins, the platform value is the fallback
        // -------------------------------------------------------------------------

        "findAgentByName gives a simple agent's chat client the namespace tool rounds" {
            every { namespaceService.findById(namespaceId) } returns namespace.copy(maxToolRounds = 250)
            every { agentConfigService.findByName(namespaceId, "rounds-simple") } returns
                agentConfig(name = "rounds-simple", modelName = "sonnet")
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            try {
                agentService.findAgentByName("rounds-simple", context)

                verify(exactly = 1) { chatClientProvider.getChatClient(any(), any(), any(), any(), 250, promptCacheTtl = any()) }
            } finally {
                every { namespaceService.findById(namespaceId) } returns namespace
            }
        }

        "findAgentByName caps an advanced agent at the namespace tool rounds" {
            every { namespaceService.findById(namespaceId) } returns namespace.copy(maxToolRounds = 250)
            every { agentConfigService.findByName(namespaceId, "rounds-advanced") } returns
                agentConfig(name = "rounds-advanced", modelName = "sonnet").copy(advancedExecution = true)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns
                modelConfig(alias = "sonnet", supportsAdvancedExecution = true)
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            try {
                val agent = agentService.findAgentByName("rounds-advanced", context) as AgentAdvanced

                val field = AgentAdvanced::class.java.getDeclaredField("maxIterations").apply { isAccessible = true }
                field.get(agent) shouldBe 250
                verify(exactly = 1) { chatClientProvider.getChatClient(any(), any(), any(), any(), 250, promptCacheTtl = any()) }
            } finally {
                every { namespaceService.findById(namespaceId) } returns namespace
            }
        }

        "findAgentByName falls back to the platform tool rounds when the namespace sets none" {
            val localService =
                AgentServiceImpl(
                    chatClientProvider = chatClientProvider,
                    toolResolverService = toolResolverService,
                    agentModelResolver = agentModelResolver,
                    namespaceService = namespaceService,
                    integrationConfigService = integrationConfigService,
                    userService = userService,
                    agentConfigService = agentConfigService,
                    intentionGenerator = intentionGenerator,
                    confirmationManager = confirmationManager,
                    objectMapper = testObjectMapper,
                    toolRegistryService = toolRegistryService,
                    toolMetricsService = toolMetricsService,
                    caseEventService = caseEventService,
                    authServiceFactory = authServiceFactory,
                    oAuthFlowService = oAuthFlowService,
                    staticCredentialFactory = staticCredentialFactory,
                    exchangeStorageService = exchangeStorageService,
                    exchangeCapabilityService = exchangeCapabilityService,
                    exchangeToolGrantService = exchangeToolGrantService,
                    agentDocumentResolver = agentDocumentResolver,
                    skillService = skillService,
                    skillToolGrantService = skillToolGrantService,
                    configToolGrantService = configToolGrantService,
                    idCompressorService = IdCompressorService(),
                    agentConfigProperties = AgentConfigProperties(),
                    limitsConfig = LimitsConfigProperties(agentMaxIterations = 7),
                    exchangeRootResolver = exchangeRootResolver,
                    loopWorkflowRunnerService = mockk(relaxed = true),
                )
            every { agentConfigService.findByName(namespaceId, "rounds-fallback") } returns
                agentConfig(name = "rounds-fallback", modelName = "sonnet").copy(advancedExecution = true)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns
                modelConfig(alias = "sonnet", supportsAdvancedExecution = true)
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            val agent = localService.findAgentByName("rounds-fallback", context) as AgentAdvanced

            val field = AgentAdvanced::class.java.getDeclaredField("maxIterations").apply { isAccessible = true }
            field.get(agent) shouldBe 7
            // The provider receives no override: it applies the platform value itself.
            verify(exactly = 1) { chatClientProvider.getChatClient(any(), any(), any(), any(), null, promptCacheTtl = any()) }
        }

        "resolveDefinition exposes the namespace tool rounds override, null when none" {
            val config = agentConfig(name = "rounds-definition", modelName = "sonnet")
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()

            agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null).maxToolRounds shouldBe null

            every { namespaceService.findById(namespaceId) } returns namespace.copy(maxToolRounds = 250)
            try {
                agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null).maxToolRounds shouldBe 250
            } finally {
                every { namespaceService.findById(namespaceId) } returns namespace
            }
        }

        "findAgentByName falls back to namespace default model when AgentConfig has no modelName" {
            val config = agentConfig(name = "my-agent", modelName = null)
            val defaultModel = modelConfig(alias = "default")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId) } returns defaultModel
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(defaultModel, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context)

            agent.name shouldBe "my-agent"
            verify(exactly = 1) { aiModelService.findAiModel(namespaceId) }
        }

        "findAgentByName resolution is case-insensitive for AgentConfig names" {
            val config = agentConfig(name = "My-Agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context)

            agent.name shouldBe "My-Agent"
        }

        "findAgentByName throws when no AgentConfig matches in the namespace" {
            every { agentConfigService.findByName(namespaceId, "unknown") } returns null

            shouldThrow<IllegalArgumentException> {
                agentService.findAgentByName("unknown", context)
            }
        }

        // -------------------------------------------------------------------------
        // Platform-level model and provider resolution
        //
        // A platform-level AiModel (namespaceId=null) backed by a platform-level
        // AiProvider (namespaceId=null, userId=null) must be usable from any namespace.
        // AgentServiceImpl.applyOverlaysToModel loads the provider via getById; when
        // userId is absent in the context it bypasses reconciliation and uses the
        // provider directly — so a platform provider must work unchanged.
        // -------------------------------------------------------------------------

        "findAgentByName resolves agent when model and provider are platform-level (namespaceId=null)" {
            val platformProviderId = UUID.randomUUID()
            val platformModel =
                AiModel(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    aiProviderId = platformProviderId,
                    namespaceId = null, // platform-level: inherited from platform AiProvider
                    apiModelName = "claude-sonnet-4-5",
                    alias = "default",
                    priority = 0,
                )
            val platformProvider =
                AiProvider(
                    metadata = EntityMetadata(id = platformProviderId),
                    namespaceId = null, // platform-level
                    userId = null,
                    name = "anthropic-platform",
                    apiType = AiApiType.Anthropic,
                    apiKey = "sk-platform-key",
                )
            val config = agentConfig(name = "my-agent", modelName = "default")
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "default") } returns platformModel
            every { aiProviderService.getById(platformProviderId) } returns platformProvider
            every { chatClientProvider.getChatClient(platformModel, platformProvider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context)

            agent.name shouldBe "my-agent"
            verify(exactly = 1) { chatClientProvider.getChatClient(platformModel, platformProvider, any(), promptCacheTtl = any()) }
        }

        "findAgentByName uses resolveProvider when userId is set" {
            // When a userId is present, applyOverlaysToModel delegates to
            // aiProviderService.resolveProvider which fetches all layers in one query.
            val userId = UUID.randomUUID()
            val platformProviderId = UUID.randomUUID()
            val platformModel =
                AiModel(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    aiProviderId = platformProviderId,
                    namespaceId = null,
                    apiModelName = "claude-sonnet-4-5",
                    alias = "default",
                    priority = 0,
                )
            val platformProvider =
                AiProvider(
                    metadata = EntityMetadata(id = platformProviderId),
                    namespaceId = null,
                    userId = null,
                    name = "anthropic-platform",
                    apiType = AiApiType.Anthropic,
                    apiKey = "sk-platform-key",
                )
            val contextWithUser = AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, userId = userId)
            val config = agentConfig(name = "my-agent", modelName = "default")
            val chatClient = mockk<ChatClient>(relaxed = true)

            // userId != null => findAgentByName takes the findDeployedByNamespaceIdAndUserIdAndName path
            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    "my-agent",
                )
            } returns listOf(config)
            every { aiModelService.findAiModel(namespaceId, "default") } returns platformModel
            every { aiProviderService.getById(platformProviderId) } returns platformProvider
            every {
                aiProviderService.resolveProvider(
                    namespaceId,
                    userId,
                    "anthropic-platform",
                )
            } returns platformProvider
            every { chatClientProvider.getChatClient(platformModel, platformProvider, any(), promptCacheTtl = any()) } returns chatClient
            every { userService.findById(userId) } returns null

            val agent = agentService.findAgentByName("my-agent", contextWithUser)

            agent.name shouldBe "my-agent"
            verify(exactly = 1) { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-platform") }
            verify(exactly = 1) { chatClientProvider.getChatClient(platformModel, platformProvider, any(), promptCacheTtl = any()) }
        }

        // -------------------------------------------------------------------------
        // Namespace context injection into instructions
        // -------------------------------------------------------------------------

        "findAgentByName includes namespace name and description in system prompt" {
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context) as AgentSimple

            agent.systemPrompt shouldContain namespace.name
            agent.systemPrompt shouldContain "Engineering namespace for backend services"
        }

        "findAgentByName includes namespace name but not null when namespace has no description" {
            val namespaceWithoutDescription =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "engineering",
                    description = null,
                )
            every { namespaceService.findById(namespaceId) } returns namespaceWithoutDescription

            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context) as AgentSimple

            agent.systemPrompt shouldContain "engineering"
            agent.systemPrompt shouldNotContain "null"

            // restore default stub
            every { namespaceService.findById(namespaceId) } returns namespace
        }

        // -------------------------------------------------------------------------
        // Namespace and project memories in the system prompt
        // -------------------------------------------------------------------------

        fun stubMemoryAgent() {
            val config = agentConfig(name = "memory-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            every { agentConfigService.findByName(namespaceId, "memory-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)
        }

        "the memories are appended to the system prompt, after the namespace context" {
            stubMemoryAgent()
            val memories = mockk<io.whozoss.agentos.memory.AgentMemoryContext>()
            every { memories.sectionsFor(any()) } returns "## Namespace memory\n\nrelease on Friday"

            val prompt = (memoryAgentService(memories).findAgentByName("memory-agent", context) as AgentSimple).systemPrompt ?: ""

            prompt shouldContain namespace.name
            prompt shouldContain "Engineering namespace for backend services"
            prompt shouldContain "## Namespace memory\n\nrelease on Friday"
            prompt.indexOf("## Namespace memory") shouldBeGreaterThan prompt.indexOf("Engineering namespace for backend services")
        }

        "a run with no memory has exactly the system prompt it had before memories existed" {
            stubMemoryAgent()
            val memories = mockk<io.whozoss.agentos.memory.AgentMemoryContext>()
            every { memories.sectionsFor(any()) } returns null

            val withMemories = (memoryAgentService(memories).findAgentByName("memory-agent", context) as AgentSimple).systemPrompt
            val without = (agentService.findAgentByName("memory-agent", context) as AgentSimple).systemPrompt

            withMemories shouldBe without
        }

        "the memories are asked for the context of the run" {
            stubMemoryAgent()
            val memories = mockk<io.whozoss.agentos.memory.AgentMemoryContext>()
            every { memories.sectionsFor(any()) } returns null

            memoryAgentService(memories).findAgentByName("memory-agent", context)

            verify(exactly = 1) { memories.sectionsFor(match { it.namespaceId == namespaceId }) }
        }

        // -------------------------------------------------------------------------
        // Integration descriptions block injection into instructions
        // -------------------------------------------------------------------------

        "findAgentByName omits integrations block when agentConfig has no integrations (null)" {
            val configs =
                listOf(
                    IntegrationConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "JIRA_PROD",
                        integrationType = "JIRA",
                        description = "Production Jira workspace",
                    ),
                )
            every { integrationConfigService.findEffective(namespaceId, null) } returns configs
            // agentConfig has no integrations field (null)
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context) as AgentSimple

            (agent.instructions ?: "") shouldNotContain "## Integrations"
            (agent.instructions ?: "") shouldNotContain "JIRA_PROD"
        }

        "findAgentByName appends integrations block only for configs listed in agentConfig.integrations" {
            val localIntegrationService = mockk<IntegrationConfigService>()
            val localService =
                AgentServiceImpl(
                    chatClientProvider = chatClientProvider,
                    toolResolverService = toolResolverService,
                    agentModelResolver = agentModelResolver,
                    namespaceService = namespaceService,
                    integrationConfigService = localIntegrationService,
                    userService = userService,
                    agentConfigService = agentConfigService,
                    intentionGenerator = intentionGenerator,
                    confirmationManager = confirmationManager,
                    objectMapper = testObjectMapper,
                    toolRegistryService = toolRegistryService,
                    toolMetricsService = toolMetricsService,
                    caseEventService = caseEventService,
                    authServiceFactory = authServiceFactory,
                    oAuthFlowService = oAuthFlowService,
                    staticCredentialFactory = staticCredentialFactory,
                    exchangeStorageService = exchangeStorageService,
                    exchangeCapabilityService = exchangeCapabilityService,
                    exchangeToolGrantService = exchangeToolGrantService,
                    agentDocumentResolver = agentDocumentResolver,
                    skillService = skillService,
                    skillToolGrantService = skillToolGrantService,
                    configToolGrantService = configToolGrantService,
                    idCompressorService = IdCompressorService(),
                    agentConfigProperties = AgentConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    exchangeRootResolver = exchangeRootResolver,
                    loopWorkflowRunnerService = mockk(relaxed = true),
                )
            val configs =
                listOf(
                    IntegrationConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "JIRA_PROD",
                        integrationType = "JIRA",
                        description = "Production Jira workspace for the engineering team",
                    ),
                    IntegrationConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "SLACK_DEV",
                        integrationType = "SLACK",
                        description = "Dev Slack channel for notifications",
                    ),
                )
            every { localIntegrationService.findEffective(any(), null) } returns configs
            // Agent only declares JIRA_PROD
            val config =
                agentConfig(name = "my-agent", modelName = "sonnet")
                    .copy(integrations = mapOf("JIRA_PROD" to null))
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = localService.findAgentByName("my-agent", context) as AgentSimple

            agent.instructions shouldContain "## Integrations"
            agent.instructions shouldContain "- JIRA_PROD: Production Jira workspace for the engineering team"
            agent.instructions shouldNotContain "SLACK_DEV"
        }

        "findAgentByName appends describeNamespace result from matching integration config to the namespace system prompt" {
            val plugin = mockk<ToolPlugin>()
            val integrationConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "JIRA_PROD",
                    integrationType = "JIRA",
                    description = null,
                )
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(integrationConfig)
            every { toolRegistryService.findPlugin("JIRA") } returns plugin
            coEvery {
                plugin.describeNamespace(
                    any(),
                    eq("JIRA_PROD"),
                    any(),
                )
            } returns "Jira workspace: ACME Engineering (42 open issues)"
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context) as AgentSimple

            agent.systemPrompt shouldContain "Jira workspace: ACME Engineering (42 open issues)"

            every { toolRegistryService.findPlugin(any()) } returns null
        }

        "findAgentByName skips integration config when describeNamespace returns null" {
            val plugin = mockk<ToolPlugin>()
            val integrationConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "JIRA_PROD",
                    integrationType = "JIRA",
                    description = null,
                )
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(integrationConfig)
            every { toolRegistryService.findPlugin("JIRA") } returns plugin
            coEvery { plugin.describeNamespace(any(), any(), any()) } returns null
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context) as AgentSimple

            agent.systemPrompt shouldContain namespace.name
            agent.systemPrompt shouldNotContain "null"

            every { toolRegistryService.findPlugin(any()) } returns null
        }

        "findAgentByName does not propagate exception from describeNamespace" {
            val plugin = mockk<ToolPlugin>()
            val integrationConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "JIRA_PROD",
                    integrationType = "JIRA",
                    description = null,
                )
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(integrationConfig)
            every { toolRegistryService.findPlugin("JIRA") } returns plugin
            coEvery { plugin.describeNamespace(any(), any(), any()) } throws RuntimeException("remote API unavailable")
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            // Must not throw — agent instantiation succeeds even when a plugin fails
            val agent = agentService.findAgentByName("my-agent", context) as AgentSimple
            agent.systemPrompt shouldContain namespace.name

            every { toolRegistryService.findPlugin(any()) } returns null
        }

        "findAgentByName calls describeNamespace once per integration config with matching plugin" {
            val jiraPlugin = mockk<ToolPlugin>()
            val slackPlugin = mockk<ToolPlugin>()
            val jiraConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "JIRA_PROD",
                    integrationType = "JIRA",
                    description = null,
                )
            val slackConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "SLACK_DEV",
                    integrationType = "SLACK",
                    description = null,
                )
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(jiraConfig, slackConfig)
            every { toolRegistryService.findPlugin("JIRA") } returns jiraPlugin
            every { toolRegistryService.findPlugin("SLACK") } returns slackPlugin
            coEvery { jiraPlugin.describeNamespace(any(), eq("JIRA_PROD"), any()) } returns "Jira namespace info"
            coEvery { slackPlugin.describeNamespace(any(), eq("SLACK_DEV"), any()) } returns "Slack namespace info"
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context) as AgentSimple

            agent.systemPrompt shouldContain "Jira namespace info"
            agent.systemPrompt shouldContain "Slack namespace info"
            coVerify(exactly = 1) { jiraPlugin.describeNamespace(any(), eq("JIRA_PROD"), any()) }
            coVerify(exactly = 1) { slackPlugin.describeNamespace(any(), eq("SLACK_DEV"), any()) }

            every { toolRegistryService.findPlugin(any()) } returns null
        }

        "findAgentByName omits integrations block when listed configs have no description" {
            val configs =
                listOf(
                    IntegrationConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "JIRA_PROD",
                        integrationType = "JIRA",
                        description = null,
                    ),
                )
            every { integrationConfigService.findEffective(namespaceId, null) } returns configs
            val config =
                agentConfig(name = "my-agent", modelName = "sonnet")
                    .copy(integrations = mapOf("JIRA_PROD" to null))
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context) as AgentSimple

            (agent.instructions ?: "") shouldNotContain "## Integrations"
        }

        "findAgentByName resolves namespace by namespaceId from context" {
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            agentService.findAgentByName("my-agent", context)

            verify(exactly = 1) { namespaceService.findById(namespaceId) }
        }

        // -------------------------------------------------------------------------
        // User context injection into instructions
        // -------------------------------------------------------------------------

        // -------------------------------------------------------------------------
        // findAgentByName — platform vs namespace shadowing (userId path)
        // -------------------------------------------------------------------------

        "findAgentByName with userId prefers namespace-scoped agent over platform agent with same name" {
            val userId = UUID.randomUUID()
            val nsAgent = agentConfig(name = "my-agent", modelName = "sonnet") // namespaceId set
            val platformAgent =
                agentConfig(name = "my-agent", modelName = "sonnet")
                    .copy(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                    ).let { it.copy(metadata = it.metadata) }
            // Simulate platform agent: create a copy with namespaceId = null
            val platformAgentNullNs =
                AgentConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = null,
                    name = "my-agent",
                    modelName = "sonnet",
                )
            val contextWithUser = AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, userId = userId)
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            // Both namespace and platform agent returned by the query
            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "my-agent")
            } returns listOf(nsAgent, platformAgentNullNs)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient
            every { userService.findById(userId) } returns null

            // Must resolve without error, and must pick the namespace-scoped agent
            val agent = agentService.findAgentByName("my-agent", contextWithUser)
            agent.name shouldBe "my-agent"
        }

        "findAgentByName with userId throws when two namespace-level agents match the name" {
            // Two distinct configs sharing the same name at namespace level is an error —
            // resolveWithShadowing enforces uniqueness per level.
            val userId = UUID.randomUUID()
            val ns1 = agentConfig(name = "my-agent", modelName = "sonnet")
            val ns2 = agentConfig(name = "my-agent", modelName = "sonnet") // same name, different id
            val contextWithUser = AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, userId = userId)

            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "my-agent")
            } returns listOf(ns1, ns2)

            io.kotest.assertions.throwables.shouldThrow<IllegalArgumentException> {
                agentService.findAgentByName("my-agent", contextWithUser)
            }
        }

        "findAgentByName with userId does not match agent whose name contains the search term as substring" {
            // Regression test for the contains() bug: searching for "Archay" must not match
            // "Searchay" even though "archay" is a substring of "searchay".
            val userId = UUID.randomUUID()
            val archay = agentConfig(name = "Archay", modelName = "sonnet")
            val searchay = agentConfig(name = "Searchay", modelName = "sonnet")
            val contextWithUser = AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, userId = userId)
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "archay")
            } returns listOf(archay, searchay)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient
            every { userService.findById(userId) } returns null

            val agent = agentService.findAgentByName("Archay", contextWithUser)
            agent.name shouldBe "Archay"
        }

        "findAgentByName with userId exact match is case-insensitive" {
            val userId = UUID.randomUUID()
            val myAgent = agentConfig(name = "MyAgent", modelName = "sonnet")
            val contextWithUser = AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, userId = userId)
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "myagent")
            } returns listOf(myAgent)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient
            every { userService.findById(userId) } returns null

            val agent = agentService.findAgentByName("myagent", contextWithUser)
            agent.name shouldBe "MyAgent"
        }

        "findAgentByName with userId resolves single platform agent when no namespace agent matches" {
            val userId = UUID.randomUUID()
            val platformAgent =
                AgentConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = null,
                    name = "platform-agent",
                    modelName = "sonnet",
                )
            val contextWithUser = AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, userId = userId)
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "platform-agent")
            } returns listOf(platformAgent)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient
            every { userService.findById(userId) } returns null

            val agent = agentService.findAgentByName("platform-agent", contextWithUser)
            agent.name shouldBe "platform-agent"
        }

        // -------------------------------------------------------------------------
        // User context injection into instructions
        // -------------------------------------------------------------------------

        "findAgentByName appends user fields to instructions when userId resolves a known user" {
            val userId = UUID.randomUUID()
            val user =
                User(
                    metadata = EntityMetadata(id = userId),
                    externalId = "ext-123",
                    email = "alice@example.com",
                    firstname = "Alice",
                    lastname = "Smith",
                    bio = "Backend engineer passionate about distributed systems.",
                )
            val contextWithUser = AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, userId = userId)
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    "my-agent",
                )
            } returns listOf(config)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model

            every { aiProviderService.getById(aiProviderId) } returns provider
            every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient
            every { userService.findById(userId) } returns user

            val agent = agentService.findAgentByName("my-agent", contextWithUser) as AgentSimple

            agent.instructions shouldContain user.email
            agent.instructions shouldContain "Alice"
            agent.instructions shouldContain "Smith"
            agent.instructions shouldContain "Backend engineer passionate about distributed systems."
            // Internal AgentOS UUID must NOT appear in the prompt — it carries no conversational
            // meaning and confuses the LLM about who the interlocutor is.
            agent.instructions shouldNotContain userId.toString()
        }

        "findAgentByName omits optional user fields that are blank" {
            val userId = UUID.randomUUID()
            val user =
                User(
                    metadata = EntityMetadata(id = userId),
                    externalId = "ext-456",
                    email = "bob@example.com",
                    firstname = null,
                    lastname = null,
                    bio = null,
                )
            val contextWithUser = AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, userId = userId)
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    "my-agent",
                )
            } returns listOf(config)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model

            every { aiProviderService.getById(aiProviderId) } returns provider
            every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient
            every { userService.findById(userId) } returns user

            val agent = agentService.findAgentByName("my-agent", contextWithUser) as AgentSimple

            // Email alone is enough to produce a ## User block.
            agent.instructions shouldContain user.email
            agent.instructions shouldNotContain "firstname"
            agent.instructions shouldNotContain "lastname"
            agent.instructions shouldNotContain "bio"
            // Internal UUID must never appear regardless of which fields are populated.
            agent.instructions shouldNotContain userId.toString()
        }

        "findAgentByName skips user block when userId is null" {
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            val agent = agentService.findAgentByName("my-agent", context) as AgentSimple

            (agent.instructions ?: "") shouldNotContain "## User"
            verify(exactly = 0) { userService.findById(any()) }
        }

        "findAgentByName skips user block when user has no human-readable fields" {
            val userId = UUID.randomUUID()
            val user =
                User(
                    metadata = EntityMetadata(id = userId),
                    externalId = "opaque-objectid-123",
                    email = "",
                    firstname = null,
                    lastname = null,
                    bio = null,
                )
            val contextWithUser = AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, userId = userId)
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    "my-agent",
                )
            } returns listOf(config)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient
            every { userService.findById(userId) } returns user

            val agent = agentService.findAgentByName("my-agent", contextWithUser) as AgentSimple

            // No readable data available: the ## User block must be omitted entirely
            // rather than injecting an opaque UUID that confuses the LLM.
            (agent.instructions ?: "") shouldNotContain "## User"
            (agent.instructions ?: "") shouldNotContain userId.toString()
            (agent.instructions ?: "") shouldNotContain "opaque-objectid-123"
        }

        // -------------------------------------------------------------------------
        // Skills block injection into instructions
        // -------------------------------------------------------------------------

        "findAgentByName appends skills block when skills are resolved for namespace" {
            val skill =
                Skill(
                    metadata = EntityMetadata(),
                    namespaceId = namespaceId,
                    name = "Review",
                    description = "Code review",
                    body = "## Body",
                )
            val config =
                agentConfig(name = "my-agent", instructions = "Base instructions", modelName = "sonnet")
                    .copy(skillSelectors = listOf("*"))
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient
            coEvery { skillService.findSkills(any<UUID>(), eq(listOf("*"))) } returns listOf(skill)

            val agent = agentService.findAgentByName("my-agent", context) as AgentSimple

            agent.instructions shouldContain "Base instructions"
            agent.instructions shouldContain "## Available Skills"
            agent.instructions shouldContain "- **Review**: Code review"
        }

        "findAgentByName forwards skillSelectors from agentConfig to skillService" {
            val skill =
                Skill(
                    metadata = EntityMetadata(),
                    namespaceId = namespaceId,
                    name = "spec-writing",
                    description = "Spec writing",
                    body = "## Body",
                )
            val config =
                agentConfig(name = "filtered-agent", instructions = "Base instructions", modelName = "sonnet")
                    .copy(skillSelectors = listOf("spec-writing"))
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "filtered-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient
            coEvery { skillService.findSkills(any<UUID>(), eq(listOf("spec-writing"))) } returns listOf(skill)

            val agent = agentService.findAgentByName("filtered-agent", context) as AgentSimple

            agent.instructions shouldContain "- **spec-writing**: Spec writing"
            coVerify(exactly = 1) { skillService.findSkills(namespaceId, eq(listOf("spec-writing"))) }
        }

        "findAgentByName with null skillSelectors results in no skills block (new semantics: null = no skills)" {
            val config =
                agentConfig(name = "no-skills-agent", instructions = "Base instructions", modelName = "sonnet")
            // skillSelectors = null (default)
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "no-skills-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient
            coEvery { skillService.findSkills(any<UUID>(), null) } returns emptyList()

            val agent = agentService.findAgentByName("no-skills-agent", context) as AgentSimple

            (agent.instructions ?: "") shouldNotContain "## Available Skills"
        }

        "findAgentByName with empty skillSelectors results in no skills block" {
            val config =
                agentConfig(name = "opt-out-agent", instructions = "Base instructions", modelName = "sonnet")
                    .copy(skillSelectors = emptyList())
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "opt-out-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient
            coEvery { skillService.findSkills(any<UUID>(), eq(emptyList())) } returns emptyList()

            val agent = agentService.findAgentByName("opt-out-agent", context) as AgentSimple

            (agent.instructions ?: "") shouldNotContain "## Available Skills"
            coVerify(exactly = 1) { skillService.findSkills(namespaceId, eq(emptyList())) }
        }

        // -------------------------------------------------------------------------
        // Tool filtering via agentConfig.integrations
        // -------------------------------------------------------------------------

        "findAgentByName passes null integrations to ToolResolverService when agentConfig has no integrations" {
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            agentService.findAgentByName("my-agent", context)

            verify(exactly = 1) {
                toolResolverService.resolveToolsForRun(
                    agentIntegrations = null,
                    context = any(),
                    allIntegrationConfigs = any(),
                    credentialProviderFactory = any(),
                )
            }
        }

        "findAgentByName passes integrations map to ToolResolverService when agentConfig has integrations" {
            val integrations = mapOf("FILES" to null, "JIRA_PROD" to listOf("GetIssue"))
            val config = agentConfig(name = "my-agent", modelName = "sonnet").copy(integrations = integrations)
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val chatClient = mockk<ChatClient>(relaxed = true)

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns chatClient

            agentService.findAgentByName("my-agent", context)

            verify(exactly = 1) {
                toolResolverService.resolveToolsForRun(
                    agentIntegrations = integrations,
                    context = any(),
                    allIntegrationConfigs = any(),
                    credentialProviderFactory = any(),
                )
            }
        }

        // Every user message starts a new run through findAgentByName: per-run plugin state (the
        // HTTP_API credential, for instance) relies on the tools being resolved again for each one.
        "findAgentByName resolves the tools on every call, so no run reuses the tools of a previous one" {
            val config = agentConfig(name = "my-agent", modelName = "sonnet")
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()
            val factories = mutableListOf<(String) -> CredentialProvider?>()

            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)
            every {
                toolResolverService.resolveToolsForRun(
                    agentIntegrations = any(),
                    context = any(),
                    allIntegrationConfigs = any(),
                    credentialProviderFactory = capture(factories),
                )
            } returns noToolResolution

            agentService.findAgentByName("my-agent", context)
            agentService.findAgentByName("my-agent", context)

            factories.size shouldBe 2
            (factories[0] === factories[1]) shouldBe false
        }

        // -------------------------------------------------------------------------
        // OAuth dispatch in credentialProviderFactory
        //
        // The factory lambda built in resolveAgentDefinition contains a branch:
        //   if (setting.authType in OAUTH_AUTH_TYPES && caseId != null && emitEvent != null) → OAuthFlowService
        //   else → AuthService.resolveCredential
        //
        // toolResolverService.resolveToolsForRun is stubbed to return no tools in these tests,
        // which means the factory is never invoked as a side-effect of resolveAgentDefinition.
        // We capture the factory via a slot and invoke it directly so the dispatch branch
        // is actually exercised.
        // -------------------------------------------------------------------------

        "credentialProviderFactory routes OAuth authType to OAuthFlowService.resolveOAuthCredential" {
            val userId = UUID.randomUUID()
            val authSettingId = UUID.randomUUID()
            val emitFn: (CaseEvent) -> CaseEvent = { it }
            // Context must have both caseId AND emitEvent non-null for the OAuth branch.
            val oauthContext =
                AgentExecutionContext(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    caseCreatedAt = caseCreatedAt,
                    userId = userId,
                    emitEvent = emitFn,
                )
            val oauthSetting =
                OAuthRegisteredAuthSetting(
                    metadata = EntityMetadata(id = authSettingId),
                    name = "my-oauth",
                    clientId = "client-id",
                    clientSecret = "client-secret",
                    authorizationUrl = "https://provider.example.com/auth",
                    tokenUrl = "https://provider.example.com/token",
                )
            val mockAuthService = mockk<AuthService>()
            every { authServiceFactory.create(namespaceId, userId) } returns mockAuthService
            every { mockAuthService.resolveAuthSetting("my-oauth") } returns oauthSetting

            // Stub oAuthFlowService explicitly (not relying on relaxed behaviour).
            val expectedCredential =
                Credential(
                    metadata = EntityMetadata(),
                    userId = userId,
                    authSettingId = authSettingId,
                    credentialType = CredentialType.OAUTH_TOKENS,
                    data = mapOf("accessToken" to "oauth-tok"),
                )
            coEvery {
                oAuthFlowService.resolveOAuthCredential(
                    userId = userId,
                    authSetting = oauthSetting,
                    namespaceId = namespaceId,
                    caseId = caseId,
                    agentId = any(),
                    agentName = any(),
                    emitEvent = any(),
                )
            } returns expectedCredential

            // Capture the factory so we can invoke it directly.
            val factorySlot = slot<(String) -> CredentialProvider?>()
            every {
                toolResolverService.resolveToolsForRun(
                    agentIntegrations = any(),
                    context = any(),
                    allIntegrationConfigs = any(),
                    credentialProviderFactory = capture(factorySlot),
                )
            } returns noToolResolution

            val config = agentConfig(name = "oauth-agent", modelName = "sonnet")
            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    "oauth-agent",
                )
            } returns
                listOf(config)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)
            every { userService.findById(userId) } returns null
            every { integrationConfigService.findEffective(namespaceId, userId) } returns emptyList()

            agentService.findAgentByName("oauth-agent", oauthContext)

            // Invoke the captured factory — this is what actually exercises the OAuth dispatch branch.
            val provider = factorySlot.captured.invoke("my-oauth")
            // The provider is the CredentialProvider lambda; invoke it to trigger resolveOAuthCredential.
            val resolvedCredential = provider?.invoke()

            resolvedCredential shouldBe expectedCredential
            coVerify(exactly = 1) {
                oAuthFlowService.resolveOAuthCredential(
                    userId = userId,
                    authSetting = oauthSetting,
                    namespaceId = namespaceId,
                    caseId = caseId,
                    agentId = any(),
                    agentName = any(),
                    emitEvent = any(),
                )
            }
            // Non-OAuth path must not be triggered.
            verify(exactly = 0) { mockAuthService.resolveCredential(any()) }
            verify(exactly = 0) { staticCredentialFactory.fromAuthSetting(any(), any()) }
        }

        "credentialProviderFactory routes non-OAuth authType to resolveCredential, not OAuthFlowService" {
            val userId = UUID.randomUUID()
            val authSettingId = UUID.randomUUID()
            val emitFn: (CaseEvent) -> CaseEvent = { it }
            val oauthContext =
                AgentExecutionContext(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    caseCreatedAt = caseCreatedAt,
                    userId = userId,
                    emitEvent = emitFn,
                )
            val apiKeySetting =
                ApiKeyAuthSetting(
                    metadata = EntityMetadata(id = authSettingId),
                    name = "my-api-key",
                    apiKey = "sk-test",
                )
            val expectedCredential =
                Credential(
                    metadata = EntityMetadata(),
                    userId = userId,
                    authSettingId = authSettingId,
                    credentialType = CredentialType.API_KEY,
                    data = mapOf("key" to "sk-test"),
                )
            val mockAuthService = mockk<AuthService>()
            every { authServiceFactory.create(namespaceId, userId) } returns mockAuthService
            every { mockAuthService.resolveAuthSetting("my-api-key") } returns apiKeySetting
            every { mockAuthService.resolveCredential(authSettingId) } returns expectedCredential

            val factorySlot = slot<(String) -> CredentialProvider?>()
            every {
                toolResolverService.resolveToolsForRun(
                    agentIntegrations = any(),
                    context = any(),
                    allIntegrationConfigs = any(),
                    credentialProviderFactory = capture(factorySlot),
                )
            } returns noToolResolution

            val config = agentConfig(name = "apikey-agent", modelName = "sonnet")
            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    "apikey-agent",
                )
            } returns
                listOf(config)
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)
            every { userService.findById(userId) } returns null
            every { integrationConfigService.findEffective(namespaceId, userId) } returns emptyList()

            agentService.findAgentByName("apikey-agent", oauthContext)

            val provider = factorySlot.captured.invoke("my-api-key")
            val resolvedCredential = provider?.invoke()

            resolvedCredential shouldBe expectedCredential
            verify(exactly = 1) { mockAuthService.resolveCredential(authSettingId) }
            // OAuth flow must never be triggered for a non-OAuth authType.
            coVerify(exactly = 0) {
                oAuthFlowService.resolveOAuthCredential(
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                )
            }
            // The persisted per-user row wins: static synthesis is not even attempted.
            verify(exactly = 0) { staticCredentialFactory.fromAuthSetting(any(), any()) }
        }

        "credentialProviderFactory synthesises a static credential when no per-user row exists, without persisting it" {
            val userId = UUID.randomUUID()
            val authSettingId = UUID.randomUUID()
            val userContext =
                AgentExecutionContext(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    caseCreatedAt = caseCreatedAt,
                    userId = userId,
                )
            val bearerSetting =
                BearerTokenAuthSetting(
                    metadata = EntityMetadata(id = authSettingId),
                    name = "my-bearer",
                    token = "tok-static",
                )
            val staticCredential =
                Credential(
                    userId = userId,
                    authSettingId = authSettingId,
                    credentialType = CredentialType.BEARER_TOKEN,
                    data = mapOf("token" to "tok-static"),
                )
            val mockAuthService = mockk<AuthService>()
            every { authServiceFactory.create(namespaceId, userId) } returns mockAuthService
            every { mockAuthService.resolveAuthSetting("my-bearer") } returns bearerSetting
            every { mockAuthService.resolveCredential(authSettingId) } returns null
            every { staticCredentialFactory.fromAuthSetting(userId, bearerSetting) } returns staticCredential

            val factory = captureCredentialProviderFactory(userContext, agentName = "bearer-agent")
            val resolvedCredential = factory.invoke("my-bearer")?.invoke()

            resolvedCredential shouldBe staticCredential
            verify(exactly = 1) { mockAuthService.resolveCredential(authSettingId) }
            verify(exactly = 1) { staticCredentialFactory.fromAuthSetting(userId, bearerSetting) }
            // The synthesised credential is transient: nothing must be written back.
            verify(exactly = 0) { mockAuthService.storeCredential(any()) }
            coVerify(exactly = 0) {
                oAuthFlowService.resolveOAuthCredential(any(), any(), any(), any(), any(), any(), any())
            }
        }

        "credentialProviderFactory returns null for a non-OAuth type with neither a per-user row nor a static secret" {
            val userId = UUID.randomUUID()
            val authSettingId = UUID.randomUUID()
            val userContext =
                AgentExecutionContext(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    caseCreatedAt = caseCreatedAt,
                    userId = userId,
                )
            val blankSetting =
                ApiKeyAuthSetting(metadata = EntityMetadata(id = authSettingId), name = "blank-key", apiKey = "")
            val mockAuthService = mockk<AuthService>()
            every { authServiceFactory.create(namespaceId, userId) } returns mockAuthService
            every { mockAuthService.resolveAuthSetting("blank-key") } returns blankSetting
            every { mockAuthService.resolveCredential(authSettingId) } returns null
            every { staticCredentialFactory.fromAuthSetting(userId, blankSetting) } returns null

            val factory = captureCredentialProviderFactory(userContext, agentName = "blank-agent")

            factory.invoke("blank-key")?.invoke() shouldBe null
            verify(exactly = 0) { mockAuthService.storeCredential(any()) }
        }

        "credentialProviderFactory never asks the static factory for an OAuth type, even outside the interactive flow" {
            // No emitEvent: the OAuth branch falls back to the direct lookup, which must still not
            // synthesise anything (OAuth credentials only come from OAuthFlowService).
            val userId = UUID.randomUUID()
            val authSettingId = UUID.randomUUID()
            val userContext =
                AgentExecutionContext(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    caseCreatedAt = caseCreatedAt,
                    userId = userId,
                )
            val oauthSetting =
                OAuthRegisteredAuthSetting(
                    metadata = EntityMetadata(id = authSettingId),
                    name = "my-oauth",
                    clientId = "client-id",
                    clientSecret = "client-secret",
                    authorizationUrl = "https://provider.example.com/auth",
                    tokenUrl = "https://provider.example.com/token",
                )
            val mockAuthService = mockk<AuthService>()
            every { authServiceFactory.create(namespaceId, userId) } returns mockAuthService
            every { mockAuthService.resolveAuthSetting("my-oauth") } returns oauthSetting
            every { mockAuthService.resolveCredential(authSettingId) } returns null

            val factory = captureCredentialProviderFactory(userContext, agentName = "oauth-fallback-agent")

            factory.invoke("my-oauth")?.invoke() shouldBe null
            verify(exactly = 0) { staticCredentialFactory.fromAuthSetting(any(), any()) }
        }

        "credentialProviderFactory yields no provider when the run has no userId" {
            val factory = captureCredentialProviderFactory(context, agentName = "anonymous-agent")

            factory.invoke("my-api-key") shouldBe null
            verify(exactly = 0) { authServiceFactory.create(any(), any()) }
            verify(exactly = 0) { staticCredentialFactory.fromAuthSetting(any(), any()) }
        }

        // -------------------------------------------------------------------------
        // The credential provider tells the recorder which setting a case asked for, so that
        // Case.usedPersonalIntegration needs no change in the SDK nor in any plugin.
        // -------------------------------------------------------------------------

        "the credential provider reports the setting, the case and the user to the recorder when the credential is asked for" {
            val userId = UUID.randomUUID()
            val authSettingId = UUID.randomUUID()
            val userContext = AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, caseCreatedAt = caseCreatedAt, userId = userId)
            val bearer = BearerTokenAuthSetting(metadata = EntityMetadata(id = authSettingId), name = "my-bearer", token = "tok")
            val credential =
                Credential(
                    userId = userId,
                    authSettingId = authSettingId,
                    credentialType = CredentialType.BEARER_TOKEN,
                    data = mapOf("token" to "tok"),
                )
            val mockAuthService = mockk<AuthService>()
            every { authServiceFactory.create(namespaceId, userId) } returns mockAuthService
            every { mockAuthService.resolveAuthSetting("my-bearer") } returns bearer
            every { mockAuthService.resolveCredential(authSettingId) } returns credential
            val recorder = mockk<io.whozoss.agentos.caseFlow.PersonalIntegrationUseRecorder>(relaxed = true)

            val factory = captureCredentialProviderFactory(recorderAgentService(recorder), userContext, agentName = "recording-agent")
            val provider = factory.invoke("my-bearer")

            // Listing the tools asks for no credential: nothing is reported until the integration needs it.
            verify(exactly = 0) { recorder.record(any(), any(), any(), any()) }
            provider?.invoke() shouldBe credential
            verify(exactly = 1) { recorder.record(caseId, namespaceId, userId, "my-bearer") }
        }

        "the credential provider of a run outside a case reports nothing" {
            val userId = UUID.randomUUID()
            val authSettingId = UUID.randomUUID()
            val noCase = AgentExecutionContext(namespaceId = namespaceId, userId = userId)
            val bearer = BearerTokenAuthSetting(metadata = EntityMetadata(id = authSettingId), name = "my-bearer", token = "tok")
            val mockAuthService = mockk<AuthService>()
            every { authServiceFactory.create(namespaceId, userId) } returns mockAuthService
            every { mockAuthService.resolveAuthSetting("my-bearer") } returns bearer
            every { mockAuthService.resolveCredential(authSettingId) } returns null
            every { staticCredentialFactory.fromAuthSetting(userId, bearer) } returns null
            val recorder = mockk<io.whozoss.agentos.caseFlow.PersonalIntegrationUseRecorder>(relaxed = true)

            val factory = captureCredentialProviderFactory(recorderAgentService(recorder), noCase, agentName = "recording-agent")
            factory.invoke("my-bearer")?.invoke()

            verify(exactly = 0) { recorder.record(any(), any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // resolveAgentName
        // -------------------------------------------------------------------------

        "resolveAgentName returns AgentConfig name when one matches (no userId)" {
            val config = agentConfig(name = "my-agent")
            every { agentConfigService.findByName(namespaceId, "my-agent") } returns config

            agentService.resolveAgentName("my-agent", namespaceId) shouldBe "my-agent"

            verify(exactly = 0) { aiModelService.findAiModel(any(), any()) }
        }

        "resolveAgentName returns null when no AgentConfig matches (no userId)" {
            every { agentConfigService.findByName(namespaceId, "unknown") } returns null

            agentService.resolveAgentName("unknown", namespaceId) shouldBe null
        }

        "resolveAgentName with userId delegates to findAvailableByNamespaceIdAndUserId" {
            val userId = UUID.randomUUID()
            val config = agentConfig(name = "my-agent")
            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "my-agent")
            } returns listOf(config)

            agentService.resolveAgentName("my-agent", namespaceId, userId) shouldBe "my-agent"

            verify(exactly = 0) { agentConfigService.findByName(any(), any()) }
        }

        "resolveAgentName with userId returns null when agent not accessible to user" {
            val userId = UUID.randomUUID()
            every {
                agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "restricted")
            } returns emptyList()

            agentService.resolveAgentName("restricted", namespaceId, userId) shouldBe null

            verify(exactly = 0) { agentConfigService.findByName(any(), any()) }
        }

        // -------------------------------------------------------------------------
        // redirectGuideline extraction — resolveDefinition seam
        // -------------------------------------------------------------------------

        "resolveDefinition exposes the resolved skills, the same list that feeds the instructions" {
            val skill =
                Skill(
                    metadata = EntityMetadata(),
                    namespaceId = namespaceId,
                    name = "Review",
                    description = "Code review",
                    body = "## Body",
                )
            val config =
                agentConfig(name = "skills-definition-agent", modelName = "sonnet")
                    .copy(skillSelectors = listOf("*"))
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            coEvery { skillService.findSkills(any<UUID>(), eq(listOf("*"))) } returns listOf(skill)

            val result = agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null)

            result.skills shouldBe listOf(skill)
            // Same list, one resolution: it is also what the catalogue block was rendered from.
            result.instructions shouldContain "- **Review**: Code review"
        }

        "resolveDefinition exposes no skills when the agent declares no selectors" {
            val config = agentConfig(name = "no-skills-definition-agent", modelName = "sonnet")
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            coEvery { skillService.findSkills(any<UUID>(), null) } returns emptyList()

            val result = agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null)

            result.skills.shouldBeEmpty()
        }

        "resolveDefinition extracts redirectGuideline from a REDIRECT integration config referenced by the agent" {
            val redirectConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "REDIRECT_PROD",
                    integrationType = "REDIRECT",
                    parameters = testObjectMapper.readTree("""{"guideline": "When done, redirect to TRSharing."}"""),
                )
            val config =
                agentConfig(name = "redirect-agent", modelName = "sonnet")
                    .copy(integrations = mapOf("REDIRECT_PROD" to null))
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(redirectConfig)

            val result = agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null)

            result.redirectGuideline shouldBe "When done, redirect to TRSharing."
        }

        "resolveDefinition returns null redirectGuideline when no REDIRECT integration config is present" {
            val config =
                agentConfig(name = "no-redirect-agent", modelName = "sonnet")
                    .copy(integrations = mapOf("JIRA_PROD" to null))
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()

            val result = agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null)

            result.redirectGuideline shouldBe null
        }

        "resolveDefinition returns null redirectGuideline when REDIRECT config exists but is not referenced in agent integrations" {
            val redirectConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "REDIRECT_PROD",
                    integrationType = "REDIRECT",
                    parameters = testObjectMapper.readTree("""{"guideline": "Redirect to TRSharing."}"""),
                )
            // Agent does NOT declare REDIRECT_PROD in its integrations
            val config =
                agentConfig(name = "unlinked-agent", modelName = "sonnet")
                    .copy(integrations = mapOf("JIRA_PROD" to null))
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(redirectConfig)

            val result = agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null)

            result.redirectGuideline shouldBe null
        }

        "resolveDefinition returns null redirectGuideline when REDIRECT config guideline parameter is blank" {
            val redirectConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "REDIRECT_PROD",
                    integrationType = "REDIRECT",
                    parameters = testObjectMapper.readTree("""{"guideline": "   "}"""),
                )
            val config =
                agentConfig(name = "blank-guideline-agent", modelName = "sonnet")
                    .copy(integrations = mapOf("REDIRECT_PROD" to null))
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(redirectConfig)

            val result = agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null)

            result.redirectGuideline shouldBe null
        }

        "resolveDefinition merges guidelines from several referenced REDIRECT configs, sorted by config name (deterministic, cache-stable order)" {
            // Config names are chosen so the ALPHABETICAL order differs from the INSERTION order
            // below: if resolveRedirectGuideline ever regressed to preserving findEffective's
            // (unspecified) return order instead of sorting by name, this test would catch it.
            val zetaConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "REDIRECT_ZETA",
                    integrationType = "REDIRECT",
                    parameters = testObjectMapper.readTree("""{"guideline": "Second guideline (zeta)."}"""),
                )
            val alphaConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "REDIRECT_ALPHA",
                    integrationType = "REDIRECT",
                    parameters = testObjectMapper.readTree("""{"guideline": "First guideline (alpha)."}"""),
                )
            // Insertion order is [zeta, alpha] — the reverse of the expected sorted output.
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(zetaConfig, alphaConfig)
            val config =
                agentConfig(name = "multi-redirect-agent", modelName = "sonnet")
                    .copy(integrations = mapOf("REDIRECT_ZETA" to null, "REDIRECT_ALPHA" to null))
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()

            val result = agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null)

            result.redirectGuideline shouldBe "First guideline (alpha).\n\nSecond guideline (zeta)."
        }

        "resolveDefinition merge ignores a blank guideline among several referenced REDIRECT configs, keeping only the non-blank one" {
            val blankConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "REDIRECT_BLANK",
                    integrationType = "REDIRECT",
                    parameters = testObjectMapper.readTree("""{"guideline": "   "}"""),
                )
            val validConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "REDIRECT_VALID",
                    integrationType = "REDIRECT",
                    parameters = testObjectMapper.readTree("""{"guideline": "Only this one counts."}"""),
                )
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(blankConfig, validConfig)
            val config =
                agentConfig(name = "partial-blank-redirect-agent", modelName = "sonnet")
                    .copy(integrations = mapOf("REDIRECT_BLANK" to null, "REDIRECT_VALID" to null))
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()

            val result = agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null)

            result.redirectGuideline shouldBe "Only this one counts."
        }

        // -------------------------------------------------------------------------
        // redirectGuideline routing — AgentSimple (instructions) vs AgentAdvanced (context), no double injection
        // -------------------------------------------------------------------------

        "findAgentByName with advancedExecution=false wires redirectGuideline into AgentSimple instructions" {
            val redirectConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "REDIRECT_PROD",
                    integrationType = "REDIRECT",
                    parameters = testObjectMapper.readTree("""{"guideline": "Redirect billing questions to Finance."}"""),
                )
            val config =
                agentConfig(name = "simple-redirect-agent", modelName = "sonnet")
                    .copy(advancedExecution = false, integrations = mapOf("REDIRECT_PROD" to null))
            every { agentConfigService.findByName(namespaceId, "simple-redirect-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(redirectConfig)

            val agent = agentService.findAgentByName("simple-redirect-agent", context) as AgentSimple

            agent.instructions shouldContain "## Redirect Guideline"
            agent.instructions shouldContain "Redirect billing questions to Finance."
        }

        "findAgentByName with advancedExecution=true does not duplicate redirectGuideline into resolved instructions" {
            val redirectConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "REDIRECT_PROD",
                    integrationType = "REDIRECT",
                    parameters = testObjectMapper.readTree("""{"guideline": "Redirect billing questions to Finance."}"""),
                )
            val config =
                agentConfig(name = "advanced-no-dup-agent", modelName = "sonnet")
                    .copy(advancedExecution = true, integrations = mapOf("REDIRECT_PROD" to null))
            every { agentConfigService.findByName(namespaceId, "advanced-no-dup-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns
                modelConfig(alias = "sonnet", supportsAdvancedExecution = true)
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(redirectConfig)

            val agent = agentService.findAgentByName("advanced-no-dup-agent", context) as AgentAdvanced

            // Pragmatic reflection use, justified: exercising the guideline routing here would
            // otherwise require driving a full AgentAdvanced.run() flow (event list, ThinkingEvent,
            // an intentionGenerator stub returning ANSWER_TOOL to end the loop, flow collection)
            // just to observe a value set at construction time by createAgentInstance. The
            // constructed AgentAdvancedContext is not otherwise observable — intentionGenerator is
            // only invoked once the agent actually runs. Reflection on the private 'context' field
            // keeps this test focused on the wiring seam (same rationale as the pre-existing
            // confirmationManager wiring test above).
            val contextField = AgentAdvanced::class.java.getDeclaredField("context").apply { isAccessible = true }
            val advancedCtx = contextField.get(agent) as AgentAdvancedContext

            advancedCtx.redirectGuideline shouldBe "Redirect billing questions to Finance."
            // AgentAdvancedContext.buildMessages already merges `instructions` into the last user
            // message — so the guideline must NOT also be present in resolved instructions, or it
            // would be duplicated in the advanced-mode prompt.
            (advancedCtx.instructions ?: "") shouldNotContain "Redirect billing questions to Finance."
            (advancedCtx.instructions ?: "") shouldNotContain "## Redirect Guideline"
        }

        // -------------------------------------------------------------------------
        // redirectGuideline wiring seam — findAgentByName → AgentAdvancedContext
        // -------------------------------------------------------------------------

        // -------------------------------------------------------------------------
        // Execution mode: the agent decides, the model only constrains ADVANCED
        // -------------------------------------------------------------------------

        /** Stubs [config] running on a model whose supportsAdvancedExecution is [modelFlag]; returns that model. */
        fun stubAgentOnModel(
            config: AgentConfig,
            modelFlag: Boolean,
        ): AiModel {
            val model = modelConfig(alias = "sonnet", supportsAdvancedExecution = modelFlag)
            val provider = providerConfig()
            every { agentConfigService.findByName(namespaceId, config.name) } returns config
            every { agentConfigService.findById(config.metadata.id) } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider
            every { chatClientProvider.getChatClient(model, provider, any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)
            return model
        }

        "a SIMPLE agent runs as AgentSimple on a model that does not support advanced execution" {
            val config = agentConfig(name = "simple-no-support").copy(executionMode = ExecutionMode.SIMPLE)
            stubAgentOnModel(config, modelFlag = false)

            (agentService.findAgentByName("simple-no-support", context) is AgentSimple) shouldBe true
        }

        "a SIMPLE agent stays AgentSimple on a model that supports advanced execution: the model never upgrades the agent" {
            val config = agentConfig(name = "simple-with-support").copy(executionMode = ExecutionMode.SIMPLE)
            stubAgentOnModel(config, modelFlag = true)

            (agentService.findAgentByName("simple-with-support", context) is AgentSimple) shouldBe true
        }

        "an agent with no execution mode set is SIMPLE, even on a model that supports advanced execution" {
            // executionMode = null and advancedExecution = false: nothing is set on the agent.
            val config = agentConfig(name = "no-mode-with-support")
            stubAgentOnModel(config, modelFlag = true)

            (agentService.findAgentByName("no-mode-with-support", context) is AgentSimple) shouldBe true
            agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null).executionMode shouldBe
                ExecutionMode.SIMPLE
        }

        "an ADVANCED agent runs as AgentAdvanced on a model that supports advanced execution" {
            val config = agentConfig(name = "advanced-with-support").copy(executionMode = ExecutionMode.ADVANCED)
            stubAgentOnModel(config, modelFlag = true)

            (agentService.findAgentByName("advanced-with-support", context) is AgentAdvanced) shouldBe true
        }

        // One test per mode and choice, EXTENDED included: the resolved user's choice reaches getChatClient.
        listOf(ExecutionMode.SIMPLE, ExecutionMode.ADVANCED).forEach { mode ->
            PromptCacheTtl.entries.forEach { ttl ->
                "a $mode agent run for a user who chose $ttl builds its chat client with promptCacheTtl = $ttl" {
                    val userId = UUID.randomUUID()
                    val user = User(metadata = EntityMetadata(id = userId), externalId = "ext-ttl", promptCacheTtl = ttl)
                    val config = agentConfig(name = "ttl-${mode.name.lowercase()}").copy(executionMode = mode)
                    val model = modelConfig(alias = "sonnet", supportsAdvancedExecution = true)
                    val provider = providerConfig()
                    every {
                        agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, config.name)
                    } returns listOf(config)
                    every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
                    every { aiProviderService.getById(aiProviderId) } returns provider
                    every { aiProviderService.resolveProvider(namespaceId, userId, "anthropic-prod") } returns provider
                    every { userService.findById(userId) } returns user
                    every {
                        chatClientProvider.getChatClient(any(), any(), any(), any(), any(), any())
                    } returns mockk<ChatClient>(relaxed = true)

                    val agent =
                        agentService.findAgentByName(
                            config.name,
                            AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, userId = userId),
                        )

                    (agent is AgentAdvanced) shouldBe (mode == ExecutionMode.ADVANCED)
                    verify(exactly = 1) {
                        chatClientProvider.getChatClient(
                            model,
                            provider,
                            caseId.toString(),
                            any(),
                            any(),
                            promptCacheTtl = ttl,
                        )
                    }
                }
            }
        }

        "an agent run without a known user keeps the default prompt cache choice" {
            val config = agentConfig(name = "ttl-anonymous").copy(executionMode = ExecutionMode.SIMPLE)
            val model = stubAgentOnModel(config, modelFlag = false)
            every {
                chatClientProvider.getChatClient(any(), any(), any(), any(), any(), any())
            } returns mockk<ChatClient>(relaxed = true)

            agentService.findAgentByName(config.name, context)

            verify(exactly = 1) {
                chatClientProvider.getChatClient(model, any(), any(), any(), any(), PromptCacheTtl.STANDARD)
            }
        }

        "an ADVANCED agent on a model that does not support advanced execution fails, naming the agent, the model and the fix" {
            val config = agentConfig(name = "big-advanced").copy(executionMode = ExecutionMode.ADVANCED)
            stubAgentOnModel(config, modelFlag = false)

            val error =
                shouldThrow<AdvancedExecutionNotSupportedException> {
                    agentService.findAgentByName("big-advanced", context)
                }

            error.message shouldContain "Agent 'big-advanced'"
            error.message shouldContain "ADVANCED"
            error.message shouldContain "'sonnet'"
            // The message is shown to case participants: no provider nor API model name.
            error.message shouldNotContain "anthropic-prod"
            error.message shouldNotContain "claude-sonnet-4-5"
            error.message shouldContain "Ask an administrator to enable supportsAdvancedExecution on the model"
            error.message shouldContain "switch the agent to SIMPLE"
            // No silent downgrade: no chat client is built for the agent.
            verify(exactly = 0) { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) }
        }

        "the legacy advancedExecution=true flag on a model that does not support it fails the same way" {
            val config = agentConfig(name = "legacy-advanced").copy(advancedExecution = true)
            stubAgentOnModel(config, modelFlag = false)

            val error =
                shouldThrow<AdvancedExecutionNotSupportedException> {
                    agentService.findAgentByName("legacy-advanced", context)
                }

            error.message shouldContain "Agent 'legacy-advanced'"
        }

        "a LOOP agent is unaffected by the model's advanced execution support" {
            val config = agentConfig(name = "loop-any-model").copy(executionMode = ExecutionMode.LOOP)

            for (flag in listOf(true, false)) {
                stubAgentOnModel(config, modelFlag = flag)
                (agentService.findAgentByName("loop-any-model", context) is AgentLoop) shouldBe true
            }
        }

        "resolveDefinition still returns the definition of an ADVANCED agent on a model without support" {
            // The /definition inspection endpoint must keep working so an admin can see the misconfiguration.
            val config = agentConfig(name = "inspectable-advanced").copy(executionMode = ExecutionMode.ADVANCED)
            stubAgentOnModel(config, modelFlag = false)

            val definition = agentService.resolveDefinition(config.metadata.id, namespaceId, userId = null)

            definition.executionMode shouldBe ExecutionMode.ADVANCED
            definition.resolvedModel.supportsAdvancedExecution shouldBe false
        }

        // -------------------------------------------------------------------------
        // ExecutionMode.LOOP wiring — AgentLoop instantiation
        // -------------------------------------------------------------------------

        "findAgentByName with executionMode=LOOP returns an AgentLoop without calling getChatClient" {
            val config =
                agentConfig(name = "loop-agent", modelName = "sonnet")
                    .copy(executionMode = io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode.LOOP)
            val model = modelConfig(alias = "sonnet")
            val provider = providerConfig()

            every { agentConfigService.findByName(namespaceId, "loop-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns model
            every { aiProviderService.getById(aiProviderId) } returns provider

            val agent = agentService.findAgentByName("loop-agent", context)

            (agent is AgentLoop) shouldBe true
            agent.name shouldBe "loop-agent"
            // LOOP mode must never create a chat client — no LLM provider is involved.
            verify(exactly = 0) { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) }
        }

        "findAgentByName with advancedExecution=true wires redirectGuideline into AgentAdvancedContext" {
            val redirectConfig =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "REDIRECT_PROD",
                    integrationType = "REDIRECT",
                    parameters = testObjectMapper.readTree("""{"guideline": "Always redirect to TRSharing when finished."}"""),
                )
            val config =
                agentConfig(name = "advanced-redirect-agent", modelName = "sonnet")
                    .copy(advancedExecution = true, integrations = mapOf("REDIRECT_PROD" to null))
            every { agentConfigService.findByName(namespaceId, "advanced-redirect-agent") } returns config
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns
                modelConfig(alias = "sonnet", supportsAdvancedExecution = true)
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(redirectConfig)

            val agent = agentService.findAgentByName("advanced-redirect-agent", context) as AgentAdvanced

            val contextField = AgentAdvanced::class.java.getDeclaredField("context").apply { isAccessible = true }
            val advancedCtx = contextField.get(agent) as AgentAdvancedContext
            advancedCtx.redirectGuideline shouldBe "Always redirect to TRSharing when finished."
        }

        // -------------------------------------------------------------------------
        // Integration load failure notice: only names reach the model and the case, never the exception.
        // The REAL ToolResolverService is used so the whole path plugin -> resolver -> instructions/WarnEvent
        // is exercised: a mock would hide a leak between the layers.
        // -------------------------------------------------------------------------

        /** Runs one agent on a live case whose integration `ATLASSIAN` is served by [plugin]; returns the agent and the emitted events. */
        suspend fun runWithIntegration(
            agentName: String,
            plugin: ToolPlugin,
            emitEventAvailable: Boolean = true,
        ): Pair<AgentSimple, List<CaseEvent>> {
            val emitted = mutableListOf<CaseEvent>()
            val integration =
                IntegrationConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    name = "ATLASSIAN",
                    integrationType = "ATLASSIAN_TYPE",
                    description = "Atlassian workspace",
                )
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(integration)
            every { toolRegistryService.findPlugin("ATLASSIAN_TYPE") } returns plugin
            every { agentConfigService.findByName(namespaceId, agentName) } returns
                agentConfig(name = agentName, instructions = "Base instructions", modelName = "sonnet")
                    .copy(integrations = mapOf("ATLASSIAN" to null))
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)

            val realResolverService = realToolResolverAgentService()
            val recordingEmit: ((CaseEvent) -> CaseEvent)? =
                if (emitEventAvailable) {
                    { event: CaseEvent ->
                        emitted.add(event)
                        event
                    }
                } else {
                    null
                }
            return try {
                val liveCase = context.copy(emitEvent = recordingEmit)
                (realResolverService.findAgentByName(agentName, liveCase) as AgentSimple) to emitted
            } finally {
                every { toolRegistryService.findPlugin(any()) } returns null
            }
        }

        val failingPlugin =
            object : ToolPlugin {
                override val integrationType = "ATLASSIAN_TYPE"
                override val configSchema: JsonNode? = null

                override fun provideTools(
                    config: JsonNode?,
                    configName: String?,
                    context: ToolContext?,
                ): List<StandardTool<*>> = throw Exception("secret=XYZ")
            }

        "a failing integration is named in the instructions and in a WarnEvent, and its secret is in neither" {
            val (agent, emitted) = runWithIntegration(agentName = "failing-agent", plugin = failingPlugin)

            val instructions = agent.instructions ?: ""
            instructions shouldContain "Integrations that failed to load in this run, their tools are missing: ATLASSIAN."
            // Only when the request needs it: the block also reaches agents that never use the integration.
            instructions shouldContain "Mention it only when the user's request needs one of them"
            instructions shouldContain "Do not guess a cause."
            // The block comes last, so the cached prefix of the prompt is unchanged.
            instructions.indexOf("Base instructions") shouldBe 0
            instructions.trimEnd().endsWith("Do not guess a cause.") shouldBe true
            instructions shouldNotContain "XYZ"
            (agent.systemPrompt ?: "") shouldNotContain "XYZ"

            val warnings = emitted.filterIsInstance<WarnEvent>()
            warnings.map { it.message } shouldBe
                listOf(
                    "Integration ATLASSIAN could not be loaded for this message. " +
                        "An administrator can find the cause in the server logs.",
                )
            warnings.single().caseId shouldBe caseId
            warnings.single().namespaceId shouldBe namespaceId
            emitted.forEach { it.toString() shouldNotContain "XYZ" }
        }

        "the failed integrations are listed sorted, once each, in the instructions" {
            val zulu =
                IntegrationConfig(metadata = EntityMetadata(), namespaceId = namespaceId, name = "ZULU", integrationType = "ATLASSIAN_TYPE")
            val alpha =
                IntegrationConfig(
                    metadata = EntityMetadata(),
                    namespaceId = namespaceId,
                    name = "ALPHA",
                    integrationType = "ATLASSIAN_TYPE",
                )
            every { integrationConfigService.findEffective(namespaceId, null) } returns listOf(zulu, alpha)
            every { toolRegistryService.findPlugin("ATLASSIAN_TYPE") } returns failingPlugin
            every { agentConfigService.findByName(namespaceId, "two-failures") } returns
                agentConfig(name = "two-failures", modelName = "sonnet").copy(integrations = mapOf("ZULU" to null, "ALPHA" to null))
            every { aiModelService.findAiModel(namespaceId, "sonnet") } returns modelConfig(alias = "sonnet")
            every { aiProviderService.getById(aiProviderId) } returns providerConfig()
            every { chatClientProvider.getChatClient(any(), any(), any(), promptCacheTtl = any()) } returns mockk<ChatClient>(relaxed = true)
            val emitted = mutableListOf<CaseEvent>()

            try {
                val agent =
                    realToolResolverAgentService().findAgentByName(
                        "two-failures",
                        context.copy(emitEvent = { event -> event.also { emitted.add(it) } }),
                    ) as AgentSimple

                agent.instructions shouldContain "their tools are missing: ALPHA, ZULU."
                emitted.filterIsInstance<WarnEvent>().map { it.message } shouldBe
                    listOf("ALPHA", "ZULU").map { IntegrationLoadFailureNotice.warnMessage(integrationName = it) }
            } finally {
                every { toolRegistryService.findPlugin(any()) } returns null
            }
        }

        "a run outside a live case still names the failed integration in the instructions, without emitting" {
            val (agent, emitted) =
                runWithIntegration(agentName = "no-emit-agent", plugin = failingPlugin, emitEventAvailable = false)

            agent.instructions shouldContain "their tools are missing: ATLASSIAN."
            emitted.shouldBeEmpty()
        }

        "nothing is appended and nothing is emitted when every integration loads" {
            val healthyPlugin =
                object : ToolPlugin {
                    override val integrationType = "ATLASSIAN_TYPE"
                    override val configSchema: JsonNode? = null

                    override fun provideTools(
                        config: JsonNode?,
                        configName: String?,
                        context: ToolContext?,
                    ): List<StandardTool<*>> = emptyList()
                }

            val (agent, emitted) = runWithIntegration(agentName = "healthy-agent", plugin = healthyPlugin)

            (agent.instructions ?: "") shouldNotContain "failed to load"
            (agent.instructions ?: "") shouldNotContain "Integration load failures"
            emitted.shouldBeEmpty()
        }
    }
}
