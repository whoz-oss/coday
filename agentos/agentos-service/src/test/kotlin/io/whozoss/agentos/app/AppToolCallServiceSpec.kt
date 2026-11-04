package io.whozoss.agentos.app

import com.fasterxml.jackson.databind.JsonNode
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.RunIntegrationCustomizer
import io.whozoss.agentos.auth.AuthService
import io.whozoss.agentos.auth.AuthServiceFactory
import io.whozoss.agentos.auth.OAuthFlowService
import io.whozoss.agentos.auth.StaticCredentialFactory
import io.whozoss.agentos.authSetting.ApiKeyAuthSetting
import io.whozoss.agentos.authSetting.OAuthMcpDiscoverableAuthSetting
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exchange.ExchangeToolsConfigProperties
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.integrationConfig.IntegrationTypeRegistry
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.credential.CredentialType
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.sdk.tool.ToolPlugin
import io.whozoss.agentos.tool.ToolRegistryService
import io.whozoss.agentos.tool.ToolResolverService
import io.whozoss.agentos.user.User
import org.pf4j.PluginManager
import java.util.UUID

class AppToolCallServiceSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val user = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "alice@example.com")

        class Recorder {
            val provided = mutableListOf<String>()
            var executedWith: Pair<String?, ToolContext>? = null
        }

        fun tool(
            name: String,
            recorder: Recorder,
        ): StandardTool<Nothing> =
            object : StandardTool<Nothing> {
                override val name = name
                override val description = name
                override val inputSchema = """{"type":"object"}"""
                override val version = "1.0.0"
                override val paramType: Class<Nothing>? = null

                override suspend fun execute(
                    input: Nothing?,
                    context: ToolContext,
                ) = ToolExecutionResult.success("ok")

                override suspend fun executeWithJson(
                    json: String?,
                    context: ToolContext,
                ): ToolExecutionResult {
                    recorder.executedWith = json to context
                    return ToolExecutionResult.success("created ${context.credentialProvider?.invoke()?.data?.get("accessToken")}")
                }
            }

        fun plugin(
            type: String,
            recorder: Recorder,
            vararg toolNames: String,
        ): ToolPlugin =
            object : ToolPlugin {
                override val integrationType = type
                override val configSchema: JsonNode? = null

                override fun provideTools(
                    config: JsonNode?,
                    configName: String?,
                    context: ToolContext?,
                ): List<StandardTool<*>> {
                    recorder.provided += configName.orEmpty()
                    return toolNames.map { tool(it, recorder) }
                }
            }

        fun resolver(plugins: List<ToolPlugin>): ToolResolverService {
            val pluginManager = mockk<PluginManager>(relaxed = true)
            every { pluginManager.getExtensions(ToolPlugin::class.java) } returns plugins
            every { pluginManager.whichPlugin(any()) } returns null
            val registry = ToolRegistryService(pluginManager, mockk<IntegrationTypeRegistry>(relaxed = true), ExchangeToolsConfigProperties())
            registry.initialize()
            return ToolResolverService(registry)
        }

        val jira =
            IntegrationConfig(namespaceId = namespaceId, name = "ATLASSIAN", integrationType = "MCP_HTTP", authSettingName = "ATLASSIAN")
        val other = IntegrationConfig(namespaceId = namespaceId, name = "OTHER", integrationType = "OTHER_TYPE", autoGrant = true)
        val oauth = OAuthMcpDiscoverableAuthSetting(name = "ATLASSIAN", resourceUrl = "https://mcp.example")
        val stored =
            Credential(userId = user.id, authSettingId = oauth.metadata.id, credentialType = CredentialType.OAUTH_TOKENS, data = mapOf("accessToken" to "t0k"))

        class Fixture(
            val service: AppToolCallService,
            val recorder: Recorder,
            val oAuthFlowService: OAuthFlowService,
        )

        val case = Case(namespaceId = namespaceId, title = "Factory run")
        val foreignCase = Case(namespaceId = UUID.randomUUID(), title = "elsewhere")
        val seenContexts = mutableListOf<AgentExecutionContext>()

        /** Stands for GitToolsRunIntegration: rebinds ATLASSIAN's parameters to the case it runs in. */
        val customizer =
            RunIntegrationCustomizer { configs, context ->
                seenContexts += context
                configs.map { if (it.name == "ATLASSIAN" && context.caseId != null) it.copy(description = "bound to ${context.caseId}") else it }
            }

        fun fixture(
            storedCredential: Credential?,
            setting: io.whozoss.agentos.authSetting.AuthSetting = oauth,
        ): Fixture {
            val recorder = Recorder()
            val authService =
                mockk<AuthService> {
                    every { resolveAuthSetting("ATLASSIAN") } returns setting
                    every { resolveCredential(any()) } returns null
                }
            val oAuthFlowService = mockk<OAuthFlowService> { every { resolveStoredOAuthCredential(any(), any()) } returns storedCredential }
            val service =
                AppToolCallService(
                    integrationConfigService = mockk<IntegrationConfigService> { every { findEffective(any(), any()) } returns listOf(jira, other) },
                    toolResolverService =
                        resolver(
                            listOf(
                                plugin("MCP_HTTP", recorder, "ATLASSIAN__createJiraIssue", "ATLASSIAN__deleteEverything"),
                                plugin("OTHER_TYPE", recorder, "OTHER__x"),
                            ),
                        ),
                    authServiceFactory = mockk<AuthServiceFactory> { every { create(namespaceId, user.id) } returns authService },
                    oAuthFlowService = oAuthFlowService,
                    staticCredentialFactory =
                        mockk<StaticCredentialFactory> {
                            every { fromAuthSetting(any(), any()) } answers {
                                Credential(userId = user.id, authSettingId = UUID.randomUUID(), credentialType = CredentialType.API_KEY, data = mapOf("accessToken" to "static"))
                            }
                        },
                    caseService =
                        mockk<CaseService> {
                            every { findById(case.id, false) } returns case
                            every { findById(foreignCase.id, false) } returns foreignCase
                        },
                    runIntegrationCustomizers = listOf(customizer),
                )
            return Fixture(service, recorder, oAuthFlowService)
        }

        "runs the tool with the user's stored OAuth token, instantiating only its integration" {
            val f = fixture(stored)

            val result = f.service.call("coday-durable", namespaceId, user, "ATLASSIAN__createJiraIssue", """{"summary":"boom"}""")

            result.success shouldBe true
            result.output shouldBe "created t0k"
            f.recorder.provided shouldBe listOf("ATLASSIAN")
            val (json, context) = f.recorder.executedWith!!
            json shouldBe """{"summary":"boom"}"""
            context.userId shouldBe user.id
            context.agentName shouldBe "app:coday-durable"
        }

        "never starts an interactive flow: no stored token is AUTHORIZATION_REQUIRED and nothing runs" {
            val f = fixture(storedCredential = null)

            val result = f.service.call("coday-durable", namespaceId, user, "ATLASSIAN__createJiraIssue", "{}")

            result.success shouldBe false
            result.errorType shouldBe AppToolCallService.AUTHORIZATION_REQUIRED
            result.errorMessage!! shouldContain "authorize integration 'ATLASSIAN'"
            f.recorder.executedWith shouldBe null
            f.recorder.provided shouldBe emptyList()
            verify(exactly = 1) { f.oAuthFlowService.resolveStoredOAuthCredential(user.id, oauth) }
        }

        val durable =
            AppProperties.Registration(name = "coday-durable", tools = listOf("ATLASSIAN__createJiraIssue", "DATADOG__search_datadog_logs"))

        "connections: one entry per granted integration, connected or to authorize" {
            fixture(stored).service.connections(durable, namespaceId, user).map { it.integration to it.status } shouldBe
                listOf("ATLASSIAN" to AppConnection.CONNECTED, "DATADOG" to AppConnection.NOT_CONFIGURED)

            val missing = fixture(storedCredential = null).service.connections(durable, namespaceId, user).first()
            missing.status shouldBe AppConnection.AUTHORIZATION_REQUIRED
            missing.canAuthorize shouldBe true
        }

        "authorize starts the OAuth flow and returns its URL; a key setting has nothing to authorize" {
            val f = fixture(storedCredential = null)
            coEvery { f.oAuthFlowService.startAuthorization(user.id, oauth) } returns "https://provider/authorize?state=s"

            f.service.authorize(namespaceId, user, "ATLASSIAN").authorizationUrl shouldBe "https://provider/authorize?state=s"
            f.service.authorize(namespaceId, user, "NOPE").error!! shouldContain "No integration 'NOPE'"

            val key = fixture(storedCredential = null, setting = ApiKeyAuthSetting(name = "ATLASSIAN", apiKey = "k"))
            key.service.authorize(namespaceId, user, "ATLASSIAN").error!! shouldContain "nothing to authorize"
        }

        "tools lists only the granted tools of the integration, with their schemas" {
            fixture(stored).service.tools(durable, namespaceId, user, "ATLASSIAN").map { it.name } shouldBe listOf("ATLASSIAN__createJiraIssue")
        }

        "a key setting falls back to its static secret" {
            val f = fixture(storedCredential = null, setting = ApiKeyAuthSetting(name = "ATLASSIAN", apiKey = "k"))

            val result = f.service.call("coday-durable", namespaceId, user, "ATLASSIAN__createJiraIssue", null)

            result.output shouldBe "created static"
            verify(exactly = 0) { f.oAuthFlowService.resolveStoredOAuthCredential(any(), any()) }
        }

        "an unknown integration or tool is TOOL_NOT_AVAILABLE" {
            val f = fixture(stored)

            f.service.call("a", namespaceId, user, "NOPE__x", null).errorType shouldBe AppToolCallService.TOOL_NOT_AVAILABLE
            f.service.call("a", namespaceId, user, "noPrefix", null).errorType shouldBe AppToolCallService.TOOL_NOT_AVAILABLE
            f.service.call("a", namespaceId, user, "ATLASSIAN__missing", null).errorType shouldBe AppToolCallService.TOOL_NOT_AVAILABLE
        }
    
        "with a case, integrations are adjusted as for an agent run of that case" {
            val f = fixture(stored)
            seenContexts.clear()

            val result = f.service.call("factory", namespaceId, user, "ATLASSIAN__createJiraIssue", "{}", case.id)

            result.success shouldBe true
            val context = seenContexts.single()
            context.caseId shouldBe case.id
            context.userId shouldBe user.id
            context.caseCreatedAt shouldBe case.metadata.created
        }

        "a case of another namespace is refused before anything runs" {
            val f = fixture(stored)

            val result = f.service.call("factory", namespaceId, user, "ATLASSIAN__createJiraIssue", "{}", foreignCase.id)

            result.errorType shouldBe AppToolCallService.TOOL_NOT_AVAILABLE
            f.recorder.executedWith shouldBe null
        }
    })
