package io.whozoss.agentos.project

import io.kotest.matchers.shouldBe
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.security.SuperAdminCallerSpec
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

/**
 * MVC-layer test for [ProjectController] and [ProjectMembershipController] on the embedded Neo4j.
 *
 * The caller is the local super-admin ([SuperAdminCallerSpec]), who bypasses every permission check: what is exercised
 * here is the wiring of the routes, the validation, the persistence of the project and of its admin edge, and the
 * membership rules that do not depend on who calls. The matrix of who may read what is covered at the permission layer
 * ([io.whozoss.agentos.permissions.ProjectCasePermissionsSpec]) and by the unit specs of the policy.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
@TestPropertySource(properties = ["agentos.exchange.mount-root=build/test-exchange-projects"])
class ProjectControllerMvcIntegrationSpec : SuperAdminCallerSpec() {
    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var namespaceService: NamespaceService

    @Autowired lateinit var userService: UserService

    init {
        // -------------------------------------------------------------------------
        // POST /api/projects
        // -------------------------------------------------------------------------

        "POST /api/projects creates the project and makes the creator its admin" {
            val ns = newNamespace("project-create-ns")

            mockMvc.perform(postProject(ns, "Alpha", "the first"))
                .andExpect(status().isCreated)
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.name").value("Alpha"))
                .andExpect(jsonPath("$.description").value("the first"))
                .andExpect(jsonPath("$.namespaceId").value(ns.toString()))
                .andExpect(jsonPath("$.role").value("ADMIN"))
                .andExpect(jsonPath("$.canAdminister").value(true))
                .andExpect(jsonPath("$.canContribute").value(true))
        }

        "POST /api/projects creates an empty MEMORY.md at the root of the project files" {
            val ns = newNamespace("project-memory-ns")
            val id = createProject(ns, "Remembering")

            mockMvc.perform(get("/api/projects/$id/files/content").param("path", "MEMORY.md"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.content").value(""))
                .andExpect(jsonPath("$.size").value(0))
        }

        "POST /api/projects gives each project its own memory file" {
            val ns = newNamespace("project-memory-own-ns")
            val first = createProject(ns, "First")
            val second = createProject(ns, "Second")

            mockMvc.perform(get("/api/projects/$first/files/content").param("path", "MEMORY.md")).andExpect(status().isOk)
            mockMvc.perform(get("/api/projects/$second/files/content").param("path", "MEMORY.md")).andExpect(status().isOk)
            // Not in the namespace files: the project memory is the project's.
            mockMvc.perform(get("/api/namespaces/$ns/files/content").param("path", "MEMORY.md")).andExpect(status().isNotFound)
        }

        "POST /api/projects trims the name and drops a blank description" {
            val ns = newNamespace("project-trim-ns")

            mockMvc.perform(postProject(ns, "  Padded  ", "   "))
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.name").value("Padded"))
                .andExpect(jsonPath("$.description").doesNotExist())
        }

        "POST /api/projects returns 400 for a blank name" {
            val ns = newNamespace("project-blank-ns")

            mockMvc.perform(postProject(ns, "   ", null)).andExpect(status().isBadRequest)
        }

        "POST /api/projects returns 400 for a name over 100 characters" {
            val ns = newNamespace("project-long-ns")

            mockMvc.perform(postProject(ns, "a".repeat(101), null)).andExpect(status().isBadRequest)
        }

        "POST /api/projects returns 400 for a description over 1000 characters" {
            val ns = newNamespace("project-long-desc-ns")

            mockMvc.perform(postProject(ns, "Ok", "d".repeat(1001))).andExpect(status().isBadRequest)
        }

        "POST /api/projects returns 409 for a name already used in the namespace, whatever its case" {
            val ns = newNamespace("project-dup-ns")
            mockMvc.perform(postProject(ns, "Roadmap", null)).andExpect(status().isCreated)

            mockMvc.perform(postProject(ns, "ROADMAP", null)).andExpect(status().isConflict)
            mockMvc.perform(postProject(ns, " roadmap ", null)).andExpect(status().isConflict)
        }

        "POST /api/projects returns 409 with a generic message that does not name the project" {
            val ns = newNamespace("project-dup-message-ns")
            mockMvc.perform(postProject(ns, "Hidden roadmap", null, "PRIVATE")).andExpect(status().isCreated)

            val message = mockMvc.perform(postProject(ns, "hidden roadmap", null))
                .andExpect(status().isConflict)
                .andReturn().resolvedException?.message.orEmpty()

            message shouldBe "This project name is not available in this namespace"
        }

        "POST /api/projects stores PRIVATE when asked to" {
            val ns = newNamespace("project-private-create-ns")

            mockMvc.perform(postProject(ns, "Secret", null, "PRIVATE"))
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.visibility").value("PRIVATE"))

            mockMvc.perform(get("/api/projects").param("namespaceId", ns.toString()))
                .andExpect(jsonPath("$[0].visibility").value("PRIVATE"))
        }

        "POST /api/projects gives PUBLIC when no visibility is sent" {
            val ns = newNamespace("project-default-visibility-ns")

            mockMvc.perform(postProject(ns, "Open", null))
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.visibility").value("PUBLIC"))
        }

        "POST /api/projects returns 400 for an unknown visibility" {
            val ns = newNamespace("project-bad-visibility-ns")

            mockMvc.perform(postProject(ns, "Odd", null, "SECRET")).andExpect(status().isBadRequest)
        }

        "POST /api/projects accepts the same name in another namespace" {
            val first = newNamespace("project-same-name-a")
            val second = newNamespace("project-same-name-b")
            mockMvc.perform(postProject(first, "Shared name", null)).andExpect(status().isCreated)

            mockMvc.perform(postProject(second, "Shared name", null)).andExpect(status().isCreated)
        }

        // -------------------------------------------------------------------------
        // GET /api/projects?namespaceId=
        // -------------------------------------------------------------------------

        "GET /api/projects lists the projects of the namespace sorted by name, with the caller's role" {
            val ns = newNamespace("project-list-ns")
            createProject(ns, "Zulu")
            createProject(ns, "alpha")

            mockMvc.perform(get("/api/projects").param("namespaceId", ns.toString()))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].name").value("alpha"))
                .andExpect(jsonPath("$[1].name").value("Zulu"))
                .andExpect(jsonPath("$[0].role").value("ADMIN"))
                .andExpect(jsonPath("$[0].accessible").value(true))
        }

        "GET /api/projects lists a private project to a super-admin, with its visibility" {
            val ns = newNamespace("project-list-private-ns")
            createProject(ns, "Open")
            mockMvc.perform(postProject(ns, "Secret", null, "PRIVATE")).andExpect(status().isCreated)

            mockMvc.perform(get("/api/projects").param("namespaceId", ns.toString()))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].name").value("Open"))
                .andExpect(jsonPath("$[0].visibility").value("PUBLIC"))
                .andExpect(jsonPath("$[1].name").value("Secret"))
                .andExpect(jsonPath("$[1].visibility").value("PRIVATE"))
        }

        "GET /api/projects does not list the projects of another namespace" {
            val mine = newNamespace("project-list-mine")
            val other = newNamespace("project-list-other")
            createProject(other, "Elsewhere")

            mockMvc.perform(get("/api/projects").param("namespaceId", mine.toString()))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(0))
        }

        // -------------------------------------------------------------------------
        // GET /api/projects/mine
        // -------------------------------------------------------------------------

        "GET /api/projects/mine lists the projects the caller holds a relation on, with their namespace" {
            val ns = newNamespace("project-mine-ns")
            val id = createProject(ns, "Mine")

            val body = mockMvc.perform(get("/api/projects/mine"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$").isArray)
                .andReturn().response.contentAsString

            body.contains(id.toString()) shouldBe true
            body.contains("project-mine-ns") shouldBe true
        }

        "GET /api/projects/mine lists a private project the caller is a member of, with its visibility" {
            val ns = newNamespace("project-mine-private-ns")
            val id = createPrivateProject(ns, "Mine private")

            val body = mockMvc.perform(get("/api/projects/mine")).andReturn().response.contentAsString

            body.contains(id.toString()) shouldBe true
            body.contains("\"visibility\":\"PRIVATE\"") shouldBe true
        }

        // -------------------------------------------------------------------------
        // GET and PUT /api/projects/{id}
        // -------------------------------------------------------------------------

        "PUT /api/projects/{id} without a visibility keeps the current one" {
            val id = createPrivateProject(newNamespace("project-put-keep-visibility-ns"), "Keeper")

            mockMvc.perform(
                put("/api/projects/$id")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"name":"Keeper","description":"changed"}"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.visibility").value("PRIVATE"))
        }

        "PUT /api/projects/{id} switches the visibility" {
            val id = createProject(newNamespace("project-put-switch-visibility-ns"), "Switcher")

            mockMvc.perform(
                put("/api/projects/$id")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"name":"Switcher","visibility":"PRIVATE"}"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.visibility").value("PRIVATE"))

            mockMvc.perform(get("/api/projects/$id")).andExpect(jsonPath("$.visibility").value("PRIVATE"))
        }

        "GET /api/projects/{id} returns the project with the caller's rights" {
            val id = createProject(newNamespace("project-get-ns"), "Readable")

            mockMvc.perform(get("/api/projects/$id"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.id").value(id.toString()))
                .andExpect(jsonPath("$.guest").value(false))
                .andExpect(jsonPath("$.canAdminister").value(true))
        }

        "GET /api/projects/{id} returns 404 for an unknown project" {
            mockMvc.perform(get("/api/projects/${UUID.randomUUID()}")).andExpect(status().isNotFound)
        }

        "PUT /api/projects/{id} renames the project" {
            val id = createProject(newNamespace("project-put-ns"), "Before")

            mockMvc.perform(
                put("/api/projects/$id")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"name":"After","description":"changed"}"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.name").value("After"))
                .andExpect(jsonPath("$.description").value("changed"))
        }

        "PUT /api/projects/{id} keeps its own name without a conflict" {
            val id = createProject(newNamespace("project-put-same-ns"), "Same")

            mockMvc.perform(
                put("/api/projects/$id")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"name":"Same","description":"only the description changes"}"""),
            ).andExpect(status().isOk)
        }

        "PUT /api/projects/{id} returns 409 for the name of another project of the namespace" {
            val ns = newNamespace("project-put-conflict-ns")
            createProject(ns, "Taken")
            val id = createProject(ns, "Free")

            mockMvc.perform(
                put("/api/projects/$id")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"name":"taken"}"""),
            ).andExpect(status().isConflict)
        }

        // -------------------------------------------------------------------------
        // PUT and DELETE /api/projects/{id}/star
        // -------------------------------------------------------------------------

        "a new project is not starred" {
            val id = createProject(newNamespace("project-star-default-ns"), "Plain")

            mockMvc.perform(get("/api/projects/$id")).andExpect(jsonPath("$.favorite").value(false))
        }

        "PUT /api/projects/{id}/star flags the project in the project, the listing and mine" {
            val ns = newNamespace("project-star-ns")
            val starred = createProject(ns, "Starred")
            createProject(ns, "Plain")

            mockMvc.perform(put("/api/projects/$starred/star")).andExpect(status().isOk)

            mockMvc.perform(get("/api/projects/$starred")).andExpect(jsonPath("$.favorite").value(true))
            mockMvc.perform(get("/api/projects").param("namespaceId", ns.toString()))
                .andExpect(jsonPath("$[?(@.name == 'Starred')].favorite").value(true))
                .andExpect(jsonPath("$[?(@.name == 'Plain')].favorite").value(false))
            val mine = mockMvc.perform(get("/api/projects/mine")).andReturn().response.contentAsString
            Regex("\"id\"\\s*:\\s*\"$starred\"[^}]*\"favorite\"\\s*:\\s*true").containsMatchIn(mine) shouldBe true
        }

        "PUT /api/projects/{id}/star is idempotent" {
            val id = createProject(newNamespace("project-star-twice-ns"), "Twice")

            mockMvc.perform(put("/api/projects/$id/star")).andExpect(status().isOk)
            mockMvc.perform(put("/api/projects/$id/star")).andExpect(status().isOk)

            mockMvc.perform(get("/api/projects/$id")).andExpect(jsonPath("$.favorite").value(true))
        }

        "DELETE /api/projects/{id}/star removes the flag, and is accepted when the project was never starred" {
            val id = createProject(newNamespace("project-unstar-ns"), "Unstar")
            mockMvc.perform(delete("/api/projects/$id/star")).andExpect(status().isNoContent)
            mockMvc.perform(put("/api/projects/$id/star")).andExpect(status().isOk)

            mockMvc.perform(delete("/api/projects/$id/star")).andExpect(status().isNoContent)

            mockMvc.perform(get("/api/projects/$id")).andExpect(jsonPath("$.favorite").value(false))
        }

        "PUT and DELETE /api/projects/{id}/star return 404 for an unknown project" {
            val unknown = UUID.randomUUID()

            mockMvc.perform(put("/api/projects/$unknown/star")).andExpect(status().isNotFound)
            mockMvc.perform(delete("/api/projects/$unknown/star")).andExpect(status().isNotFound)
        }

        // -------------------------------------------------------------------------
        // POST /api/projects/{id}/archive and /unarchive
        // -------------------------------------------------------------------------

        "a new project is not archived" {
            val id = createProject(newNamespace("project-archive-default-ns"), "Active")

            mockMvc.perform(get("/api/projects/$id")).andExpect(jsonPath("$.archived").value(false))
        }

        "POST /api/projects/{id}/archive archives the project, and it stays in the listing flagged as archived" {
            val ns = newNamespace("project-archive-ns")
            val old = createProject(ns, "Old")
            createProject(ns, "Current")

            mockMvc.perform(post("/api/projects/$old/archive"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.archived").value(true))

            mockMvc.perform(get("/api/projects/$old")).andExpect(jsonPath("$.archived").value(true))
            mockMvc.perform(get("/api/projects").param("namespaceId", ns.toString()))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[?(@.name == 'Old')].archived").value(true))
                .andExpect(jsonPath("$[?(@.name == 'Current')].archived").value(false))
            val mine = mockMvc.perform(get("/api/projects/mine")).andReturn().response.contentAsString
            Regex("\"id\"\\s*:\\s*\"$old\"[^}]*\"archived\"\\s*:\\s*true").containsMatchIn(mine) shouldBe true
        }

        "POST /api/projects/{id}/unarchive brings the project back" {
            val id = createProject(newNamespace("project-unarchive-ns"), "Back")
            mockMvc.perform(post("/api/projects/$id/archive")).andExpect(status().isOk)

            mockMvc.perform(post("/api/projects/$id/unarchive"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.archived").value(false))

            mockMvc.perform(get("/api/projects/$id")).andExpect(jsonPath("$.archived").value(false))
        }

        "archive and unarchive are idempotent" {
            val id = createProject(newNamespace("project-archive-twice-ns"), "Twice")

            mockMvc.perform(post("/api/projects/$id/unarchive")).andExpect(status().isOk)
            mockMvc.perform(post("/api/projects/$id/archive")).andExpect(status().isOk)
            mockMvc.perform(post("/api/projects/$id/archive"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.archived").value(true))
        }

        "an archived project keeps its name taken, and still accepts an update" {
            val ns = newNamespace("project-archive-name-ns")
            val id = createProject(ns, "Kept")
            mockMvc.perform(post("/api/projects/$id/archive")).andExpect(status().isOk)

            mockMvc.perform(postProject(ns, "kept", null)).andExpect(status().isConflict)
            mockMvc.perform(
                put("/api/projects/$id")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"name":"Kept","description":"still editable"}"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.archived").value(true))
        }

        "archive and unarchive return 404 for an unknown project" {
            val unknown = UUID.randomUUID()

            mockMvc.perform(post("/api/projects/$unknown/archive")).andExpect(status().isNotFound)
            mockMvc.perform(post("/api/projects/$unknown/unarchive")).andExpect(status().isNotFound)
        }

        // -------------------------------------------------------------------------
        // GET /api/projects/{id}/deletion-preview and DELETE /api/projects/{id}
        // -------------------------------------------------------------------------

        "GET /api/projects/{id} tells the caller whether the project can be deleted" {
            val id = createProject(newNamespace("project-can-delete-ns"), "Deletable")

            mockMvc.perform(get("/api/projects/$id")).andExpect(jsonPath("$.canDelete").value(true))
        }

        "GET /api/projects/{id}/deletion-preview counts cases, members and project memory without deleting them" {
            val ns = newNamespace("project-preview-ns")
            val id = createProject(ns, "Counted")
            createCaseIn(ns, id)
            createCaseIn(ns, id)

            mockMvc
                .perform(get("/api/projects/$id/deletion-preview"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.caseCount").value(2))
                .andExpect(jsonPath("$.runningCaseCount").value(0))
                .andExpect(jsonPath("$.memberCount").value(1))
                .andExpect(jsonPath("$.guestCount").value(0))
                // Project creation provisions MEMORY.md, and the preview counts every file deletion would remove.
                .andExpect(jsonPath("$.fileCount").value(1))
                .andExpect(jsonPath("$.folderCount").value(0))

            mockMvc
                .perform(get("/api/projects/$id/files/content").param("path", "MEMORY.md"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.size").value(0))
            mockMvc.perform(get("/api/cases/by-project/$id")).andExpect(jsonPath("$.length()").value(2))
            mockMvc.perform(get("/api/projects/$id")).andExpect(status().isOk)
        }

        "DELETE /api/projects/{id} deletes the project and its cases" {
            val ns = newNamespace("project-delete-ns")
            val id = createProject(ns, "Doomed")
            createCaseIn(ns, id)
            val kept = createProject(ns, "Kept")
            createCaseIn(ns, kept)

            mockMvc.perform(delete("/api/projects/$id")).andExpect(status().isNoContent)

            mockMvc.perform(get("/api/projects/$id")).andExpect(status().isNotFound)
            mockMvc.perform(get("/api/cases/by-project/$id")).andExpect(jsonPath("$.length()").value(0))
            mockMvc.perform(get("/api/projects").param("namespaceId", ns.toString()))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].name").value("Kept"))
            mockMvc.perform(get("/api/cases/by-project/$kept")).andExpect(jsonPath("$.length()").value(1))
        }

        "DELETE /api/projects/{id} removes the roles on the project and frees its name" {
            val ns = newNamespace("project-delete-name-ns")
            val id = createProject(ns, "Reusable")
            mockMvc.perform(postProject(ns, "reusable", null)).andExpect(status().isConflict)

            mockMvc.perform(delete("/api/projects/$id")).andExpect(status().isNoContent)

            mockMvc.perform(postProject(ns, "Reusable", null)).andExpect(status().isCreated)
            val mine = mockMvc.perform(get("/api/projects/mine")).andReturn().response.contentAsString
            mine.contains(id.toString()) shouldBe false
        }

        "DELETE /api/projects/{id} returns 404 for an unknown project and for one already deleted" {
            val id = createProject(newNamespace("project-delete-twice-ns"), "Once")
            mockMvc.perform(delete("/api/projects/${UUID.randomUUID()}")).andExpect(status().isNotFound)

            mockMvc.perform(delete("/api/projects/$id")).andExpect(status().isNoContent)

            mockMvc.perform(delete("/api/projects/$id")).andExpect(status().isNotFound)
            mockMvc.perform(get("/api/projects/$id/deletion-preview")).andExpect(status().isNotFound)
        }

        // -------------------------------------------------------------------------
        // /api/projects/{id}/members
        // -------------------------------------------------------------------------

        "GET /api/projects/{id}/members lists the creator as ADMIN" {
            val id = createProject(newNamespace("project-members-ns"), "Roster")

            mockMvc.perform(get("/api/projects/$id/members"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].role").value("ADMIN"))
        }

        "PATCH /api/projects/{id}/members adds a member of the namespace" {
            val ns = newNamespace("project-patch-ns")
            val id = createProject(ns, "Team")
            val target = userService.resolveOrCreateByExternalId("project-member-${UUID.randomUUID()}@example.com")
            mockMvc.perform(put("/api/namespaces/$ns/members/${target.id}")).andExpect(status().isOk)

            mockMvc.perform(
                patch("/api/projects/$id/members")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""[{"userId":"${target.id}","role":"MEMBER"}]"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(2))
        }

        "PATCH /api/projects/{id}/members returns 422 for a user outside the namespace, and points to the guest invitation" {
            val id = createProject(newNamespace("project-outsider-ns"), "Closed")
            val outsider = userService.resolveOrCreateByExternalId("project-outsider-${UUID.randomUUID()}@example.com")

            // MockMvc does not render the error page: the message is read from the exception, not from the body.
            val message = mockMvc.perform(
                patch("/api/projects/$id/members")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""[{"userId":"${outsider.id}","role":"MEMBER"}]"""),
            )
                .andExpect(status().`is`(422))
                .andReturn().resolvedException?.message.orEmpty()

            message.contains("guest") shouldBe true
        }

        "PATCH /api/projects/{id}/members returns 400 for a duplicated user" {
            val id = createProject(newNamespace("project-dup-members-ns"), "Dup")
            val user = UUID.randomUUID()

            mockMvc.perform(
                patch("/api/projects/$id/members")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""[{"userId":"$user","role":"MEMBER"},{"userId":"$user","role":"ADMIN"}]"""),
            ).andExpect(status().isBadRequest)
        }

        "PATCH /api/projects/{id}/members ignores the entry of the caller" {
            val id = createProject(newNamespace("project-self-ns"), "Self")
            val caller = userService.getCurrentUser()

            mockMvc.perform(
                patch("/api/projects/$id/members")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""[{"userId":"${caller.id}"}]"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[0].role").value("ADMIN"))
        }

        // -------------------------------------------------------------------------
        // POST /api/projects/{id}/guests and GET /guest-candidates
        // -------------------------------------------------------------------------

        "POST /api/projects/{id}/guests returns 400 without the risk acknowledgement" {
            val id = createProject(newNamespace("project-guest-ack-ns"), "Guests")
            val guest = userService.resolveOrCreateByExternalId("project-guest-${UUID.randomUUID()}@example.com")

            mockMvc.perform(
                post("/api/projects/$id/guests")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"externalId":"${guest.externalId}","acknowledgedRisk":false}"""),
            ).andExpect(status().isBadRequest)
        }

        "POST /api/projects/{id}/guests returns 400 for a blank external id" {
            val id = createProject(newNamespace("project-guest-blank-ns"), "Guests")

            mockMvc.perform(
                post("/api/projects/$id/guests")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"externalId":"  ","acknowledgedRisk":true}"""),
            ).andExpect(status().isBadRequest)
        }

        "POST /api/projects/{id}/guests returns 422 for a user that does not exist" {
            val id = createProject(newNamespace("project-guest-unknown-ns"), "Guests")

            mockMvc.perform(
                post("/api/projects/$id/guests")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"externalId":"nobody-${UUID.randomUUID()}@example.com","acknowledgedRisk":true}"""),
            ).andExpect(status().`is`(422))
        }

        "POST /api/projects/{id}/guests adds a user outside the namespace as a MEMBER, flagged as a guest" {
            val id = createProject(newNamespace("project-guest-ok-ns"), "Guests")
            val guest = userService.resolveOrCreateByExternalId("project-guest-ok-${UUID.randomUUID()}@example.com")

            mockMvc.perform(
                post("/api/projects/$id/guests")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"externalId":"${guest.externalId}","acknowledgedRisk":true}"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(2))

            val members = mockMvc.perform(get("/api/projects/$id/members")).andReturn().response.contentAsString
            members.contains(guest.id.toString()) shouldBe true
        }

        "GET /api/projects/{id}/guest-candidates answers an empty list for a query that is too short" {
            val id = createProject(newNamespace("project-candidates-ns"), "Guests")

            mockMvc.perform(get("/api/projects/$id/guest-candidates").param("query", "a"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(0))
        }
    }

    private fun newNamespace(name: String): UUID =
        namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = name)).id

    /** Creates a case in the project and returns its id. */
    private fun createCaseIn(
        namespaceId: UUID,
        projectId: UUID,
    ): UUID {
        val response =
            mockMvc.perform(
                post("/api/cases")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"namespaceId":"$namespaceId","title":"A case","projectId":"$projectId"}"""),
            )
                .andExpect(status().isCreated)
                .andReturn().response.contentAsString
        return UUID.fromString(Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(response)!!.groupValues[1])
    }

    private fun postProject(
        namespaceId: UUID,
        name: String,
        description: String?,
        visibility: String? = null,
    ) = post("/api/projects")
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            """{"namespaceId":"$namespaceId","name":"$name"${description?.let { ""","description":"$it"""" } ?: ""}${visibility?.let { ""","visibility":"$it"""" } ?: ""}}""",
        )

    private fun createPrivateProject(
        namespaceId: UUID,
        name: String,
    ): UUID = createProject(namespaceId, name, "PRIVATE")

    private fun createProject(
        namespaceId: UUID,
        name: String,
        visibility: String? = null,
    ): UUID {
        val response =
            mockMvc.perform(postProject(namespaceId, name, null, visibility))
                .andExpect(status().isCreated)
                .andReturn().response.contentAsString
        return UUID.fromString(Regex("\"id\"\\s*:\\s*\"([0-9a-f-]+)\"").find(response)!!.groupValues[1])
    }
}
