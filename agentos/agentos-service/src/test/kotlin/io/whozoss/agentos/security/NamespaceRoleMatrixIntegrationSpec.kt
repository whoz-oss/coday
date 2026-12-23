package io.whozoss.agentos.security

import com.ninjasquad.springmockk.MockkBean
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.datatest.withData
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigRepository
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.exchange.ExchangePathRunIntegration
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.prompt.Prompt
import io.whozoss.agentos.prompt.PromptService
import io.whozoss.agentos.scheduledPrompt.Planning
import io.whozoss.agentos.scheduledPrompt.Recurrence
import io.whozoss.agentos.scheduledPrompt.ScheduledPrompt
import io.whozoss.agentos.scheduledPrompt.ScheduledPromptService
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.sdk.api.exchange.ExchangeDirectoryEntry
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileContent
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileEntry
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerEndType
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerUnit
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.skill.Skill
import io.whozoss.agentos.skill.SkillService
import io.whozoss.agentos.tool.ToolInvokeService
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

/**
 * The role matrix of WZ-36334: Member, Maintainer, Admin and Super Admin against every row of the ticket's
 * access table, plus the rows that must not change (namespace settings, usage, members and roles, git link,
 * user groups, deploy, integrations, auth settings, AI providers and models).
 *
 * Real permission graph (embedded Neo4j) and real controllers; only [UserService] (who the caller is) and the
 * boundaries that would touch the disk or run a tool are mocked. Each cell of each row gets a fresh namespace,
 * fresh users and fresh fixtures, so a DELETE cannot starve the next role.
 *
 * Statuses: a gate refused with 403, or with 404 where the endpoint is declared `@HideOnAccessDenied`.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class NamespaceRoleMatrixIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var permissionService: PermissionService

    @Autowired lateinit var namespaceService: NamespaceService

    @Autowired lateinit var userRepository: UserRepository

    @Autowired lateinit var agentConfigRepository: AgentConfigRepository

    @Autowired lateinit var promptService: PromptService

    @Autowired lateinit var skillService: SkillService

    @Autowired lateinit var scheduledPromptService: ScheduledPromptService

    @Autowired lateinit var aiProviderService: AiProviderService

    @Autowired lateinit var aiModelService: AiModelService

    @Autowired lateinit var integrationConfigService: IntegrationConfigService

    @Autowired lateinit var caseRepository: CaseRepository

    @Autowired lateinit var exchangePathRunIntegration: ExchangePathRunIntegration

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var exchangeStorageService: ExchangeStorageService

    @MockkBean lateinit var toolInvokeService: ToolInvokeService

    private val mapper = jacksonObjectMapper()

    /** The four roles of the matrix, in column order. */
    private enum class Role(
        val relation: PermissionRelation?,
        val superAdmin: Boolean = false,
    ) {
        MEMBER(PermissionRelation.MEMBER),
        MAINTAINER(PermissionRelation.MAINTAINER),
        ADMIN(PermissionRelation.ADMIN),
        SUPER_ADMIN(null, superAdmin = true),
    }

    /** One namespace, one user holding [role] on it, and the entities a row may need, created on demand. */
    private inner class Cell(
        val role: Role,
    ) {
        val namespace: Namespace =
            namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "ns-${UUID.randomUUID()}", name = "ns"),
            )
        val caller: User = newUser(isAdmin = role.superAdmin)
        val nsId: UUID get() = namespace.id

        init {
            role.relation?.let { permissionService.grantPermission(caller.id.toString(), EntityType.NAMESPACE, nsId.toString(), it) }
            actAs(caller)
        }

        val agent: AgentConfig by lazy {
            agentConfigRepository.save(AgentConfig(metadata = EntityMetadata(), namespaceId = nsId, name = "agent-${UUID.randomUUID()}", enabled = true))
        }
        val prompt: Prompt by lazy {
            promptService.create(Prompt(metadata = EntityMetadata(), namespaceId = nsId, name = "p-${UUID.randomUUID()}", content = listOf("Hello")))
        }
        val skill: Skill by lazy {
            skillService.create(Skill(metadata = EntityMetadata(), namespaceId = nsId, name = "s-${UUID.randomUUID()}", description = "d", body = "b"))
        }
        val scheduledPrompt: ScheduledPrompt by lazy {
            scheduledPromptService
                .createWithPrompt(
                    ScheduledPrompt(
                        metadata = EntityMetadata(),
                        namespaceId = nsId,
                        agentConfigId = agent.id,
                        promptTemplateId = UUID.randomUUID(),
                        name = "sp-${UUID.randomUUID()}",
                        recurrence = Recurrence(unit = SchedulerUnit.WEEK, timeUtc = LocalTime.of(8, 0)),
                        planning = Planning(startDate = LocalDate.now(), endType = SchedulerEndType.NEVER),
                        enabled = true,
                        nextRunAt = Instant.EPOCH,
                    ),
                    "Run the report",
                ).first
        }
        /** The owner of the foreign personal rows: a namespace Member who is never the caller. */
        val otherUser: User by lazy {
            newUser().also { permissionService.grantPermission(it.id.toString(), EntityType.NAMESPACE, nsId.toString(), PermissionRelation.MEMBER) }
        }
        val foreignPrompt: Prompt by lazy { personalPrompt(this, otherUser.id) }
        val ownPrompt: Prompt by lazy { personalPrompt(this, caller.id) }
        val foreignScheduledPrompt: ScheduledPrompt by lazy { personalScheduledPrompt(this, otherUser.id) }
        val ownScheduledPrompt: ScheduledPrompt by lazy { personalScheduledPrompt(this, caller.id) }
        /** An agent whose model resolves, as generating a loop config resolves the agent's definition first. */
        val modelledAgent: AgentConfig by lazy {
            aiModelService.create(AiModel(aiProviderId = aiProvider.id, namespaceId = nsId, apiModelName = "m-${UUID.randomUUID()}", alias = "BIG"))
            agentConfigRepository.save(AgentConfig(metadata = EntityMetadata(), namespaceId = nsId, name = "agent-${UUID.randomUUID()}", modelName = "BIG", enabled = true))
        }
        val integration: IntegrationConfig by lazy {
            integrationConfigService.create(
                IntegrationConfig(namespaceId = nsId, name = "repo-${UUID.randomUUID()}", integrationType = "FILE_ACCESS"),
            )
        }

        /**
         * Points the namespace at a folder holding one file per copy (agent, prompt, skill, integration), so that each
         * copy overrides a file: the config-file endpoints answer 404 for a copy that masks nothing, whatever the role.
         * The copies are created first, with the files not yet visible, which would refuse them as duplicates.
         */
        fun overridingFiles() {
            configFilesRoot
        }

        private val configFilesRoot by lazy {
            val root = Files.createTempDirectory("role-matrix-config")
            root.resolve("agents").createDirectories().resolve("${agent.name}.yaml").writeText("name: ${agent.name}\nmodelName: BIG\n")
            root.resolve("prompts").createDirectories().resolve("${prompt.name}.yaml").writeText("name: ${prompt.name}\ncontent:\n  - from the file\n")
            root.resolve("skills/${skill.name}").createDirectories().resolve("SKILL.md").writeText("---\nname: ${skill.name}\ndescription: file\n---\n\nfrom the file\n")
            root
                .resolve("integrations")
                .createDirectories()
                .resolve("${integration.name}.yaml")
                .writeText("name: ${integration.name}\nintegrationType: FILE_ACCESS\n")
            namespaceService.update(namespace.copy(configPath = root.toString()))
            root
        }
        val aiProvider: AiProvider by lazy {
            aiProviderService.create(
                AiProvider(metadata = EntityMetadata(), namespaceId = nsId, name = "prov-${UUID.randomUUID()}", apiType = AiApiType.Anthropic, apiKey = "k"),
            )
        }
    }

    private val users = mutableMapOf<UUID, User>()

    private fun newUser(isAdmin: Boolean = false): User {
        val id = UUID.randomUUID()
        val user =
            userRepository.save(
                User(metadata = EntityMetadata(id = id), externalId = "u-$id@example.com", email = "u-$id@example.com", isAdmin = isAdmin),
            )
        users[user.id] = user
        every { userService.findById(user.id) } returns user
        every { userService.getById(user.id) } returns user
        every { userService.findByExternalId(user.externalId) } returns user
        // Members listings resolve their users through this one call.
        every { userService.findByIds(any()) } answers { firstArg<Collection<UUID>>().mapNotNull { users[it] } }
        return user
    }

    private fun actAs(user: User) {
        every { userService.getCurrentUser() } returns user
    }

    private fun personalPrompt(
        cell: Cell,
        owner: UUID,
    ): Prompt = promptService.create(Prompt(metadata = EntityMetadata(), namespaceId = cell.nsId, userId = owner, name = "pp-${UUID.randomUUID()}", content = listOf("Mine")))

    private fun personalScheduledPrompt(
        cell: Cell,
        owner: UUID,
    ): ScheduledPrompt =
        scheduledPromptService
            .createWithPrompt(
                ScheduledPrompt(
                    metadata = EntityMetadata(),
                    namespaceId = cell.nsId,
                    userId = owner,
                    agentConfigId = cell.agent.id,
                    promptTemplateId = UUID.randomUUID(),
                    name = "psp-${UUID.randomUUID()}",
                    recurrence = Recurrence(unit = SchedulerUnit.WEEK, timeUtc = LocalTime.of(8, 0)),
                    planning = Planning(startDate = LocalDate.now(), endType = SchedulerEndType.NEVER),
                    enabled = true,
                    nextRunAt = Instant.EPOCH,
                ),
                "Run my report",
            ).first

    private val json = MediaType.APPLICATION_JSON

    private fun agentJson(
        cell: Cell,
        name: String = "agent-${UUID.randomUUID()}",
    ) = """{"namespaceId":"${cell.nsId}","name":"$name","modelName":"BIG"}"""

    private fun scheduledJson(cell: Cell) =
        """
        {"namespaceId":"${cell.nsId}","agentConfigId":"${cell.agent.id}","promptContent":"Hello","name":"sp-${UUID.randomUUID()}",
         "recurrence":{"unit":"WEEK","days":[],"timeUtc":"08:00"},"planning":{"startDate":"${LocalDate.now()}","endType":"NEVER"},"enabled":true}
        """.trimIndent()

    /** One row: the request a cell sends and the status each role must get, in the order Member, Maintainer, Admin, Super Admin. */
    private class Row(
        val name: String,
        val expected: List<Int>,
        val request: Cell.() -> AbstractMockHttpServletRequestBuilder<*>,
    )

    private fun maintainRow(
        name: String,
        allowed: Int,
        denied: Int,
        request: Cell.() -> AbstractMockHttpServletRequestBuilder<*>,
    ) = Row(name, listOf(denied, allowed, allowed, allowed), request)

    private fun adminRow(
        name: String,
        allowed: Int,
        denied: Int = 403,
        request: Cell.() -> AbstractMockHttpServletRequestBuilder<*>,
    ) = Row(name, listOf(denied, denied, allowed, allowed), request)

    private val rows: List<Row> =
        listOf(
            maintainRow("agent: create", allowed = 201, denied = 403) { post("/api/agent-configs").contentType(json).content(agentJson(this)) },
            maintainRow("agent: update", allowed = 200, denied = 403) { put("/api/agent-configs/${agent.id}").contentType(json).content(agentJson(this)) },
            maintainRow("agent: delete", allowed = 204, denied = 403) { delete("/api/agent-configs/${agent.id}") },
            maintainRow("agent: publish (enable)", allowed = 200, denied = 403) { post("/api/agent-configs/${agent.id}/enable") },
            maintainRow("agent: unpublish (disable)", allowed = 200, denied = 403) { post("/api/agent-configs/${agent.id}/disable") },
            maintainRow("agent: export", allowed = 200, denied = 404) { get("/api/agent-configs/${agent.id}/export") },
            maintainRow("prompt: create", allowed = 201, denied = 403) {
                post("/api/prompts").contentType(json).content("""{"namespaceId":"$nsId","name":"p-${UUID.randomUUID()}","content":["Hi"]}""")
            },
            maintainRow("prompt: update", allowed = 200, denied = 404) {
                put("/api/prompts/${prompt.id}").contentType(json).content("""{"namespaceId":"$nsId","name":"${prompt.name}","content":["Edited"]}""")
            },
            maintainRow("prompt: delete", allowed = 204, denied = 404) { delete("/api/prompts/${prompt.id}") },
            maintainRow("prompt: export", allowed = 200, denied = 404) { get("/api/prompts/${prompt.id}/export") },
            maintainRow("scheduled prompt: create", allowed = 201, denied = 403) { post("/api/scheduled-prompts").contentType(json).content(scheduledJson(this)) },
            maintainRow("scheduled prompt: update", allowed = 200, denied = 404) {
                put("/api/scheduled-prompts/${scheduledPrompt.id}").contentType(json).content(scheduledJson(this))
            },
            maintainRow("scheduled prompt: delete", allowed = 204, denied = 404) { delete("/api/scheduled-prompts/${scheduledPrompt.id}") },
            maintainRow("scheduled prompt: enable", allowed = 200, denied = 404) { patch("/api/scheduled-prompts/${scheduledPrompt.id}/enable") },
            maintainRow("scheduled prompt: disable", allowed = 200, denied = 404) { patch("/api/scheduled-prompts/${scheduledPrompt.id}/disable") },
            // The scheduler is off in the test profile: past the gate, run-now answers 409 "scheduler disabled".
            maintainRow("scheduled prompt: run now", allowed = 409, denied = 404) { post("/api/scheduled-prompts/${scheduledPrompt.id}/run") },
            maintainRow("skill: create", allowed = 201, denied = 403) {
                post("/api/skills").contentType(json).content("""{"namespaceId":"$nsId","name":"s-${UUID.randomUUID()}","description":"d","body":"b"}""")
            },
            maintainRow("skill: update", allowed = 200, denied = 404) {
                put("/api/skills/${skill.id}").contentType(json).content("""{"namespaceId":"$nsId","name":"${skill.name}","description":"d2","body":"b2"}""")
            },
            maintainRow("skill: delete", allowed = 204, denied = 404) { delete("/api/skills/${skill.id}") },
            maintainRow("tool console: list", allowed = 200, denied = 403) { get("/api/tools").param("namespaceId", nsId.toString()) },
            maintainRow("exchange: upload", allowed = 200, denied = 403) {
                multipart("/api/namespaces/$nsId/files").file(MockMultipartFile("file", "doc.md", "text/markdown", "data".toByteArray()))
            },
            maintainRow("exchange: save content", allowed = 200, denied = 403) {
                put("/api/namespaces/$nsId/files/content").contentType(json).content("""{"path":"doc.md","content":"edited"}""")
            },
            maintainRow("exchange: delete file", allowed = 200, denied = 403) { delete("/api/namespaces/$nsId/files").param("path", "doc.md") },
            maintainRow("exchange: create folder", allowed = 200, denied = 403) {
                post("/api/namespaces/$nsId/folders").contentType(json).content("""{"path":"docs"}""")
            },
            maintainRow("exchange: move", allowed = 200, denied = 403) {
                post("/api/namespaces/$nsId/files/move").contentType(json).content("""{"from":"a.md","to":"b.md"}""")
            },
            maintainRow("exchange: delete folder", allowed = 200, denied = 403) { delete("/api/namespaces/$nsId/folders").param("path", "docs") },
            // Config files: a copy that masks a file, written back or discarded.
            maintainRow("agent: config file diff", allowed = 200, denied = 404) { overridingFiles(); get("/api/agent-configs/${agent.id}/file-diff") },
            maintainRow("agent: config file download", allowed = 200, denied = 404) { overridingFiles(); get("/api/agent-configs/${agent.id}/file") },
            // A stale hash is refused (409) after the gate and before anything is written.
            adminRow("agent: config file write to file", allowed = 409, denied = 404) {
                overridingFiles()
                post("/api/agent-configs/${agent.id}/write-to-file").contentType(json).content("""{"expectedHash":"stale"}""")
            },
            maintainRow("agent: config file discard copy", allowed = 200, denied = 404) { overridingFiles(); post("/api/agent-configs/${agent.id}/discard-copy") },
            maintainRow("prompt: config file diff", allowed = 200, denied = 404) { overridingFiles(); get("/api/prompts/${prompt.id}/file-diff") },
            maintainRow("prompt: config file download", allowed = 200, denied = 404) { overridingFiles(); get("/api/prompts/${prompt.id}/file") },
            adminRow("prompt: config file write to file", allowed = 409, denied = 404) {
                overridingFiles()
                post("/api/prompts/${prompt.id}/write-to-file").contentType(json).content("""{"expectedHash":"stale"}""")
            },
            maintainRow("prompt: config file discard copy", allowed = 200, denied = 404) { overridingFiles(); post("/api/prompts/${prompt.id}/discard-copy") },
            maintainRow("skill: config file diff", allowed = 200, denied = 404) { overridingFiles(); get("/api/skills/${skill.id}/file-diff") },
            maintainRow("skill: config file download", allowed = 200, denied = 404) { overridingFiles(); get("/api/skills/${skill.id}/file") },
            adminRow("skill: config file write to file", allowed = 409, denied = 404) {
                overridingFiles()
                post("/api/skills/${skill.id}/write-to-file").contentType(json).content("""{"expectedHash":"stale"}""")
            },
            maintainRow("skill: config file discard copy", allowed = 200, denied = 404) { overridingFiles(); post("/api/skills/${skill.id}/discard-copy") },
            // A search tool that does not exist is answered without any LLM call, once the gate is passed.
            // `suspend`: the refusal surfaces in the async dispatch, where @HideOnAccessDenied is not seen (403, not 404).
            maintainRow("agent: loop-config generate", allowed = 200, denied = 403) {
                post("/api/agent-configs/${modelledAgent.id}/loop-config/generate")
                    .param("namespaceId", nsId.toString())
                    .contentType(json)
                    .content("""{"description":"open tickets","searchToolName":"NOPE__nothing"}""")
            },
            adminRow("deploy an agent", allowed = 204) {
                post("/api/namespaces/$nsId/deploy-agents").contentType(json).content("""{"agentIds":["${agent.id}"]}""")
            },
            adminRow("undeploy an agent", allowed = 204) {
                post("/api/namespaces/$nsId/undeploy-agents").contentType(json).content("""{"agentIds":["${agent.id}"]}""")
            },
            adminRow("integration: create", allowed = 201) {
                post("/api/integration-configs").contentType(json)
                    .content("""{"namespaceId":"$nsId","name":"JIRA_${UUID.randomUUID()}","integrationType":"JIRA"}""")
            },
            adminRow("integration: config file diff", allowed = 200, denied = 404) { overridingFiles(); get("/api/integration-configs/${integration.id}/file-diff") },
            adminRow("integration: config file download", allowed = 200, denied = 404) { overridingFiles(); get("/api/integration-configs/${integration.id}/file") },
            adminRow("integration: config file write to file", allowed = 409, denied = 404) {
                overridingFiles()
                post("/api/integration-configs/${integration.id}/write-to-file").contentType(json).content("""{"expectedHash":"stale"}""")
            },
            adminRow("integration: config file discard copy", allowed = 200, denied = 404) { overridingFiles(); post("/api/integration-configs/${integration.id}/discard-copy") },
            adminRow("auth setting: create", allowed = 201) {
                post("/api/auth-settings").contentType(json)
                    .content("""{"authType":"API_KEY","namespaceId":"$nsId","name":"KEY_${UUID.randomUUID()}","apiKey":"sk"}""")
            },
            adminRow("AI provider: create", allowed = 201) {
                post("/api/ai-providers").contentType(json)
                    .content("""{"namespaceId":"$nsId","name":"prov-${UUID.randomUUID()}","apiType":"Anthropic"}""")
            },
            adminRow("AI provider: update", allowed = 200, denied = 404) {
                put("/api/ai-providers/${aiProvider.id}").contentType(json)
                    .content("""{"namespaceId":"$nsId","name":"${aiProvider.name}","apiType":"Anthropic","description":"x"}""")
            },
            adminRow("AI model: create", allowed = 201) {
                post("/api/ai-models").contentType(json).content("""{"aiProviderId":"${aiProvider.id}","apiModelName":"m-${UUID.randomUUID()}"}""")
            },
            adminRow("git link: remove", allowed = 404) { delete("/api/namespaces/$nsId/git") },
            adminRow("user group: create", allowed = 201) {
                post("/api/user-groups").contentType(json).content("""{"namespaceId":"$nsId","name":"g-${UUID.randomUUID()}"}""")
            },
            adminRow("namespace settings: update", allowed = 200) {
                put("/api/namespaces/$nsId").contentType(json).content("""{"name":"renamed"}""")
            },
            adminRow("usage and cost: aggregate by agent", allowed = 200) {
                get("/api/usage-records/aggregate/by-agent")
                    .param("namespaceId", nsId.toString())
                    .param("from", "2026-01-01T00:00:00Z")
                    .param("to", "2026-12-31T00:00:00Z")
            },
            adminRow("members and roles: PATCH members", allowed = 200) {
                patch("/api/namespaces/$nsId/members").contentType(json).content("[]")
            },
            adminRow("members and roles: grant admin (per-role endpoint)", allowed = 200) {
                put("/api/namespaces/$nsId/admins/${newUser().id}")
            },
            adminRow("members and roles: grant member (per-role endpoint)", allowed = 200) {
                put("/api/namespaces/$nsId/members/${newUser().id}")
            },
        )

    /**
     * The same operations on a personal user x namespace row, as (foreign row, own row) pairs. Through the
     * namespace edge only an Admin reaches another user's row (404 for Member and Maintainer, whatever the
     * action); the owner keeps full access whatever their role.
     */
    private val personalRows: List<Pair<Row, Row>> =
        listOf<Triple<String, Int, (Cell, Prompt) -> AbstractMockHttpServletRequestBuilder<*>>>(
            Triple("prompt: GET", 200) { _, p -> get("/api/prompts/${p.id}") },
            Triple("prompt: update", 200) { c, p ->
                put("/api/prompts/${p.id}").contentType(json).content("""{"namespaceId":"${c.nsId}","name":"${p.name}","content":["Edited"]}""")
            },
            Triple("prompt: delete", 204) { _, p -> delete("/api/prompts/${p.id}") },
            Triple("prompt: export", 200) { _, p -> get("/api/prompts/${p.id}/export") },
        ).map { (name, allowed, build) ->
            Row("foreign personal $name", listOf(404, 404, allowed, allowed)) { build(this, foreignPrompt) } to
                Row("own personal $name", listOf(allowed, allowed, allowed, allowed)) { build(this, ownPrompt) }
        } +
            listOf<Triple<String, Int, (Cell, ScheduledPrompt) -> AbstractMockHttpServletRequestBuilder<*>>>(
                Triple("scheduled prompt: GET", 200) { _, p -> get("/api/scheduled-prompts/${p.id}") },
                Triple("scheduled prompt: update", 200) { c, p -> put("/api/scheduled-prompts/${p.id}").contentType(json).content(scheduledJson(c)) },
                Triple("scheduled prompt: delete", 204) { _, p -> delete("/api/scheduled-prompts/${p.id}") },
                Triple("scheduled prompt: enable", 200) { _, p -> patch("/api/scheduled-prompts/${p.id}/enable") },
                Triple("scheduled prompt: disable", 200) { _, p -> patch("/api/scheduled-prompts/${p.id}/disable") },
                Triple("scheduled prompt: run now", 409) { _, p -> post("/api/scheduled-prompts/${p.id}/run") },
            ).map { (name, allowed, build) ->
                Row("foreign personal $name", listOf(404, 404, allowed, allowed)) { build(this, foreignScheduledPrompt) } to
                    Row("own personal $name", listOf(allowed, allowed, allowed, allowed)) { build(this, ownScheduledPrompt) }
            }

    private fun perform(request: AbstractMockHttpServletRequestBuilder<*>): Int {
        val result = mockMvc.perform(request).andReturn()
        return if (result.request.isAsyncStarted) mockMvc.perform(asyncDispatch(result)).andReturn().response.status else result.response.status
    }

    private fun stubBoundaries() {
        every { exchangeStorageService.isUploadAllowed(any()) } returns true
        every { exchangeStorageService.writeNewIn(any(), any(), any(), any(), any()) } returns
            ExchangeFileEntry(
                path = "doc.md",
                filename = "doc.md",
                size = 4L,
                lastModified = Instant.parse("2026-01-01T00:00:00Z"),
                mimeType = "text/plain",
                scope = ExchangeScope.NAMESPACE,
                etag = "e",
            )
        every { exchangeStorageService.writeContent(any(), any(), any(), any()) } returns
            ExchangeFileContent(content = "edited", etag = "f", mimeType = "text/plain", size = 6L)
        every { exchangeStorageService.createDirectory(any(), any()) } returns ExchangeDirectoryEntry(path = "docs", name = "docs", directory = true)
        every { exchangeStorageService.move(any(), any(), any()) } returns ExchangeDirectoryEntry(path = "b.md", name = "b.md", directory = false)
        every { exchangeStorageService.deleteDirectory(any(), any()) } returns 1
        every { exchangeStorageService.listManifest(any(), any()) } returns emptyList()
        every { toolInvokeService.listTools(any(), any()) } returns emptyList()
        coEvery { toolInvokeService.invoke(any(), any(), any(), any()) } returns ToolExecutionResult.success("done")
    }

    init {
        beforeEach { stubBoundaries() }

        withData(
            nameFn = { (row, role) -> "role matrix: ${row.name} as $role" },
            (rows + personalRows.flatMap { it.toList() }).flatMap { row -> Role.entries.map { row to it } },
        ) { (row, role) ->
            // The beforeEach stubs were not in place for data-driven cells (the upload and tool-list rows failed on them).
            stubBoundaries()
            perform(Cell(role).run(row.request)) shouldBe row.expected[role.ordinal]
        }

        "POST by-ids returns own and shared rows to a Member or Maintainer, drops another user's personal row, Admins get all" {
            Role.entries.forEach { role ->
                val cell = Cell(role)
                val reachesAll = role == Role.ADMIN || role == Role.SUPER_ADMIN
                val prompts = listOf(cell.ownPrompt.id, cell.foreignPrompt.id, cell.prompt.id)
                val scheduled = listOf(cell.ownScheduledPrompt.id, cell.foreignScheduledPrompt.id, cell.scheduledPrompt.id)

                fun returned(
                    path: String,
                    ids: List<UUID>,
                ): Set<String> {
                    val body = ids.joinToString(",") { "\"$it\"" }
                    val response = mockMvc.perform(post(path).contentType(json).content("{\"ids\":[$body]}")).andReturn().response
                    response.status shouldBe 200
                    return mapper.readTree(response.contentAsString).values().map { it["id"].asText() }.toSet()
                }

                fun expected(ids: List<UUID>) = (if (reachesAll) ids else listOf(ids[0], ids[2])).map { it.toString() }.toSet()
                withClue("prompts by-ids as $role") { returned("/api/prompts/by-ids", prompts) shouldBe expected(prompts) }
                withClue("scheduled prompts by-ids as $role") { returned("/api/scheduled-prompts/by-ids", scheduled) shouldBe expected(scheduled) }
            }
        }

        "role matrix: tool console invoke" {
            Role.entries.forEachIndexed { index, role ->
                val cell = Cell(role)
                val expected = listOf(403, 200, 200, 200)[index]
                withClue("tool invoke as $role") {
                    perform(
                        post("/api/tools/invoke").contentType(json).content("""{"namespaceId":"${cell.nsId}","toolName":"SOME__tool"}"""),
                    ) shouldBe expected
                }
            }
        }

        "tool console: a Maintainer keeps the own-user-id clause, only a super-admin may name another user" {
            val other = newUser()
            listOf(Role.MAINTAINER to 403, Role.ADMIN to 403, Role.SUPER_ADMIN to 200).forEach { (role, expected) ->
                val cell = Cell(role)
                withClue("name another user as $role") {
                    perform(get("/api/tools").param("namespaceId", cell.nsId.toString()).param("userId", other.id.toString())) shouldBe expected
                }
                withClue("name self as $role") {
                    perform(get("/api/tools").param("namespaceId", cell.nsId.toString()).param("userId", cell.caller.id.toString())) shouldBe 200
                }
            }
        }

        // ---------------------------------------------------------------------
        // A Maintainer configures but cannot deploy
        // ---------------------------------------------------------------------

        "a Maintainer can create and edit an agent and a scheduled prompt but cannot deploy, and create/update add no deployment edge" {
            val cell = Cell(Role.MAINTAINER)

            val created = mockMvc.perform(post("/api/agent-configs").contentType(json).content(agentJson(cell))).andReturn().response
            created.status shouldBe 201
            val agentId = UUID.fromString(mapper.readTree(created.contentAsString)["id"].asText())
            // A deployment field is not part of the DTO: smuggling one in changes nothing.
            perform(
                put("/api/agent-configs/$agentId").contentType(json)
                    .content("""{"namespaceId":"${cell.nsId}","name":"renamed","modelName":"BIG","deployedTo":["${cell.nsId}"],"deployed":true}"""),
            ) shouldBe 200
            perform(put("/api/scheduled-prompts/${cell.scheduledPrompt.id}").contentType(json).content(scheduledJson(cell))) shouldBe 200

            namespaceService.findDeployedAgentIds(cell.nsId).shouldBeEmpty()
            perform(post("/api/namespaces/${cell.nsId}/deploy-agents").contentType(json).content("""{"agentIds":["$agentId"]}""")) shouldBe 403
            namespaceService.findDeployedAgentIds(cell.nsId).shouldBeEmpty()
        }

        // ---------------------------------------------------------------------
        // Exchange manifest capability, per scope
        // ---------------------------------------------------------------------

        "exchange manifest: READ_WRITE on the namespace scope for Maintainer, Admin and Super Admin, READ for a Member" {
            Role.entries.forEachIndexed { index, role ->
                val cell = Cell(role)
                val body = mockMvc.perform(get("/api/namespaces/${cell.nsId}/files/manifest")).andReturn().response
                withClue("manifest as $role") {
                    body.status shouldBe 200
                    mapper.readTree(body.contentAsString)["capability"].asText() shouldBe listOf("READ", "READ_WRITE", "READ_WRITE", "READ_WRITE")[index]
                }
            }
        }

        "exchange manifest: the case scope keeps Case WRITE, a namespace Maintainer is not a writer of someone else's case" {
            val cell = Cell(Role.MAINTAINER)
            val owner = newUser()
            val case = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = cell.nsId))
            permissionService.grantPermission(owner.id.toString(), EntityType.NAMESPACE, cell.nsId.toString(), PermissionRelation.MEMBER)
            permissionService.grantPermission(owner.id.toString(), EntityType.CASE, case.id.toString(), PermissionRelation.ADMIN)

            perform(get("/api/cases/${case.id}/files/manifest")) shouldBe 404
            perform(multipart("/api/cases/${case.id}/files").file(MockMultipartFile("file", "a.md", "text/markdown", "x".toByteArray()))) shouldBe 403
        }

        // ---------------------------------------------------------------------
        // {{NAMESPACE_EXCHANGE}} token: Namespace WRITE, a Maintainer gets none
        // ---------------------------------------------------------------------

        "the namespace exchange token is resolved for an Admin and a Super Admin, never for a Maintainer or a Member" {
            val shared = Files.createTempDirectory("ns-exchange-token")
            every { exchangeStorageService.namespaceRoot(any()) } returns shared
            Role.entries.forEachIndexed { index, role ->
                val cell = Cell(role)
                val config =
                    IntegrationConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = cell.nsId,
                        name = "shell",
                        integrationType = "BASH",
                        parameters = mapper.readTree("""{"workingDirectory":"{{NAMESPACE_EXCHANGE}}"}"""),
                    )

                val result =
                    exchangePathRunIntegration.customize(listOf(config), AgentExecutionContext(namespaceId = cell.nsId, userId = cell.caller.id))

                withClue("token as $role") { result.size shouldBe listOf(0, 0, 1, 1)[index] }
            }
        }

        // ---------------------------------------------------------------------
        // Behaviour of a Maintainer
        // ---------------------------------------------------------------------

        "GET namespaces lists the caller's actual role: MEMBER, MAINTAINER, ADMIN, SUPER-ADMIN" {
            Role.entries.forEachIndexed { index, role ->
                val cell = Cell(role)
                val response = mockMvc.perform(get("/api/namespaces")).andReturn().response
                response.status shouldBe 200
                val listed = mapper.readTree(response.contentAsString).values().first { it["id"].asText() == cell.nsId.toString() }
                withClue("listed role of $role") { listed["role"].asText() shouldBe listOf("MEMBER", "MAINTAINER", "ADMIN", "SUPER-ADMIN")[index] }
            }
        }

        "a Maintainer appears in the members list with role MAINTAINER" {
            val cell = Cell(Role.ADMIN)
            val maintainer = newUser()
            permissionService.grantPermission(maintainer.id.toString(), EntityType.NAMESPACE, cell.nsId.toString(), PermissionRelation.MAINTAINER)

            val body = mockMvc.perform(get("/api/namespaces/${cell.nsId}/members")).andReturn().response
            body.status shouldBe 200
            mapper.readTree(body.contentAsString).values().associate { it["id"].asText() to it["role"].asText() } shouldBe
                mapOf(cell.caller.id.toString() to "ADMIN", maintainer.id.toString() to "MAINTAINER")
        }

        "a Maintainer sees only their own cases in the case list" {
            val cell = Cell(Role.MAINTAINER)
            val other = newUser()
            permissionService.grantPermission(other.id.toString(), EntityType.NAMESPACE, cell.nsId.toString(), PermissionRelation.MEMBER)
            val mine = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = cell.nsId))
            val theirs = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = cell.nsId))
            permissionService.grantPermission(cell.caller.id.toString(), EntityType.CASE, mine.id.toString(), PermissionRelation.ADMIN)
            permissionService.grantPermission(other.id.toString(), EntityType.CASE, theirs.id.toString(), PermissionRelation.ADMIN)

            val body = mockMvc.perform(get("/api/cases/by-parentId/${cell.nsId}")).andReturn().response
            body.status shouldBe 200
            mapper.readTree(body.contentAsString).values().map { it["id"].asText() } shouldContainExactly listOf(mine.id.toString())
            perform(get("/api/cases/${theirs.id}")) shouldBe 404
        }

        // ---------------------------------------------------------------------
        // Membership PATCH, per-role endpoints and sync over HTTP
        // ---------------------------------------------------------------------

        "a Maintainer cannot change any role, their own included, nor grant MAINTAINER or ADMIN" {
            val cell = Cell(Role.MAINTAINER)
            val target = newUser()
            permissionService.grantPermission(target.id.toString(), EntityType.NAMESPACE, cell.nsId.toString(), PermissionRelation.MEMBER)

            listOf(cell.caller.id to "ADMIN", cell.caller.id to null, target.id to "MAINTAINER", target.id to "ADMIN", target.id to null).forEach { (id, role) ->
                val body = """[{"userId":"$id","role":${role?.let { "\"$it\"" }}}]"""
                withClue("Maintainer PATCH $body") { perform(patch("/api/namespaces/${cell.nsId}/members").contentType(json).content(body)) shouldBe 403 }
            }
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, cell.nsId.toString(), listOf(cell.caller.id.toString(), target.id.toString())) shouldBe
                mapOf(cell.caller.id.toString() to PermissionRelation.MAINTAINER, target.id.toString() to PermissionRelation.MEMBER)
        }

        "an Admin of namespace A cannot change roles in namespace B" {
            val a = Cell(Role.ADMIN)
            val b = Cell(Role.MEMBER)
            actAs(a.caller)
            val victim = newUser()
            permissionService.grantPermission(victim.id.toString(), EntityType.NAMESPACE, b.nsId.toString(), PermissionRelation.MEMBER)

            perform(
                patch("/api/namespaces/${b.nsId}/members").contentType(json).content("""[{"userId":"${victim.id}","role":"MAINTAINER"}]"""),
            ) shouldBe 403
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, b.nsId.toString(), listOf(victim.id.toString())) shouldBe
                mapOf(victim.id.toString() to PermissionRelation.MEMBER)
        }

        "an Admin assigns and removes a Maintainer through PATCH, and DELETE members/{id} leaves a Maintainer in place" {
            val cell = Cell(Role.ADMIN)
            val target = newUser()
            permissionService.grantPermission(target.id.toString(), EntityType.NAMESPACE, cell.nsId.toString(), PermissionRelation.MEMBER)
            fun relation() = permissionService.listRelationsForUsers(EntityType.NAMESPACE, cell.nsId.toString(), listOf(target.id.toString()))[target.id.toString()]

            perform(patch("/api/namespaces/${cell.nsId}/members").contentType(json).content("""[{"userId":"${target.id}","role":"MAINTAINER"}]""")) shouldBe 200
            relation() shouldBe PermissionRelation.MAINTAINER

            perform(delete("/api/namespaces/${cell.nsId}/members/${target.id}")) shouldBe 204
            relation() shouldBe PermissionRelation.MAINTAINER

            perform(put("/api/namespaces/${cell.nsId}/members/${target.id}")) shouldBe 200
            relation() shouldBe PermissionRelation.MEMBER

            perform(patch("/api/namespaces/${cell.nsId}/members").contentType(json).content("""[{"userId":"${target.id}","role":null}]""")) shouldBe 200
            relation() shouldBe null
        }

        "an unknown role on PATCH members is refused before any write" {
            val cell = Cell(Role.ADMIN)
            val target = newUser()
            permissionService.grantPermission(target.id.toString(), EntityType.NAMESPACE, cell.nsId.toString(), PermissionRelation.MEMBER)

            val status = perform(patch("/api/namespaces/${cell.nsId}/members").contentType(json).content("""[{"userId":"${target.id}","role":"OWNER"}]"""))

            // Bean Validation runs on this body (the @Valid of MembershipApi): 400 before the service is reached.
            // The service's own 422 for an unknown role is covered by NamespacePermissionServiceImplSpec.
            status shouldBe 400
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, cell.nsId.toString(), listOf(target.id.toString())) shouldBe
                mapOf(target.id.toString() to PermissionRelation.MEMBER)
        }

        "Case PATCH with MAINTAINER is a 422" {
            val cell = Cell(Role.SUPER_ADMIN)
            val case = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = cell.nsId))
            val target = newUser()

            perform(patch("/api/cases/${case.id}/members").contentType(json).content("""[{"userId":"${target.id}","role":"MAINTAINER"}]""")) shouldBe 422
            permissionService.listUsersWithPermission(EntityType.CASE, case.id.toString(), null).shouldBeEmpty()
        }

        "the external sync accepts MAINTAINER (the @Pattern is widened), is super-admin only, and a Maintainer cannot call it" {
            val cell = Cell(Role.SUPER_ADMIN)
            val target = newUser()
            val body = """{"userExternalId":"${target.externalId}","namespaceRoles":[{"namespaceExternalId":"${cell.namespace.externalId}","role":"MAINTAINER"}]}"""

            perform(post("/api/namespaces/update-roles-by-external-id").contentType(json).content(body)) shouldBe 200
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, cell.nsId.toString(), listOf(target.id.toString())) shouldBe
                mapOf(target.id.toString() to PermissionRelation.MAINTAINER)

            Cell(Role.MAINTAINER)
            perform(post("/api/namespaces/update-roles-by-external-id").contentType(json).content(body)) shouldBe 403

            actAs(cell.caller)
            perform(
                post("/api/namespaces/update-roles-by-external-id").contentType(json)
                    .content("""{"userExternalId":"${target.externalId}","namespaceRoles":[{"namespaceExternalId":"${cell.namespace.externalId}","role":"NONE"}]}"""),
            ) shouldBe 400
        }
    }
}
