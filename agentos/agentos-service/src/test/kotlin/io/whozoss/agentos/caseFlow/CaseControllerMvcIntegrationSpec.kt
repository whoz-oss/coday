package io.whozoss.agentos.caseFlow

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.collections.shouldNotContain
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.PermissionNodeNeo4jRepository
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.security.SuperAdminCallerSpec
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.UserRepository
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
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
    @Autowired lateinit var userRepository: UserRepository
    @Autowired lateinit var caseService: CaseService
    @Autowired lateinit var caseRepository: CaseRepository
    @Autowired lateinit var permissionNodeRepository: PermissionNodeNeo4jRepository

    init {

        "POST /api/cases with missing namespaceId returns 400" {
            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "title": "no namespace" }""")
            ).andExpect(status().isBadRequest)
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
        // The chat conversation key is internal: no REST response carries it, no REST request sets it
        // -------------------------------------------------------------------------

        /** A chat bridge case of the caller, as the bridge builds it: key, creator, direct ADMIN. */
        fun chatCase(namespaceName: String): Pair<Namespace, Case> {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = namespaceName))
            val me = userService.getCurrentUser()
            val case =
                caseService.create(
                    Case(
                        metadata = EntityMetadata(createdBy = me.id.toString()),
                        namespaceId = ns.id,
                        title = "Astra on Slack",
                        externalThreadId = "chat-bridge:SLACK:secret-thread-1",
                    ),
                )
            permissionNodeRepository.createAdminPermission(me.id.toString(), case.id.toString(), "Case")
            caseRepository.setExternalReplyThreadId(case.id, "chat-bridge:SLACK:secret-reply-9")
            return ns to case
        }

        fun body(result: org.springframework.test.web.servlet.ResultActions): String = result.andReturn().response.contentAsString

        "no response of a case endpoint carries the chat conversation key, even for a case that has one" {
            val (ns, case) = chatCase("team-case-key-read")
            val me = userService.getCurrentUser()
            caseRepository.findByIds(listOf(case.id)).single().externalThreadId shouldBe "chat-bridge:SLACK:secret-thread-1"

            val responses =
                listOf(
                    body(mockMvc.perform(get("/api/cases/${case.id}")).andExpect(status().isOk)),
                    body(mockMvc.perform(get("/api/cases/by-parentId/${ns.id}")).andExpect(status().isOk)),
                    body(mockMvc.perform(get("/api/cases/by-parentId/${ns.id}/mine")).andExpect(status().isOk)),
                    body(mockMvc.perform(get("/api/cases/by-user/${me.id}")).andExpect(status().isOk)),
                    body(
                        mockMvc.perform(
                            post("/api/cases/by-ids").contentType(MediaType.APPLICATION_JSON).content("""{ "ids": ["${case.id}"] }"""),
                        ).andExpect(status().isOk),
                    ),
                )

            responses.forEach {
                it shouldContain case.id.toString()
                it shouldNotContain "externalThreadId"
                it shouldNotContain "externalReplyThreadId"
                it shouldNotContain "chat-bridge"
                it shouldNotContain "secret-thread-1"
                it shouldNotContain "secret-reply-9"
            }
        }

        "the response of an update of a case that has a key does not carry it, and the stored key is kept" {
            val (ns, case) = chatCase("team-case-key-update")

            val response =
                body(
                    mockMvc.perform(
                        put("/api/cases/${case.id}")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{ "id": "${case.id}", "namespaceId": "${ns.id}", "title": "Renamed on the web" }"""),
                    ).andExpect(status().isOk).andExpect(jsonPath("$.title").value("Renamed on the web")),
                )

            response shouldNotContain "externalThreadId"
            response shouldNotContain "chat-bridge"
            caseRepository.findByIds(listOf(case.id)).single().externalThreadId shouldBe "chat-bridge:SLACK:secret-thread-1"
        }

        "an update whose body carries a key cannot change the stored one, nor remove it" {
            val (ns, case) = chatCase("team-case-key-forge")

            mockMvc.perform(
                put("/api/cases/${case.id}")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "${case.id}", "namespaceId": "${ns.id}", "title": "x", "externalThreadId": "chat-bridge:SLACK:forged" }"""),
            )

            caseRepository.findByIds(listOf(case.id)).single().externalThreadId shouldBe "chat-bridge:SLACK:secret-thread-1"

            mockMvc.perform(
                put("/api/cases/${case.id}")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "${case.id}", "namespaceId": "${ns.id}", "title": "y", "externalThreadId": null, "externalReplyThreadId": "chat-bridge:SLACK:forged-reply" }"""),
            )

            caseRepository.findByIds(listOf(case.id)).single().externalThreadId shouldBe "chat-bridge:SLACK:secret-thread-1"
            caseRepository.findByIds(listOf(case.id)).single().externalReplyThreadId shouldBe "chat-bridge:SLACK:secret-reply-9"
        }

        "a creation whose body carries a key creates a case without one: the field is not part of the contract" {
            val ns = namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "team-case-key-create"))

            val response =
                mockMvc.perform(
                    post("/api/cases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "namespaceId": "${ns.id}", "title": "forged", "externalThreadId": "chat-bridge:SLACK" }"""),
                ).andReturn().response

            // Whatever the status the unknown field gets, nothing carries the key and no case holds it.
            response.contentAsString shouldNotContain "externalThreadId"
            response.contentAsString shouldNotContain "externalReplyThreadId"
            caseRepository.findByParent(ns.id).none { it.externalThreadId != null || it.externalReplyThreadId != null } shouldBe true
            if (response.status == 201) caseRepository.findByParent(ns.id).size shouldBe 1
        }

        "the key of a conversation is not in the contract of a case: the DTO has no such field" {
            val fields = io.whozoss.agentos.sdk.api.case.CaseDto::class.java.declaredFields.map { it.name }

            fields shouldNotContain "externalThreadId"
            fields shouldNotContain "externalReplyThreadId"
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
        // DELETE /api/cases/{id} returns 404 on a second attempt (already soft-deleted)
        // -------------------------------------------------------------------------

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
