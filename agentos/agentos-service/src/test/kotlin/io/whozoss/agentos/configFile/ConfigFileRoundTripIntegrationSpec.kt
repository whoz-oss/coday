package io.whozoss.agentos.configFile

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agent.ResolvedAgentDefinition
import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.plugin.filesystem.FilesystemEntityKind
import io.whozoss.agentos.plugin.filesystem.filesystemEntityId
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.security.SuperAdminCallerSpec
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.RequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Taking an agent file into the database and back changes nothing the agent runs with. The agent is
 * read the way the form reads it, saved the way the form saves it (the whole agent, with only the
 * field the user changed), then its copy is discarded. At each step, what the agent runs with (its
 * resolved definition: prompts, model, tools, skills, mode) is compared with what its file gives.
 *
 * The file sets the values that a careless round trip turns into others: an opt-out (an empty tool
 * list) of an integration granted to every agent, which null would turn into every tool; a tool
 * allowlist; a block of text; the legacy `advancedExecution`. The only difference a copy may make is
 * the one the panel announces: it runs without the `docs` of its file, which only a file holds.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ConfigFileRoundTripIntegrationSpec : SuperAdminCallerSpec() {
    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var namespaceService: NamespaceService

    @Autowired lateinit var aiProviderService: AiProviderService

    @Autowired lateinit var aiModelService: AiModelService

    @Autowired lateinit var integrationConfigService: IntegrationConfigService

    @Autowired lateinit var agentService: AgentService

    private val json = jacksonObjectMapper()

    private val yaml = YAMLMapper()

    private lateinit var namespace: Namespace
    private lateinit var root: Path

    /** What an agent runs with, as [AgentService.resolveDefinition] gives it, without its ids. */
    private data class Behaviour(
        val systemPrompt: String?,
        val instructions: String?,
        val model: String,
        val provider: String,
        val tools: List<String>,
        val skills: List<String>,
        val executionMode: String,
        val redirectGuideline: String?,
        val loopConfig: String?,
        val maxToolRounds: Int?,
    )

    private fun ResolvedAgentDefinition.behaviour() =
        Behaviour(
            systemPrompt = systemPrompt,
            instructions = instructions,
            model = resolvedModelApiName,
            provider = resolvedProviderName,
            tools = tools.map { it.name }.sorted(),
            skills = skills.map { it.name }.sorted(),
            executionMode = executionMode.name,
            redirectGuideline = redirectGuideline,
            loopConfig = loopConfig?.toString(),
            maxToolRounds = maxToolRounds,
        )

    private suspend fun behaviourOf(id: UUID): Behaviour =
        agentService.resolveDefinition(id, namespace.id, null).behaviour()

    private fun idOf(name: String) = filesystemEntityId(FilesystemEntityKind.AGENT, namespace.id, name)

    private fun stateOf(name: String): String {
        val files = json.readTree(body(get("/api/namespaces/${namespace.id}/config-files")))
        return files.single { it["name"].asText() == name }["state"].asText()
    }

    private fun body(request: RequestBuilder): String =
        mockMvc
            .perform(request)
            .andExpect(status().isOk)
            .andReturn()
            .response.contentAsString

    /** What the form does: read the agent, change what the user changed, send the whole agent back. */
    private fun saveFromForm(
        id: UUID,
        change: (ObjectNode) -> Unit = {},
    ) {
        val agent = json.readTree(body(get("/api/agent-configs/$id"))) as ObjectNode
        change(agent)
        body(
            put("/api/agent-configs/$id")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(agent)),
        )
    }

    private fun discard(id: UUID) = body(post("/api/agent-configs/$id/discard-copy"))

    private fun fileDiff(id: UUID) = json.readTree(body(get("/api/agent-configs/$id/file-diff")))

    init {
        beforeEach {
            namespace =
                namespaceService.create(
                    Namespace(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        externalId = "ns-${UUID.randomUUID()}",
                        name = "round-trip",
                    ),
                )
            val provider =
                aiProviderService.create(
                    AiProvider(
                        namespaceId = namespace.id,
                        name = "anthropic",
                        apiType = AiApiType.Anthropic,
                        apiKey = "sk-ant-roundtrip123456",
                    ),
                )
            aiModelService.create(
                AiModel(
                    aiProviderId = provider.id,
                    namespaceId = namespace.id,
                    apiModelName = "claude-x",
                    alias = "BIG",
                ),
            )
            // Granted to every agent: only an empty list in the agent keeps its tool away.
            integrationConfigService.create(
                IntegrationConfig(
                    namespaceId = namespace.id,
                    name = "QUERY_USER",
                    integrationType = "QUERY_USER",
                    parameters =
                        JsonNodeFactory.instance
                            .objectNode()
                            .set("allowedQuestionTypes", json.valueToTree(listOf("FREE_TEXT"))),
                    autoGrant = true,
                ),
            )
            integrationConfigService.create(
                IntegrationConfig(namespaceId = namespace.id, name = "CASE", integrationType = "CASE"),
            )

            root = Files.createTempDirectory("config-file-round-trip")
            root.resolve("docs").createDirectories().resolve("guide.md").writeText("Always cite the guide.\n")
            val agents = root.resolve("agents").createDirectories()
            agents.resolve("reviewer.yaml").writeText(
                """
                |# Reviews the changes of a case.
                |name: reviewer
                |description: Reviews the changes of a case.
                |modelName: BIG
                |advancedExecution: false
                |instructions: |
                |  Review the changes.
                |
                |  Answer in French.
                |integrations:
                |  QUERY_USER: []
                |  CASE:
                |    - ReadCase
                |  CASE_FILE_EXCHANGE: []
                |  NAMESPACE_FILE_EXCHANGE: []
                |mandatoryDocs:
                |  - ../docs/guide.md
                |""".trimMargin(),
            )
            agents.resolve("documented.yaml").writeText(
                """
                |name: documented
                |modelName: BIG
                |instructions: Follow the guide.
                |docs:
                |  - ../docs/guide.md
                |""".trimMargin(),
            )
            namespace = namespaceService.update(namespace.copy(configPath = root.toString()))
        }

        "the file sets the values a round trip could lose" {
            val fromFile = behaviourOf(idOf("reviewer"))

            // The opt-out keeps the question tool away, the allowlist keeps one case tool.
            fromFile.tools.filter { it.startsWith("QUERY_USER") } shouldBe emptyList()
            fromFile.tools.filter { it.startsWith("CASE__") } shouldContainExactly listOf("CASE__ReadCase")
            fromFile.instructions!! shouldContain "Review the changes.\n\nAnswer in French."
        }

        "an agent saved from the form without a change runs as its file, and again once discarded" {
            val id = idOf("reviewer")
            val file = root.resolve("agents/reviewer.yaml")
            val onDisk = file.readText()
            val fromFile = behaviourOf(id)

            saveFromForm(id)

            stateOf("reviewer") shouldBe "OVERRIDDEN"
            fileDiff(id)["modified"].asBoolean() shouldBe false
            behaviourOf(id) shouldBe fromFile

            discard(id)

            stateOf("reviewer") shouldBe "FILE"
            behaviourOf(id) shouldBe fromFile
            file.readText() shouldBe onDisk
        }

        "an agent whose description only is changed runs as its file, and again once discarded" {
            val id = idOf("reviewer")
            val file = root.resolve("agents/reviewer.yaml")
            val onDisk = file.readText()
            val fromFile = behaviourOf(id)

            saveFromForm(id) { it.put("description", "Reviews the changes of a case, carefully.") }

            stateOf("reviewer") shouldBe "OVERRIDDEN"
            behaviourOf(id) shouldBe fromFile
            // Write to file would change the description line, and nothing else.
            val diff = fileDiff(id)
            diff["modified"].asBoolean() shouldBe true
            val entry = diff["files"].single()
            val before = entry["fileContent"].asText().lines()
            val after = entry["configContent"].asText().lines()
            after.size shouldBe before.size
            val changed = before.indices.filter { before[it] != after[it] }.map { after[it] }
            changed.single() shouldStartWith "description: "
            // The line is written in the style of AgentOS exports (quoted here, for the comma): only its value counts.
            yaml.readTree(changed.single())["description"].asText() shouldBe "Reviews the changes of a case, carefully."

            discard(id)

            stateOf("reviewer") shouldBe "FILE"
            behaviourOf(id) shouldBe fromFile
            file.readText() shouldBe onDisk
        }

        "a copy runs without the docs of its file, and gets them back once discarded" {
            val id = idOf("documented")
            val fromFile = behaviourOf(id)
            fromFile.instructions!! shouldContain "Always cite the guide."

            saveFromForm(id)

            val copy = behaviourOf(id)
            copy.instructions!! shouldNotContain "Always cite the guide."
            copy.copy(instructions = null) shouldBe fromFile.copy(instructions = null)
            fileDiff(id)["fileOnly"].map { it.asText() } shouldContain "docs"
            fileDiff(id)["fileOnly"].map { it.asText() } shouldNotContain "instructions"

            discard(id)

            behaviourOf(id) shouldBe fromFile
        }
    }
}
