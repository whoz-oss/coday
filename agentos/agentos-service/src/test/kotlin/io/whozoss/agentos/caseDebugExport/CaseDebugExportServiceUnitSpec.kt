package io.whozoss.agentos.caseDebugExport

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agent.ResolvedAgentDefinition
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseStartedEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.testutil.yamlExportMapper
import io.whozoss.agentos.usage.UsageRecordService
import io.whozoss.agentos.user.User
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.module.kotlin.jacksonMapperBuilder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Unit tests for [CaseDebugExportService]: the case tree the caller may read, the files of the archive, the agents and
 * integrations, and the agents that cannot be resolved.
 */
class CaseDebugExportServiceUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val caller =
            User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "alice", email = "alice@example.com")
        // Jackson 3: mappers are immutable and built once; Java time support is built in.
        val objectMapper = jacksonMapperBuilder().disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS).build()
        val clock = Clock.fixed(Instant.parse("2026-12-08T09:00:00Z"), ZoneOffset.UTC)

        val root =
            Case(
                metadata = EntityMetadata(created = Instant.parse("2026-12-01T10:00:00Z")),
                namespaceId = namespaceId,
                title = "Root",
            )
        val readable =
            Case(
                metadata = EntityMetadata(created = Instant.parse("2026-12-01T10:05:00Z")),
                namespaceId = namespaceId,
                title = "Readable sub-case",
                parentCaseId = root.id,
                status = CaseStatus.ERROR,
            )
        val hidden =
            Case(
                metadata = EntityMetadata(created = Instant.parse("2026-12-01T10:06:00Z")),
                namespaceId = namespaceId,
                title = "Hidden sub-case",
                parentCaseId = root.id,
            )
        val belowHidden = Case(namespaceId = namespaceId, title = "Below the hidden one", parentCaseId = hidden.id)

        val builder =
            AgentConfig(
                namespaceId = namespaceId,
                name = "Builder",
                instructions = "Build things.",
                integrations = mapOf("case-exchange" to null, "github" to null),
            )
        val tester = AgentConfig(namespaceId = namespaceId, name = "Tester")
        // A Reviewer ran, then its config was deleted and a new one with the same name was created.
        val deletedReviewerId = UUID.randomUUID()
        val newReviewer =
            AgentConfig(namespaceId = namespaceId, name = "Reviewer", instructions = "Not the one that ran.")
        val exchange = IntegrationConfig(namespaceId = namespaceId, name = "case-exchange", integrationType = "FILE")
        val github =
            IntegrationConfig(
                namespaceId = namespaceId,
                name = "github",
                integrationType = "MCP_STDIO",
                parameters = objectMapper.readTree("""{"env": {"GITHUB_TOKEN": "ghp_secret"}, "command": "gh-mcp"}"""),
            )
        val unrelated = IntegrationConfig(namespaceId = namespaceId, name = "jira", integrationType = "HTTP_API")

        val rootEvents: List<CaseEvent> =
            listOf(
                AgentRunningEvent(
                    namespaceId = namespaceId,
                    caseId = root.id,
                    agentId = builder.id,
                    agentName = "Builder",
                ),
                AgentRunningEvent(
                    namespaceId = namespaceId,
                    caseId = root.id,
                    agentId = deletedReviewerId,
                    agentName = "Reviewer",
                ),
                WarnEvent(
                    namespaceId = namespaceId,
                    caseId = root.id,
                    message = "No ToolCallback found for tool name: GH_PLACEHOLDER",
                ),
                SubCaseStartedEvent(
                    namespaceId = namespaceId,
                    caseId = root.id,
                    delegationId = UUID.randomUUID(),
                    toolRequestId = "delegate",
                    subCaseId = readable.id,
                    agentName = "Tester",
                    task = "test it",
                    resumed = false,
                ),
            )

        val tool =
            mockk<StandardTool<*>> {
                every { name } returns "case-exchange__editFiles"
                every { description } returns "Edit files"
                every { inputSchema } returns """{"type":"object","properties":{"edits":{"type":"array"}}}"""
            }

        // With a user, the instructions carry their identity and more tools are granted.
        fun definition(
            config: AgentConfig,
            withUser: Boolean,
        ) = ResolvedAgentDefinition(
            agentConfigId = config.id,
            name = config.name,
            systemPrompt = "## Context: demo",
            instructions = config.instructions + if (withUser) "\n- email: alice@example.com" else "",
            resolvedModelApiName = "gpt-x",
            resolvedProviderName = "openai",
            resolvedModelId = UUID.randomUUID(),
            resolvedProviderId = UUID.randomUUID(),
            resolvedModel = AiModel(aiProviderId = UUID.randomUUID(), apiModelName = "gpt-x"),
            resolvedProvider =
                AiProvider(
                    name = "openai",
                    apiType = AiApiType.OpenAI,
                    apiKey = "sk-provider-secret",
                ),
            tools = if (withUser) listOf(tool) else emptyList(),
            executionMode = ExecutionMode.SIMPLE,
            namespaceId = namespaceId,
            userId = caller.id,
        )

        fun service(callerReadsHidden: Boolean = false): CaseDebugExportService {
            val caseService = mockk<CaseService> { every { findById(root.id, any()) } returns root }
            val caseRepository =
                mockk<CaseRepository> {
                    every { findDescendants(root.id) } returns
                        listOf(
                            belowHidden,
                            readable,
                            hidden,
                        )
                }
            val caseEventService =
                mockk<CaseEventService> {
                    every { findByParent(any()) } returns emptyList()
                    every { findByParent(root.id) } returns rootEvents
                }
            val usageRecordService = mockk<UsageRecordService> { every { findByCaseId(any()) } returns emptyList() }
            val agentConfigService =
                mockk<AgentConfigService> {
                    every { findById(any(), any()) } returns null
                    every { findById(builder.id, any()) } returns builder
                    every { findByName(any(), any()) } returns null
                    every { findByName(namespaceId, "Tester") } returns tester
                    every { findByName(namespaceId, "Reviewer") } returns newReviewer
                }
            val agentService =
                mockk<AgentService> {
                    coEvery { resolveDefinition(builder.id, namespaceId, null) } returns
                        definition(
                            builder,
                            withUser = false,
                        )
                    coEvery { resolveDefinition(builder.id, namespaceId, caller.id) } returns
                        definition(
                            builder,
                            withUser = true,
                        )
                    coEvery {
                        resolveDefinition(
                            tester.id,
                            namespaceId,
                            null,
                        )
                    } throws IllegalStateException("MCP server unreachable")
                }
            val integrationConfigService =
                // Only the namespace and platform layers: the user layer of the caller is never read.
                mockk<IntegrationConfigService> {
                    every { findEffective(namespaceId, null) } returns
                        listOf(
                            exchange,
                            github,
                            unrelated,
                        )
                }
            val permissionService =
                mockk<PermissionService> {
                    every { filterVisibleIds(caller.id.toString(), EntityType.CASE, any(), Action.READ) } answers {
                        val ids = thirdArg<Collection<String>>()
                        ids.filter { callerReadsHidden || it != hidden.id.toString() }.toSet()
                    }
                    every {
                        filterVisibleIds(
                            caller.id.toString(),
                            EntityType.AGENT_CONFIG,
                            any(),
                            Action.READ,
                        )
                    } answers { thirdArg<Collection<String>>().toSet() }
                    every {
                        filterVisibleIds(
                            caller.id.toString(),
                            EntityType.INTEGRATION_CONFIG,
                            any(),
                            Action.READ,
                        )
                    } answers { thirdArg<Collection<String>>().toSet() }
                }
            return CaseDebugExportService(
                caseService = caseService,
                caseRepository = caseRepository,
                caseEventService = caseEventService,
                usageRecordService = usageRecordService,
                agentConfigService = agentConfigService,
                agentService = agentService,
                integrationConfigService = integrationConfigService,
                permissionService = permissionService,
                objectMapper = objectMapper,
                yamlExportMapper = yamlExportMapper(),
                clock = clock,
            )
        }

        fun unzip(export: CaseDebugExport): Map<String, String> {
            val content = ByteArrayOutputStream().also { export.writeTo(it) }.toByteArray()
            val files = LinkedHashMap<String, String>()
            ZipInputStream(ByteArrayInputStream(content)).use { zip ->
                generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes().decodeToString() }
            }
            return files
        }

        "the archive holds the readable case tree, the agents, the integrations used, and leaves the rest out" {
            val export = service().export(root.id, caller)
            val files = unzip(export)

            export.fileName shouldBe "agentos-case-${root.id.toString().take(8)}-debug.zip"
            files.keys.toList() shouldContainExactly
                listOf(
                    "README.md",
                    "manifest.json",
                    "config/agents/builder.yaml",
                    "agents/builder.resolved.json",
                    "config/agents/tester.yaml",
                    "config/integrations/case-exchange.yaml",
                    "config/integrations/github.yaml",
                    "cases/${root.id}/case.json",
                    "cases/${root.id}/events.jsonl",
                    "cases/${root.id}/timeline.md",
                    "cases/${root.id}/usage.json",
                    "cases/${readable.id}/case.json",
                    "cases/${readable.id}/events.jsonl",
                    "cases/${readable.id}/timeline.md",
                    "cases/${readable.id}/usage.json",
                )

            val manifest = objectMapper.readTree(files.getValue("manifest.json"))
            manifest["rootCaseId"].asString() shouldBe root.id.toString()
            manifest["exportedAt"].asText() shouldBe "2026-12-08T09:00:00Z"
            manifest["cases"].values().map { it["id"].asText() to it["depth"].asInt() } shouldContainExactly
                listOf(root.id.toString() to 0, readable.id.toString() to 1)
            manifest["omittedSubCases"].asInt() shouldBe 2
            manifest["agents"][1]["resolutionError"].asText() shouldBe "MCP server unreachable"
            export.paths shouldBe files.keys.toList()
            manifest["anomalies"].values().map { it["kind"].asText() } shouldContainExactly
                listOf("WARNING", "SUB_CASE_WITHOUT_END", "CASE_ENDED_BADLY")
        }

        "every stored event is one JSON line, typed like the REST API" {
            val files = unzip(service().export(root.id, caller))

            val lines = files.getValue("cases/${root.id}/events.jsonl").trimEnd().lines()
            lines.size shouldBe 4
            lines.map { objectMapper.readTree(it)["type"].asText() } shouldContainExactly
                listOf("AgentRunningEvent", "AgentRunningEvent", "WarnEvent", "SubCaseStartedEvent")
        }

        "the resolved agent carries the tool schemas and never the provider key; integration credentials are masked" {
            val files = unzip(service().export(root.id, caller))

            val resolved = objectMapper.readTree(files.getValue("agents/builder.resolved.json"))
            resolved["tools"][0]["name"].asText() shouldBe "case-exchange__editFiles"
            resolved["tools"][0]["inputSchema"]["properties"]["edits"]["type"].asText() shouldBe "array"
            files.getValue("agents/builder.resolved.json") shouldNotContain "sk-provider-secret"
            // The tools come with the caller's access, the instructions without anything personal to them.
            resolved["instructions"].asText() shouldBe "Build things."
            files.getValue("agents/builder.resolved.json") shouldNotContain "alice@example.com"

            val github = files.getValue("config/integrations/github.yaml")
            github shouldContain REDACTED
            github shouldContain "gh-mcp"
            github shouldNotContain "ghp_secret"
            files.getValue("README.md") shouldContain "redacted: `env.GITHUB_TOKEN`"
        }

        "the README points to the anomalies and the sub-cases left out" {
            val readme = unzip(service().export(root.id, caller)).getValue("README.md")

            readme shouldContain "**WARNING** · `cases/${root.id}`"
            readme shouldContain "GH_PLACEHOLDER"
            readme shouldContain "2 sub-case(s) left out"
            readme shouldContain "  - [Readable sub-case](cases/${readable.id}/timeline.md)"
        }

        "an agent deleted since its run is reported missing, never replaced by a config that now has its name" {
            val files = unzip(service().export(root.id, caller))

            val manifest = objectMapper.readTree(files.getValue("manifest.json"))
            manifest["agents"].values().map { it["name"].asText() } shouldContainExactly listOf("Builder", "Tester")
            manifest["missingAgents"].values().map {
                Triple(
                    it["name"].asText(),
                    it["agentConfigId"].asText(),
                    it["reason"].asText(),
                )
            } shouldContainExactly
                listOf(Triple("Reviewer", deletedReviewerId.toString(), "NOT_FOUND"))
            files.keys.filter { it.contains("reviewer") } shouldBe emptyList()
            files.getValue("README.md") shouldContain
                "- Reviewer (config `$deletedReviewerId`) · not in the archive: no such config any more"
        }

        "a sub-case the caller may read is exported with what lies below it" {
            val manifest =
                objectMapper.readTree(
                    unzip(
                        service(callerReadsHidden = true).export(
                            root.id,
                            caller,
                        ),
                    ).getValue("manifest.json"),
                )

            manifest["cases"].values().map { it["title"].asText() } shouldContainExactly
                listOf("Root", "Readable sub-case", "Hidden sub-case", "Below the hidden one")
            manifest["omittedSubCases"].asInt() shouldBe 0
        }
    })
