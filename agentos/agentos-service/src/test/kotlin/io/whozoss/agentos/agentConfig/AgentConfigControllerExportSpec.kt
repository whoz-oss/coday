package io.whozoss.agentos.agentConfig

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.testutil.yamlExportMapper
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.UserService
import org.springframework.http.HttpHeaders
import java.nio.file.Files
import java.time.Duration
import java.util.UUID

/**
 * Unit tests for [AgentConfigController.export].
 *
 * Permission checks are declarative (`@PreAuthorize`) and do not fire in a direct
 * unit-test invocation — only the YAML serialisation logic and service delegation
 * are exercised here.
 */
class AgentConfigControllerExportSpec : StringSpec({

    val service = mockk<AgentConfigService>()
    val agentService = mockk<AgentService>()
    val userService = mockk<UserService>(relaxed = true)
    val permissionService = mockk<PermissionService>(relaxed = true)
    val loopConfigGenerationService = mockk<io.whozoss.agentos.workflow.LoopConfigGenerationService>(relaxed = true)
    val namespaceService = mockk<io.whozoss.agentos.namespace.NamespaceService>(relaxed = true)
    val controller = AgentConfigController(service, agentService, userService, permissionService, namespaceService, yamlExportMapper(), loopConfigGenerationService)

    val namespaceId = UUID.randomUUID()

    fun config(
        id: UUID = UUID.randomUUID(),
        name: String = "my-agent",
        description: String? = null,
        instructions: String? = null,
        modelName: String? = null,
        integrations: Map<String, List<String>?>? = null,
        subAgents: List<String>? = null,
        docs: List<String>? = null,
    ) = AgentConfig(
        metadata = EntityMetadata(id = id),
        namespaceId = namespaceId,
        name = name,
        description = description,
        instructions = instructions,
        modelName = modelName,
        integrations = integrations,
        subAgents = subAgents,
        docs = docs,
        enabled = true,
        advancedExecution = true,
        externalMetadata = mapOf("theme" to "TALENT"),
    )

    beforeTest { clearAllMocks() }

    // -------------------------------------------------------------------------
    // Content-Disposition header
    // -------------------------------------------------------------------------

    "export returns a response with Content-Disposition attachment header" {
        val c = config(name = "my-agent")
        every { service.findById(c.metadata.id) } returns c

        val response = controller.export(c.metadata.id)

        response.headers.getFirst(HttpHeaders.CONTENT_DISPOSITION) shouldBe "attachment; filename=\"my-agent.yaml\""
    }

    // -------------------------------------------------------------------------
    // Filename sanitisation
    // -------------------------------------------------------------------------

    "export filename sanitises spaces and special chars to hyphens" {
        val c = config(name = "My Agent (v2)")
        every { service.findById(c.metadata.id) } returns c

        val response = controller.export(c.metadata.id)

        response.headers.getFirst(HttpHeaders.CONTENT_DISPOSITION) shouldBe "attachment; filename=\"my-agent-v2-.yaml\""
    }

    "export filename is derived from agent name lowercased with non-alphanumeric runs replaced by hyphens" {
        val c = config(name = "Code Reviewer --- 2024")
        every { service.findById(c.metadata.id) } returns c

        val response = controller.export(c.metadata.id)

        response.headers.getFirst(HttpHeaders.CONTENT_DISPOSITION) shouldBe
            "attachment; filename=\"code-reviewer-2024.yaml\""
    }

    // -------------------------------------------------------------------------
    // YAML body — included fields
    // -------------------------------------------------------------------------

    "export YAML contains name field" {
        val c = config(name = "coder")
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        // snakeyaml may quote string values; assert on key presence and value presence separately
        body shouldContain "name:"
        body shouldContain "coder"
    }

    "export YAML contains description when present" {
        val c = config(description = "Writes clean code")
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldContain "description:"
        body shouldContain "Writes clean code"
    }

    "export YAML contains instructions when present" {
        val c = config(instructions = "Be thorough and concise.")
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldContain "instructions:"
        body shouldContain "Be thorough and concise."
    }

    "export YAML contains modelName when present" {
        val c = config(modelName = "claude-sonnet-4-5")
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldContain "modelName:"
        body shouldContain "claude-sonnet-4-5"
    }

    "export YAML contains integrations map when present" {
        val c = config(integrations = mapOf("JIRA" to listOf("GetIssue"), "FILES" to null))
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldContain "integrations:"
        body shouldContain "JIRA:"
        body shouldContain "GetIssue"
    }

    "export YAML contains subAgents list when present" {
        val c = config(subAgents = listOf("reviewer", "fixer"))
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldContain "subAgents:"
        body shouldContain "reviewer"
        body shouldContain "fixer"
    }

    "export YAML contains docs list when present" {
        val c = config(docs = listOf("/path/to/guide.md"))
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldContain "docs:"
        body shouldContain "/path/to/guide.md"
    }

    // -------------------------------------------------------------------------
    // YAML body — built-in exchange states inside integrations are preserved
    // -------------------------------------------------------------------------

    "export YAML preserves a null integration value (all tools enabled)" {
        val c = config(integrations = mapOf("NAMESPACE_FILE_EXCHANGE" to null))
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldContain "integrations:"
        body.lines() shouldContain "  NAMESPACE_FILE_EXCHANGE:"
        body shouldNotContain "null"
    }

    "export YAML preserves an empty-list integration value (explicit opt-out)" {
        val c = config(integrations = mapOf("CASE_FILE_EXCHANGE" to emptyList()))
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldContain "integrations:"
        body shouldContain "CASE_FILE_EXCHANGE: []"
    }

    "export YAML preserves null and empty-list integration values alongside a regular integration" {
        val c = config(
            integrations = mapOf(
                "JIRA" to listOf("GetIssue"),
                "NAMESPACE_FILE_EXCHANGE" to null,
                "CASE_FILE_EXCHANGE" to emptyList(),
            ),
        )
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldContain "JIRA:"
        body shouldContain "GetIssue"
        body.lines() shouldContain "  NAMESPACE_FILE_EXCHANGE:"
        body shouldNotContain "null"
        body shouldContain "CASE_FILE_EXCHANGE: []"
    }

    // -------------------------------------------------------------------------
    // YAML body — excluded fields (scope metadata)
    // -------------------------------------------------------------------------

    "export YAML does not contain id" {
        val c = config()
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "id:"
    }

    "export YAML does not contain namespaceId" {
        val c = config()
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "namespaceId:"
    }

    "export YAML does not contain enabled" {
        val c = config()
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "enabled:"
    }

    "export YAML does not contain advancedExecution" {
        val c = config()
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "advancedExecution:"
    }

    "export YAML does not contain externalMetadata" {
        val c = config()
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "externalMetadata:"
    }

    // -------------------------------------------------------------------------
    // YAML body — null/empty fields omitted
    // -------------------------------------------------------------------------

    "export YAML omits description when null" {
        val c = config(description = null)
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "description:"
    }

    "export YAML omits instructions when null" {
        val c = config(instructions = null)
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "instructions:"
    }

    "export YAML omits modelName when null" {
        val c = config(modelName = null)
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "modelName:"
    }

    "export YAML omits integrations when null" {
        val c = config(integrations = null)
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "integrations:"
    }

    "export YAML omits integrations when empty map" {
        val c = config(integrations = emptyMap())
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "integrations:"
    }

    "export YAML omits subAgents when null" {
        val c = config(subAgents = null)
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "subAgents:"
    }

    "export YAML omits subAgents when empty list" {
        val c = config(subAgents = emptyList())
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "subAgents:"
    }

    "export YAML omits docs when null" {
        val c = config(docs = null)
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "docs:"
    }

    "export YAML omits docs when empty list" {
        val c = config(docs = emptyList())
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldNotContain "docs:"
    }

    // -------------------------------------------------------------------------
    // Minimal export (name only)
    // -------------------------------------------------------------------------

    "export YAML with only name produces minimal output containing just name" {
        val c = config(name = "minimal")
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        // snakeyaml may quote the value; assert on key and value separately
        body shouldContain "name:"
        body shouldContain "minimal"
        body shouldNotContain "description:"
        body shouldNotContain "instructions:"
        body shouldNotContain "modelName:"
        body shouldNotContain "integrations:"
        body shouldNotContain "subAgents:"
        body shouldNotContain "delegationModels:"
        body shouldNotContain "docs:"
    }

    // -------------------------------------------------------------------------
    // 404 on missing entity
    // -------------------------------------------------------------------------

    "export throws ResourceNotFoundException when AgentConfig is not found" {
        val id = UUID.randomUUID()
        every { service.findById(id) } returns null

        shouldThrow<ResourceNotFoundException> { controller.export(id) }
    }

    // -------------------------------------------------------------------------
    // Response body is non-null
    // -------------------------------------------------------------------------

    "export response body is non-null for a valid config" {
        val c = config(name = "test-agent", description = "A test")
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body

        (body != null) shouldBe true
    }
    "export preserves an explicit timeout and omits an inherited one" {
        for (timeout in listOf(null, 3600)) {
            val c = config().copy(delegationTimeoutSeconds = timeout)
            every { service.findById(c.id) } returns c
            val yaml = controller.export(c.id).body!!
            if (timeout == null) yaml shouldNotContain "delegationTimeoutSeconds"
            else yaml shouldContain "delegationTimeoutSeconds: 3600"
        }
    }

    // -------------------------------------------------------------------------
    // Readable output and exact round-trip (#1794)
    // -------------------------------------------------------------------------

    "export writes readable YAML: block scalars, plain strings and bare null keys" {
        val c =
            config(
                name = "ExampleAgent",
                description = "A specialist agent.\nHandles example tasks.",
                instructions = "First paragraph.\n\n## Rules\n- Answer in French\n- Be brief",
                integrations = linkedMapOf("FILES" to null, "PROJECT_SCRIPTS" to listOf("gradle")),
            ).copy(skillSelectors = listOf("agent-brief"))
        every { service.findById(c.metadata.id) } returns c

        val body = controller.export(c.metadata.id).body!!

        body shouldBe
            """
            name: ExampleAgent
            description: |-
              A specialist agent.
              Handles example tasks.
            instructions: |-
              First paragraph.

              ## Rules
              - Answer in French
              - Be brief
            executionMode: ADVANCED
            integrations:
              FILES:
              PROJECT_SCRIPTS:
                - gradle
            skillSelectors:
              - agent-brief

            """.trimIndent()
    }

    "exported YAML re-imported by the filesystem repository gives back every exported field" {
        val source =
            config(
                name = "Round Trip",
                description = "Handles: tricky # text\n  indented line\n\nwith \"quotes\", 'single' and back\\slash\n",
                instructions =
                    "Intro: see `x`\n\n```kotlin\nfun main() {\n    println(\"hi \\\\ there\")  # not a comment\n}\n```\n\n" +
                        "- item: with colon\ntrailing space \nlast line\n\n",
                modelName = "123",
                integrations =
                    linkedMapOf(
                        "ALL_TOOLS" to null,
                        "OPTED_OUT" to emptyList(),
                        "RESTRICTED" to listOf("GetIssue", "true", "*star"),
                    ),
                subAgents = listOf("*Fixer", "Reviewer"),
            ).copy(delegationTimeoutSeconds = 3600, delegationModels = listOf("small", "Large"), skillSelectors = listOf("core/**", "2024-01-01"))
        every { service.findById(source.metadata.id) } returns source

        val body = controller.export(source.metadata.id).body!!

        val root = Files.createTempDirectory("agent-export-roundtrip")
        val agentsDir = Files.createDirectories(root.resolve("agents"))
        Files.writeString(agentsDir.resolve("x.yaml"), body)
        val delegate = mockk<AgentConfigRepository>()
        every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()
        val namespaceRepository = mockk<NamespaceRepository>()
        every { namespaceRepository.findByIds(listOf(namespaceId)) } returns
            listOf(Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = root.toString()))

        val imported =
            FilesystemAgentConfigRepository(delegate, namespaceRepository, ttl = Duration.ofMinutes(5))
                .findByParent(namespaceId)
                .single()

        imported.name shouldBe source.name
        imported.description shouldBe source.description
        imported.instructions shouldBe source.instructions
        imported.modelName shouldBe source.modelName
        imported.integrations shouldBe source.integrations
        imported.subAgents shouldBe source.subAgents
        imported.delegationTimeoutSeconds shouldBe source.delegationTimeoutSeconds
        imported.delegationModels shouldBe source.delegationModels
        imported.skillSelectors shouldBe source.skillSelectors
    }


    "export writes the resolved execution mode, and omits the default SIMPLE" {
        val legacyAdvanced = config()
        val loop = config().copy(executionMode = ExecutionMode.LOOP)
        val simple = config().copy(advancedExecution = false)
        listOf(legacyAdvanced, loop, simple).forEach { every { service.findById(it.metadata.id) } returns it }

        controller.export(legacyAdvanced.metadata.id).body!! shouldContain Regex("executionMode: \"?ADVANCED")
        controller.export(loop.metadata.id).body!! shouldContain Regex("executionMode: \"?LOOP")
        controller.export(simple.metadata.id).body!! shouldNotContain "executionMode"
    }
})
