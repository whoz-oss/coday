package io.whozoss.agentos.caseFlow

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.security.SuperAdminCallerSpec
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

/**
 * MVC-layer test of `POST /api/cases/{id}/continue` on the real security chain and embedded Neo4j, called as the
 * super-admin the local identity is. The refusals that depend on a caller without rights (no WRITE on the source,
 * no READ on the target, a guest) are covered at the unit level by [CaseContinuationServiceUnitSpec], since a
 * super-admin passes every permission check.
 *
 * The target namespaces here have no agent: the handoff message is stored and the runtime ends on the usual
 * "no default agent" warning, which must neither fail the call nor put the case in ERROR.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
@TestPropertySource(properties = ["agentos.exchange.mount-root=build/test-exchange-continuation"])
class CaseContinuationControllerMvcIntegrationSpec : SuperAdminCallerSpec() {
    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var namespaceService: NamespaceService

    @Autowired lateinit var caseService: CaseService

    @Autowired lateinit var caseEventService: CaseEventService

    @Autowired lateinit var userService: UserService

    @Autowired lateinit var exchangeStorageService: ExchangeStorageService

    private val actor = Actor(id = UUID.randomUUID().toString(), displayName = "Alice", role = ActorRole.USER)

    private fun namespace(name: String) = namespaceService.create(Namespace(name = "$name-${UUID.randomUUID()}"))

    /** A source case with a user message and a tool output, so the exclusion rule has something to exclude. */
    private fun sourceCase(namespace: Namespace): Case {
        val case = caseService.create(Case(namespaceId = namespace.id, title = "Billing migration"))
        caseEventService.create(
            MessageEvent(namespaceId = namespace.id, caseId = case.id, actor = actor, content = listOf(MessageContent.Text("Where do we stand?"))),
        )
        caseEventService.create(
            ToolResponseEvent(
                namespaceId = namespace.id,
                caseId = case.id,
                toolRequestId = "r1",
                toolName = "T",
                output = MessageContent.Text("SECRET-OUTPUT"),
            ),
        )
        return case
    }

    private fun continueBody(
        target: UUID,
        caseId: UUID? = null,
        includeFiles: Boolean? = null,
    ) = """{ "targetNamespaceId": "$target"${caseId?.let { ", \"caseId\": \"$it\"" } ?: ""}${includeFiles?.let { ", \"includeFiles\": $it" } ?: ""} }"""

    /** A file in the files of [case], where its files panel shows it. */
    private fun fileOf(
        case: Case,
        path: String,
        content: String,
    ) {
        exchangeStorageService.writeNew(
            exchangeStorageService.caseRoot(case.namespaceId, case.id, case.metadata.created),
            path,
            content.toByteArray(),
            ExchangeScope.CASE,
        )
    }

    private fun idOf(response: String): UUID =
        UUID.fromString(Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(response)!!.groupValues[1])

    init {
        "POST /api/cases/{id}/continue creates the case in the target with the transcript and the handoff message, and leaves the source alone" {
            val source = namespace("continue-source")
            val target = namespace("continue-target")
            val case = sourceCase(source)
            val eventsBefore = caseEventService.findByParent(case.id).size
            val statusBefore = caseService.getById(case.id).status

            val response =
                mockMvc
                    .perform(post("/api/cases/${case.id}/continue").contentType(MediaType.APPLICATION_JSON).content(continueBody(target.id)))
                    .andExpect(status().isOk)
                    .andExpect(jsonPath("$.namespaceId").value(target.id.toString()))
                    .andExpect(jsonPath("$.title").value("Continued: Billing migration"))
                    .andExpect(jsonPath("$.role").value("ADMIN"))
                    .andReturn()
                    .response.contentAsString
            val newId = idOf(response)

            mockMvc
                .perform(get("/api/cases/$newId/files/content").param("path", "transcript.md"))
                .andExpect(status().isOk)
                .andReturn()
                .response.contentAsString.let {
                    it shouldContain "Where do we stand?"
                    it shouldContain "(agentos://case/${case.id})"
                    it shouldNotContain "SECRET-OUTPUT"
                }

            val first = caseEventService.findByParent(newId).filterIsInstance<MessageEvent>().first()
            first.actor.role shouldBe ActorRole.USER
            first.actor.id shouldBe userService.getCurrentUser().id.toString()
            (first.content.single() as MessageContent.Text).content shouldContain "transcript.md"
            caseService.getById(newId).continuedFromCaseId shouldBe case.id

            caseEventService.findByParent(case.id).size shouldBe eventsBefore
            caseService.getById(case.id).status shouldBe statusBefore
            caseService.getById(case.id).title shouldBe "Billing migration"
        }

        "a target namespace without any agent still gets its case: the handoff exists and the case does not end in ERROR" {
            val source = namespace("continue-noagent-source")
            val target = namespace("continue-noagent-target")
            val case = sourceCase(source)

            val newId =
                idOf(
                    mockMvc
                        .perform(post("/api/cases/${case.id}/continue").contentType(MediaType.APPLICATION_JSON).content(continueBody(target.id)))
                        .andExpect(status().isOk)
                        .andReturn()
                        .response.contentAsString,
                )

            // The runtime settles in the background: wait until it is no longer starting or running.
            withTimeout(10_000) {
                while (caseService.getById(newId).status in setOf(CaseStatus.PENDING, CaseStatus.RUNNING)) delay(50)
            }
            caseService.getById(newId).status shouldNotBe CaseStatus.ERROR
            // The handoff is the first message. A platform default agent, if the profile has one, may answer after it:
            // the test does not depend on that.
            val first = caseEventService.findByParent(newId).filterIsInstance<MessageEvent>().first()
            first.actor.role shouldBe ActorRole.USER
            (first.content.single() as MessageContent.Text).content shouldContain "transcript.md"
            mockMvc
                .perform(get("/api/cases/$newId/files/content").param("path", "transcript.md"))
                .andExpect(status().isOk)
        }

        "an unknown target namespace is a 404 and creates nothing" {
            val case = sourceCase(namespace("continue-404-source"))

            mockMvc
                .perform(post("/api/cases/${case.id}/continue").contentType(MediaType.APPLICATION_JSON).content(continueBody(UUID.randomUUID())))
                .andExpect(status().isNotFound)
        }

        "the namespace of the case itself gets a new case" {
            val source = namespace("continue-same-source")
            val case = sourceCase(source)
            val eventsBefore = caseEventService.findByParent(case.id).size
            val statusBefore = caseService.getById(case.id).status

            val newId =
                idOf(
                    mockMvc
                        .perform(post("/api/cases/${case.id}/continue").contentType(MediaType.APPLICATION_JSON).content(continueBody(source.id)))
                        .andExpect(status().isOk)
                        .andExpect(jsonPath("$.namespaceId").value(source.id.toString()))
                        .andExpect(jsonPath("$.role").value("ADMIN"))
                        .andReturn()
                        .response.contentAsString,
                )

            newId shouldNotBe case.id
            // The runtime of the new case settles in the background, and each of its status saves rewrites the case
            // node: list once it is no longer starting or running, as the test of a target without agent does.
            withTimeout(10_000) {
                while (caseService.getById(newId).status in setOf(CaseStatus.PENDING, CaseStatus.RUNNING)) delay(50)
            }
            mockMvc
                .perform(get("/api/cases/by-parentId/${source.id}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(2)))
            caseService.getById(case.id).title shouldBe "Billing migration"
            caseService.getById(case.id).status shouldBe statusBefore
            caseEventService.findByParent(case.id).size shouldBe eventsBefore
        }

        "a body without targetNamespaceId is a 400" {
            val case = sourceCase(namespace("continue-empty-body"))

            mockMvc
                .perform(post("/api/cases/${case.id}/continue").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest)
        }

        "a second POST with the same caseId returns the same case, and creates only one continuation" {
            val source = namespace("continue-idem-source")
            val target = namespace("continue-idem-target")
            val case = sourceCase(source)
            val requested = UUID.randomUUID()
            val body = continueBody(target.id, requested)

            val first =
                mockMvc.perform(post("/api/cases/${case.id}/continue").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk)
                    .andReturn().response.contentAsString
            val second =
                mockMvc.perform(post("/api/cases/${case.id}/continue").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk)
                    .andReturn().response.contentAsString

            idOf(first) shouldBe requested
            idOf(second) shouldBe requested
            // The runtime of the new case settles in the background, and each of its status saves rewrites the case
            // node: list once it is no longer starting or running, as the tests above do.
            withTimeout(10_000) {
                while (caseService.getById(requested).status in setOf(CaseStatus.PENDING, CaseStatus.RUNNING)) delay(50)
            }
            caseService.findByParent(target.id)
                .count { it.continuedFromCaseId == case.id } shouldBe 1
            caseEventService.findByParent(requested).filterIsInstance<MessageEvent>().first().actor.role shouldBe ActorRole.USER
            caseEventService.findByParent(requested).filterIsInstance<MessageEvent>().count { it.actor.role == ActorRole.USER } shouldBe 1
        }

        "with includeFiles the files of the case are readable in the new case, and listed in its transcript" {
            val source = namespace("continue-files-source")
            val target = namespace("continue-files-target")
            val case = sourceCase(source)
            fileOf(case, "notes/plan.md", "the plan")
            fileOf(case, "repo/checkout.kt", "never copied")

            val newId =
                idOf(
                    mockMvc
                        .perform(
                            post("/api/cases/${case.id}/continue")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(continueBody(target.id, includeFiles = true)),
                        ).andExpect(status().isOk)
                        .andReturn()
                        .response.contentAsString,
                )

            mockMvc
                .perform(get("/api/cases/$newId/files/content").param("path", "notes/plan.md"))
                .andExpect(status().isOk)
                .andReturn()
                .response.contentAsString shouldContain "the plan"
            mockMvc.perform(get("/api/cases/$newId/files/content").param("path", "repo/checkout.kt")).andExpect(status().isNotFound)
            mockMvc
                .perform(get("/api/cases/$newId/files/content").param("path", "transcript.md"))
                .andExpect(status().isOk)
                .andReturn()
                .response.contentAsString.let {
                    it shouldContain "- `notes/plan.md`"
                    it shouldNotContain "checkout.kt"
                }
            // The files of the source are still there.
            mockMvc
                .perform(get("/api/cases/${case.id}/files/content").param("path", "notes/plan.md"))
                .andExpect(status().isOk)
        }

        "without includeFiles, or with it false, the files of the case are not copied" {
            val source = namespace("continue-nofiles-source")
            val target = namespace("continue-nofiles-target")
            val case = sourceCase(source)
            fileOf(case, "notes/plan.md", "the plan")

            listOf(null, false).forEach { includeFiles ->
                val newId =
                    idOf(
                        mockMvc
                            .perform(
                                post("/api/cases/${case.id}/continue")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(continueBody(target.id, includeFiles = includeFiles)),
                            ).andExpect(status().isOk)
                            .andReturn()
                            .response.contentAsString,
                    )

                mockMvc.perform(get("/api/cases/$newId/files/content").param("path", "notes/plan.md")).andExpect(status().isNotFound)
                mockMvc
                    .perform(get("/api/cases/$newId/files/content").param("path", "transcript.md"))
                    .andExpect(status().isOk)
                    .andReturn()
                    .response.contentAsString shouldContain "were not copied"
            }
        }

        "a caseId already used by another case is a 409" {
            val source = namespace("continue-409-source")
            val target = namespace("continue-409-target")
            val case = sourceCase(source)
            val other = caseService.create(Case(namespaceId = target.id, title = "unrelated"))

            mockMvc
                .perform(post("/api/cases/${case.id}/continue").contentType(MediaType.APPLICATION_JSON).content(continueBody(target.id, other.id)))
                .andExpect(status().isConflict)
        }

        "a continuation is not an origin: the case it creates is not marked as started by another case" {
            val source = namespace("continue-origin-source")
            val target = namespace("continue-origin-target")
            val case = sourceCase(source)

            val newId =
                idOf(
                    mockMvc
                        .perform(post("/api/cases/${case.id}/continue").contentType(MediaType.APPLICATION_JSON).content(continueBody(target.id)))
                        .andExpect(status().isOk)
                        .andReturn()
                        .response.contentAsString,
                )

            caseService.getById(newId).originCaseId shouldBe null
            caseService.getById(newId).parentCaseId shouldBe null
        }
    }
}
