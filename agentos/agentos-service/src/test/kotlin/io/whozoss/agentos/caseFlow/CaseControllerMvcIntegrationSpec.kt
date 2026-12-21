package io.whozoss.agentos.caseFlow

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.whozoss.agentos.caseEvent.CaseEventBus
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.permissions.PermissionNodeNeo4jRepository
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.project.ProjectService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.security.SuperAdminCallerSpec
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.UserRepository
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

/**
 * MVC-layer test for [CaseController].
 *
 * The "test" profile uses [io.whozoss.agentos.permissions.InMemoryPermissionServiceImpl],
 * a permissive no-op stub: every `hasPermission` returns true. Negative paths
 * (403 without namespace access) are therefore covered in [CaseControllerSpec]
 * at the unit level, not here.
 *
 * This suite focuses on:
 * - Bean Validation (`namespaceId` required)
 * - Successful POST /api/cases returns 201 with correct body shape
 * - The JSON response includes the case metadata
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class CaseControllerMvcIntegrationSpec : SuperAdminCallerSpec() {

    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var namespaceService: NamespaceService
    @Autowired lateinit var userService: UserService
    @Autowired lateinit var caseService: CaseService
    @Autowired lateinit var caseEventBus: CaseEventBus
    @Autowired lateinit var caseEventService: CaseEventService
    @Autowired lateinit var userRepository: UserRepository
    @Autowired lateinit var permissionNodeRepository: PermissionNodeNeo4jRepository
    @Autowired lateinit var aiProviderService: AiProviderService
    @Autowired lateinit var aiModelService: AiModelService
    @Autowired lateinit var projectService: ProjectService

    /** A project of [namespaceId], created through the service: the super-admin caller reads it and contributes. */
    private fun newProject(namespaceId: UUID, name: String): UUID =
        projectService.create(Project(namespaceId = namespaceId, name = name, description = null)).id

    /** POSTs a case, in [projectId] when given, and returns its id. */
    private fun postCase(namespaceId: UUID, title: String, projectId: UUID? = null): UUID {
        val project = projectId?.let { """, "projectId": "$it" """ } ?: ""
        val body = mockMvc.perform(
            post("/api/cases")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{ "namespaceId": "$namespaceId", "title": "$title"$project }"""),
        )
            .andExpect(status().isCreated)
            .andReturn().response.contentAsString
        return UUID.fromString(Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(body)!!.groupValues[1])
    }

    /** A model of [namespaceId] that [alias] resolves to, as the case-level model override needs. */
    private fun createModel(namespaceId: UUID, alias: String) {
        val provider = aiProviderService.create(
            AiProvider(
                metadata = EntityMetadata(id = UUID.randomUUID()),
                namespaceId = namespaceId,
                name = "provider-${UUID.randomUUID()}",
                apiType = AiApiType.Anthropic,
            ),
        )
        aiModelService.create(
            AiModel(
                metadata = EntityMetadata(id = UUID.randomUUID()),
                aiProviderId = provider.id,
                namespaceId = namespaceId,
                apiModelName = "claude-$alias-test",
                alias = alias,
            ),
        )
    }

    init {

        "two MVC readers receive passive messages and unavailable invocation is denied without AI" {
            val ns = namespaceService.create(Namespace(name = "collaborative-two-readers"))
            val case = caseService.create(Case(namespaceId = ns.id, title = "Team smoke"))
            val readers = List(2) {
                mockMvc.perform(get("/api/cases/${case.id}/events")
                    .param("includePreviousEvents", "true"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted())
                    .andReturn()
            }
            try {
                // The readers subscribe to the bus by case id: no runtime exists yet, and none is needed.
                kotlinx.coroutines.withTimeout(5_000) {
                    while (caseEventBus.subscriberCount(case.id).value < 2) kotlinx.coroutines.delay(10)
                }
                listOf("first passive message", "second passive message").forEach { text ->
                    mockMvc.perform(post("/api/cases/${case.id}/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{"content":"$text","mode":"HUMAN"}"""))
                        .andExpect(status().isOk)
                }
                kotlinx.coroutines.withTimeout(5_000) {
                    while (readers.any { !it.response.contentAsString.contains("second passive message") }) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                readers.forEach { reader ->
                    val frames = reader.response.contentAsString
                    frames.contains("event:case-event") shouldBe true
                    frames.contains("first passive message") shouldBe true
                    frames.contains("\"startsAgentTurn\":false") shouldBe true
                    reader.request.isAsyncStarted shouldBe true
                }
                mockMvc.perform(post("/api/cases/${case.id}/messages")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"content":"invoke","mode":"AGENT","agentName":"unavailable-smoke-agent"}"""))
                    .andExpect(status().isBadRequest)
                val stored = caseEventService.findByParent(case.id)
                stored.filterIsInstance<io.whozoss.agentos.sdk.caseEvent.MessageEvent>().size shouldBe 2
                stored.filterIsInstance<io.whozoss.agentos.sdk.caseEvent.MessageEvent>().all { !it.startsAgentTurn } shouldBe true
                stored.filterIsInstance<io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent>().size shouldBe 0
                caseService.getById(case.id).status shouldBe io.whozoss.agentos.sdk.caseFlow.CaseStatus.CREATED
            } finally {
                readers.forEach { it.request.asyncContext?.complete() }
            }
        }

        "HUMAN JSON request persists passive message in embedded Neo4j without AI" {
            val ns = namespaceService.create(Namespace(name = "collaborative-json"))
            val case = caseService.create(Case(namespaceId = ns.id, title = "Team discussion"))
            mockMvc.perform(post("/api/cases/${case.id}/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"content":"@helper does not trigger AI","mode":"HUMAN"}"""))
                .andExpect(status().isOk)
            val events = caseEventService.findByParent(case.id)
            val message = events.filterIsInstance<io.whozoss.agentos.sdk.caseEvent.MessageEvent>().single()
            message.startsAgentTurn shouldBe false
            message.actor.id shouldBe userService.getCurrentUser().id.toString()
            events.filterIsInstance<io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent>().size shouldBe 0
            caseService.getById(case.id).status shouldBe io.whozoss.agentos.sdk.caseFlow.CaseStatus.CREATED
        }

        "a message of comments on passages only is stored with them as its parts, without a text part" {
            val ns = namespaceService.create(Namespace(name = "annotations-json"))
            val case = caseService.create(Case(namespaceId = ns.id, title = "Comments"))
            mockMvc.perform(post("/api/cases/${case.id}/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"content":"1. first\n2. second","mode":"HUMAN"}"""))
                .andExpect(status().isOk)
            val commented = caseEventService.findByParent(case.id).filterIsInstance<MessageEvent>().single()

            mockMvc.perform(post("/api/cases/${case.id}/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """{"content":"","mode":"HUMAN","annotations":[""" +
                        """{"eventId":"${commented.id}","quote":"2. second","comment":"why second?"}]}""",
                ))
                .andExpect(status().isOk)

            caseEventService.findByParent(case.id).filterIsInstance<MessageEvent>().last().content shouldBe
                listOf(MessageContent.Annotation(eventId = commented.id, quote = "2. second", comment = "why second?"))
        }

        "a comment on a message of another case is refused before anything is stored" {
            val ns = namespaceService.create(Namespace(name = "annotations-other-case"))
            val elsewhere = caseService.create(Case(namespaceId = ns.id, title = "Elsewhere"))
            mockMvc.perform(post("/api/cases/${elsewhere.id}/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"content":"secret","mode":"HUMAN"}"""))
                .andExpect(status().isOk)
            val foreign = caseEventService.findByParent(elsewhere.id).filterIsInstance<MessageEvent>().single()
            val case = caseService.create(Case(namespaceId = ns.id, title = "Here"))

            mockMvc.perform(post("/api/cases/${case.id}/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """{"content":"look","mode":"HUMAN","annotations":[""" +
                        """{"eventId":"${foreign.id}","quote":"secret","comment":"?"}]}""",
                ))
                .andExpect(status().isBadRequest)

            caseEventService.findByParent(case.id).size shouldBe 0
        }

        "invalid explicit mode payload is rejected through MVC before message persistence" {
            val ns = namespaceService.create(Namespace(name = "collaborative-invalid"))
            val case = caseService.create(Case(namespaceId = ns.id, title = "Team discussion"))
            listOf(
                """{"content":"hello","mode":"AGENT"}""",
                """{"content":"hello","mode":"HUMAN","agentName":"helper"}""",
                """{"content":"hello","mode":"UNKNOWN"}""",
            ).forEach { body ->
                mockMvc.perform(post("/api/cases/${case.id}/messages").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest)
            }
            caseEventService.findByParent(case.id).size shouldBe 0
        }

        "POST /api/cases with missing namespaceId returns 400" {
            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "title": "no namespace" }""")
            ).andExpect(status().isBadRequest)
        }

        // -------------------------------------------------------------------------
        // Projects (#2121): a case belongs to a namespace, and optionally to one of its projects
        // -------------------------------------------------------------------------

        "POST /api/cases with a projectId creates the case in that project" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-create"))
            val projectId = newProject(ns.id, "Alpha")

            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "title": "in a project", "projectId": "$projectId" }""")
            )
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.projectId").value(projectId.toString()))
                .andExpect(jsonPath("$.namespaceId").value(ns.id.toString()))
        }

        "POST /api/cases without a projectId creates a namespace-level case, with a null projectId" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-none"))

            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "title": "plain" }""")
            )
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.projectId").doesNotExist())
        }

        "POST /api/cases returns 404 for a project that does not exist" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-unknown"))

            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "projectId": "${UUID.randomUUID()}" }""")
            ).andExpect(status().isNotFound)
        }

        "POST /api/cases returns 400 for a project of another namespace" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-ns-a"))
            val other = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-ns-b"))
            val foreignProject = newProject(other.id, "Foreign")

            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "projectId": "$foreignProject" }""")
            ).andExpect(status().isBadRequest)
        }

        "GET /api/cases/by-project lists every case of the project, and none of the namespace level or of another project" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-list"))
            val alpha = newProject(ns.id, "Alpha")
            val beta = newProject(ns.id, "Beta")
            val inAlpha = postCase(ns.id, "in alpha", alpha)
            postCase(ns.id, "in beta", beta)
            postCase(ns.id, "plain")

            val body = mockMvc.perform(get("/api/cases/by-project/$alpha"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(inAlpha.toString()))
                .andExpect(jsonPath("$[0].projectId").value(alpha.toString()))
                .andReturn().response.contentAsString

            body.contains("in beta") shouldBe false
            body.contains("plain") shouldBe false
        }

        "GET /api/cases/by-project lists nothing for a project that does not exist" {
            // The caller is a super-admin here, who passes the Project READ gate; that a caller with no relation gets
            // 404 (@HideOnAccessDenied) is covered by ProjectCasePermissionsSpec and the unit specs of the policy.
            mockMvc.perform(get("/api/cases/by-project/${UUID.randomUUID()}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(0))
        }

        "the namespace-level listings leave out the cases of a project" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-excluded"))
            val project = newProject(ns.id, "Alpha")
            postCase(ns.id, "visible at namespace level")
            postCase(ns.id, "hidden in the project", project)

            for (route in listOf("/api/cases/by-parentId/${ns.id}", "/api/cases/by-parentId/${ns.id}/mine")) {
                val body = mockMvc.perform(get(route)).andExpect(status().isOk).andReturn().response.contentAsString
                body.contains("visible at namespace level") shouldBe true
                body.contains("hidden in the project") shouldBe false
            }
        }

        "a sub-case takes the project of its parent" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-sub"))
            val project = newProject(ns.id, "Alpha")
            val parent = postCase(ns.id, "parent", project)

            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "title": "child", "parentCaseId": "$parent" }""")
            )
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.projectId").value(project.toString()))
        }

        "POST /api/cases/{id}/move puts a root case in a project, with its sub-cases, and back to the namespace level" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-move"))
            val project = newProject(ns.id, "Alpha")
            val root = postCase(ns.id, "root")
            val child = UUID.fromString(
                Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(
                    mockMvc.perform(
                        post("/api/cases")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{ "namespaceId": "${ns.id}", "title": "child", "parentCaseId": "$root" }""")
                    ).andReturn().response.contentAsString,
                )!!.groupValues[1],
            )

            mockMvc.perform(
                post("/api/cases/$root/move").contentType(MediaType.APPLICATION_JSON).content("""{ "targetProjectId": "$project" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.projectId").value(project.toString()))
            mockMvc.perform(get("/api/cases/by-project/$project"))
                .andExpect(jsonPath("$.length()").value(2))
            mockMvc.perform(get("/api/cases/$child")).andExpect(jsonPath("$.projectId").value(project.toString()))

            mockMvc.perform(
                post("/api/cases/$root/move").contentType(MediaType.APPLICATION_JSON).content("""{ "targetProjectId": null }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.projectId").doesNotExist())
            mockMvc.perform(get("/api/cases/by-project/$project")).andExpect(jsonPath("$.length()").value(0))
        }

        "POST /api/cases/{id}/move refuses a sub-case: its root is what moves" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-move-sub"))
            val project = newProject(ns.id, "Alpha")
            val root = postCase(ns.id, "root")
            val childBody = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "title": "child", "parentCaseId": "$root" }""")
            ).andReturn().response.contentAsString
            val child = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(childBody)!!.groupValues[1]

            mockMvc.perform(
                post("/api/cases/$child/move").contentType(MediaType.APPLICATION_JSON).content("""{ "targetProjectId": "$project" }""")
            ).andExpect(status().isBadRequest)
        }

        "POST /api/cases/{id}/move returns 400 for a project of another namespace, and for the place the case is in" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-move-bad"))
            val other = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-move-other"))
            val foreign = newProject(other.id, "Foreign")
            val root = postCase(ns.id, "root")

            mockMvc.perform(
                post("/api/cases/$root/move").contentType(MediaType.APPLICATION_JSON).content("""{ "targetProjectId": "$foreign" }""")
            ).andExpect(status().isBadRequest)
            mockMvc.perform(
                post("/api/cases/$root/move").contentType(MediaType.APPLICATION_JSON).content("""{ "targetProjectId": null }""")
            ).andExpect(status().isBadRequest)
        }

        "POST /api/cases/{id}/move/preview changes nothing and says where the case would go" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "project-case-preview"))
            val project = newProject(ns.id, "Alpha")
            val root = postCase(ns.id, "root")

            mockMvc.perform(
                post("/api/cases/$root/move/preview").contentType(MediaType.APPLICATION_JSON).content("""{ "targetProjectId": "$project" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.targetProjectId").value(project.toString()))
                .andExpect(jsonPath("$.warnings").isArray)
            mockMvc.perform(get("/api/cases/by-project/$project")).andExpect(jsonPath("$.length()").value(0))
        }

        "POST /api/cases with a valid namespaceId returns 201 (super-admin path)" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-create"),
            )

            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "title": "hello" }""")
            )
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.namespaceId").value(ns.id.toString()))
                .andExpect(jsonPath("$.id").exists())
                // Title is now preserved after the CaseServiceImpl fix.
                .andExpect(jsonPath("$.title").value("hello"))
        }

        "POST /api/cases response body contains scheduledPromptId=null for a user-created case" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-sp-null"),
            )

            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            )
                .andExpect(status().isCreated)
                // scheduledPromptId is null for cases created directly by a user
                .andExpect(jsonPath("$.scheduledPromptId").doesNotExist())
        }

        "POST /api/cases with runCostThreshold preserves the value in the response" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-threshold"),
            )

            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "runCostThreshold": 25.0 }""")
            )
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.runCostThreshold").value(25.0))
        }

        "POST /api/cases with negative runCostThreshold returns 400" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-threshold-neg"),
            )

            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "runCostThreshold": -1.0 }""")
            ).andExpect(status().isBadRequest)
        }

        "POST /api/cases without title still returns 201 (title optional)" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-no-title"),
            )

            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated)
        }

        // -------------------------------------------------------------------------
        // GET /api/cases/by-parentId/{namespaceId}
        // -------------------------------------------------------------------------

        "GET /api/cases/by-parentId/{namespaceId} returns cases for a super-admin caller" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-list-cases"),
            )
            // Create 2 cases in the namespace via the REST API (super-admin path)
            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated)
            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated)

            mockMvc.perform(get("/api/cases/by-parentId/${ns.id}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(2)))
        }

        // -------------------------------------------------------------------------
        // PUT /api/cases/{id}
        // -------------------------------------------------------------------------

        "PUT /api/cases/{id} updates title when caller has WRITE permission (super-admin)" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-update"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "title": "initial" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            mockMvc.perform(
                put("/api/cases/$caseId")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "$caseId", "namespaceId": "${ns.id}", "title": "updated" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.id").value(caseId))
                .andExpect(jsonPath("$.title").value("updated"))
                .andExpect(jsonPath("$.namespaceId").value(ns.id.toString()))
        }

        "PUT /api/cases/{id}/reasoning-effort sets and clears the override, which PUT /api/cases/{id} keeps" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-effort"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "title": "initial", "reasoningEffort": "LOW" }""")
            )
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.reasoningEffort").value("LOW"))
                .andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            mockMvc.perform(
                put("/api/cases/$caseId/reasoning-effort")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "reasoningEffort": "XHIGH" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.reasoningEffort").value("XHIGH"))

            mockMvc.perform(
                put("/api/cases/$caseId")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "$caseId", "namespaceId": "${ns.id}", "title": "renamed" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.title").value("renamed"))
                .andExpect(jsonPath("$.reasoningEffort").value("XHIGH"))

            mockMvc.perform(
                put("/api/cases/$caseId/reasoning-effort")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "reasoningEffort": null }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.reasoningEffort").doesNotExist())
        }

        "PUT /api/cases/{id}/reasoning-effort with an unknown level returns 400" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-effort-400"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            mockMvc.perform(
                put("/api/cases/$caseId/reasoning-effort")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "reasoningEffort": "minimal" }""")
            ).andExpect(status().isBadRequest)
        }

        "PUT /api/cases/{id}/model sets and clears the override, which PUT /api/cases/{id} keeps" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-model"),
            )
            createModel(ns.id, "BIG")
            createModel(ns.id, "SMALL")
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "title": "initial", "modelName": "SMALL" }""")
            )
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.modelName").value("SMALL"))
                .andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            mockMvc.perform(
                put("/api/cases/$caseId/model")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "modelName": "BIG" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.modelName").value("BIG"))

            mockMvc.perform(
                put("/api/cases/$caseId")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "$caseId", "namespaceId": "${ns.id}", "title": "renamed" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.title").value("renamed"))
                .andExpect(jsonPath("$.modelName").value("BIG"))

            mockMvc.perform(
                put("/api/cases/$caseId/model")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "modelName": null }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.modelName").doesNotExist())
        }

        "PUT /api/cases/{id}/model with an unknown model returns 400 and keeps the current override" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-model-400"),
            )
            createModel(ns.id, "BIG")
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "modelName": "BIG" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            mockMvc.perform(
                put("/api/cases/$caseId/model")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "modelName": "no-such-model" }""")
            ).andExpect(status().isBadRequest)

            mockMvc.perform(get("/api/cases/$caseId"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.modelName").value("BIG"))
        }

        "POST /api/cases with an unknown model returns 400" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-create-model-400"),
            )

            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "modelName": "no-such-model" }""")
            ).andExpect(status().isBadRequest)
        }

        "PUT /api/cases/{id}/model returns 404 when the case does not exist" {
            mockMvc.perform(
                put("/api/cases/${UUID.randomUUID()}/model")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "modelName": null }""")
            ).andExpect(status().isNotFound)
        }

        "PUT /api/cases/{id} returns 404 when case does not exist" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-put-404"),
            )
            val missing = UUID.randomUUID()

            mockMvc.perform(
                put("/api/cases/$missing")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "$missing", "namespaceId": "${ns.id}", "title": "nope" }""")
            ).andExpect(status().isNotFound)
        }

        "PUT /api/cases/{id} with missing namespaceId returns 400 (Bean Validation)" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-put-400"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            mockMvc.perform(
                put("/api/cases/$caseId")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "$caseId", "title": "no namespace" }""")
            ).andExpect(status().isBadRequest)
        }

        // -------------------------------------------------------------------------
        // DELETE /api/cases/{id}
        // -------------------------------------------------------------------------

        "DELETE /api/cases/{id} returns 204 and makes the case invisible in subsequent listings" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-delete"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}", "title": "to-delete" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            mockMvc.perform(delete("/api/cases/$caseId"))
                .andExpect(status().isNoContent)

            // The deleted case should no longer appear in listings
            mockMvc.perform(get("/api/cases/by-parentId/${ns.id}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[?(@.id == '$caseId')]", org.hamcrest.Matchers.hasSize<Any>(0)))
        }

        // -------------------------------------------------------------------------
        // GET /api/cases/by-user/{userId}
        // -------------------------------------------------------------------------

        "GET /api/cases/by-user/{userId} returns cases across multiple namespaces for that user" {
            val ns1 = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "user-id-ns1"),
            )
            val ns2 = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "user-id-ns2"),
            )
            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns1.id}", "title": "case in ns1" }""")
            ).andExpect(status().isCreated)
            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns2.id}", "title": "case in ns2" }""")
            ).andExpect(status().isCreated)

            val userId = userService.getCurrentUser().id

            mockMvc.perform(get("/api/cases/by-user/$userId"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(org.hamcrest.Matchers.greaterThanOrEqualTo(2))))
        }

        "GET /api/cases/by-user/{userId} returns 200 with empty list when user has no cases" {
            val userId = userService.getCurrentUser().id
            mockMvc.perform(get("/api/cases/by-user/$userId"))
                .andExpect(status().isOk)
        }

        // -------------------------------------------------------------------------
        // POST /api/cases/{caseId}/rewind
        // -------------------------------------------------------------------------

        "POST /api/cases/{id}/rewind returns 200 with status IDLE and removes the message and what follows" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-rewind"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = UUID.fromString(Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1])
            val actor = Actor(id = UUID.randomUUID().toString(), displayName = "User", role = ActorRole.USER)
            val message = caseEventService.create(
                MessageEvent(namespaceId = ns.id, caseId = caseId, actor = actor, content = listOf(MessageContent.Text("hi"))),
            )
            caseEventService.create(WarnEvent(namespaceId = ns.id, caseId = caseId, message = "after"))

            mockMvc.perform(
                post("/api/cases/$caseId/rewind")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "eventId": "${message.id}" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.id").value(caseId.toString()))
                .andExpect(jsonPath("$.status").value("IDLE"))

            caseEventService.findByParent(caseId).none { it is MessageEvent || it is WarnEvent } shouldBe true
            caseEventService.findByParent(caseId).last().shouldBeInstanceOf<CaseStatusEvent>().status shouldBe CaseStatus.IDLE
        }

        "POST /api/cases/{id}/rewind returns 409 on a KILLED case" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-rewind-killed"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = UUID.fromString(Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1])
            val actor = Actor(id = UUID.randomUUID().toString(), displayName = "User", role = ActorRole.USER)
            val message = caseEventService.create(
                MessageEvent(namespaceId = ns.id, caseId = caseId, actor = actor, content = listOf(MessageContent.Text("hi"))),
            )
            caseService.killCase(caseId)

            mockMvc.perform(
                post("/api/cases/$caseId/rewind")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "eventId": "${message.id}" }""")
            ).andExpect(status().isConflict)
        }

        "POST /api/cases/{id}/rewind returns 404 for an unknown event and 400 for a non-user-message event" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-rewind-errors"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = UUID.fromString(Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1])
            val warn = caseEventService.create(WarnEvent(namespaceId = ns.id, caseId = caseId, message = "warn"))

            mockMvc.perform(
                post("/api/cases/$caseId/rewind")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "eventId": "${UUID.randomUUID()}" }""")
            ).andExpect(status().isNotFound)
            mockMvc.perform(
                post("/api/cases/$caseId/rewind")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "eventId": "${warn.id}" }""")
            ).andExpect(status().isBadRequest)
        }

        // -------------------------------------------------------------------------
        // DELETE /api/cases/{caseId}/messages/{eventId}
        // -------------------------------------------------------------------------

        "DELETE /api/cases/{id}/messages/{eventId} returns 204 and physically removes the message, keeping the others" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-delete-message"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = UUID.fromString(Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1])
            val author = Actor(id = userService.getCurrentUser().id.toString(), displayName = "User", role = ActorRole.USER)
            val doomed = caseEventService.create(
                MessageEvent(namespaceId = ns.id, caseId = caseId, actor = author, content = listOf(MessageContent.Text("delete me"))),
            )
            val kept = caseEventService.create(
                MessageEvent(namespaceId = ns.id, caseId = caseId, actor = author, content = listOf(MessageContent.Text("keep me"))),
            )

            mockMvc.perform(delete("/api/cases/$caseId/messages/${doomed.id}"))
                .andExpect(status().isNoContent)

            // Hard delete: the node is gone, even for a read that includes the removed events.
            caseEventService.findByParent(caseId).map { it.id } shouldBe listOf(kept.id)
            caseEventService.findByIds(listOf(doomed.id), withRemoved = true) shouldBe emptyList()
        }

        "DELETE /api/cases/{id}/messages/{eventId} returns 404 for an unknown event and 400 for a non-message event" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-delete-message-errors"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = UUID.fromString(Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1])
            val warn = caseEventService.create(WarnEvent(namespaceId = ns.id, caseId = caseId, message = "warn"))

            mockMvc.perform(delete("/api/cases/$caseId/messages/${UUID.randomUUID()}"))
                .andExpect(status().isNotFound)
            mockMvc.perform(delete("/api/cases/$caseId/messages/${warn.id}"))
                .andExpect(status().isBadRequest)
            caseEventService.findByParent(caseId).any { it.id == warn.id } shouldBe true
        }

        "DELETE /api/cases/{id}/messages/{eventId} returns 409 on a KILLED case and removes nothing" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-delete-message-killed"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = UUID.fromString(Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1])
            val author = Actor(id = userService.getCurrentUser().id.toString(), displayName = "User", role = ActorRole.USER)
            val message = caseEventService.create(
                MessageEvent(namespaceId = ns.id, caseId = caseId, actor = author, content = listOf(MessageContent.Text("hi"))),
            )
            caseService.killCase(caseId)

            mockMvc.perform(delete("/api/cases/$caseId/messages/${message.id}"))
                .andExpect(status().isConflict)

            caseEventService.findByParent(caseId).any { it.id == message.id } shouldBe true
        }

        "DELETE /api/cases/{id}/messages/{eventId} returns 403 for the user message of someone else and removes nothing" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-delete-message-foreign"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = UUID.fromString(Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1])
            val teammate = Actor(id = UUID.randomUUID().toString(), displayName = "Teammate", role = ActorRole.USER)
            val theirs = caseEventService.create(
                MessageEvent(namespaceId = ns.id, caseId = caseId, actor = teammate, content = listOf(MessageContent.Text("hi"))),
            )

            mockMvc.perform(delete("/api/cases/$caseId/messages/${theirs.id}"))
                .andExpect(status().isForbidden)

            caseEventService.findByParent(caseId).any { it.id == theirs.id } shouldBe true
        }

        // -------------------------------------------------------------------------
        // PUT /api/cases/{id}/star and DELETE /api/cases/{id}/star
        // -------------------------------------------------------------------------

        "PUT /api/cases/{id}/star returns 200 when the caller has a direct permission edge" {
            // POST /api/cases auto-grants [:ADMIN] on the case via permissionService.grantPermission
            // (PermissionServiceImpl is active in embedded-neo4j profile). No manual setup needed.
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "star-ok-ns"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            // starCase is @ResponseStatus(OK) — returns 200, not 204.
            mockMvc.perform(put("/api/cases/$caseId/star"))
                .andExpect(status().isOk)
        }

        "PUT /api/cases/{id}/star returns 409 when the caller has no direct permission edge" {
            // POST /api/cases auto-grants [:ADMIN] on the new case via permissionService.grantPermission.
            // To test the 409 path we must revoke that edge after creation.
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "star-409-ns"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            // Revoke the auto-granted [:ADMIN] edge so mergeStarred's MATCH finds nothing → returns 0 → 409.
            val caller = userService.getCurrentUser()
            permissionNodeRepository.deleteAdminPermission(
                userId = caller.id.toString(),
                entityId = caseId,
                entityLabel = "Case",
            )

            mockMvc.perform(put("/api/cases/$caseId/star"))
                .andExpect(status().isConflict)
        }

        "DELETE /api/cases/{id}/star returns 204 when the caller has a direct permission edge" {
            // POST auto-grants [:ADMIN]; star (200) then unstar (204).
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "unstar-ok-ns"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            mockMvc.perform(put("/api/cases/$caseId/star")).andExpect(status().isOk)
            mockMvc.perform(delete("/api/cases/$caseId/star")).andExpect(status().isNoContent)
        }

        "DELETE /api/cases/{id}/star returns 409 when the caller has no direct permission edge" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "unstar-409-ns"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            // Revoke the auto-granted [:ADMIN] edge so deleteStarred's MATCH finds nothing → returns 0 → 409.
            val caller = userService.getCurrentUser()
            permissionNodeRepository.deleteAdminPermission(
                userId = caller.id.toString(),
                entityId = caseId,
                entityLabel = "Case",
            )

            mockMvc.perform(delete("/api/cases/$caseId/star"))
                .andExpect(status().isConflict)
        }

        "DELETE /api/cases/{id} returns 404 on a second attempt (already soft-deleted)" {
            val ns = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-delete-twice"),
            )
            val createResponse = mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "namespaceId": "${ns.id}" }""")
            ).andExpect(status().isCreated).andReturn().response.contentAsString
            val caseId = Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(createResponse)!!.groupValues[1]

            mockMvc.perform(delete("/api/cases/$caseId")).andExpect(status().isNoContent)
            mockMvc.perform(delete("/api/cases/$caseId")).andExpect(status().isNotFound)
        }
    }
}
