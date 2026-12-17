package io.whozoss.agentos.namespace

import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.security.SuperAdminCallerSpec
import io.whozoss.agentos.sdk.api.namespace.AdminCaseListing
import io.whozoss.agentos.sdk.entity.EntityMetadata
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
 * MVC-layer test for [NamespaceController] — verifies Bean Validation and   * security flows through the full Spring MVC dispatcher.
 *
 * Uses a full Spring Boot context (webEnvironment = MOCK) with the "test" profile
 * (in-memory persistence). The OS user is auto-promoted to super-admin on first
 * access (first-user bootstrap), so positive CRUD paths succeed without extra setup.
 *
 * These tests complement [NamespaceControllerSpec], which covers negative paths
 * (403 for non-super-admin) at the unit level.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class NamespaceControllerMvcIntegrationSpec : SuperAdminCallerSpec() {

    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var namespaceService: NamespaceService

    init {

        // -------------------------------------------------------------------------
        // POST /api/namespaces — create (Bean Validation + super-admin gate)
        // -------------------------------------------------------------------------

        "POST /api/namespaces with blank name returns 400" {
            mockMvc.perform(
                post("/api/namespaces")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "name": "" }""")
            ).andExpect(status().isBadRequest)
        }

        "POST /api/namespaces with valid name returns 201 (OS user is super-admin)" {
            mockMvc.perform(
                post("/api/namespaces")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "name": "engineering" }""")
            ).andExpect(status().isCreated)
        }

        "POST /api/namespaces with valid configPath returns 201" {
            mockMvc.perform(
                post("/api/namespaces")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "name": "coday", "configPath": "/opt/coday" }""")
            ).andExpect(status().isCreated)
        }

        "POST /api/namespaces with negative runCostThreshold returns 400" {
            mockMvc.perform(
                post("/api/namespaces")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "name": "bad-threshold", "runCostThreshold": -5.0 }""")
            ).andExpect(status().isBadRequest)
        }

        "POST /api/namespaces with zero runCostThreshold returns 201" {
            mockMvc.perform(
                post("/api/namespaces")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "name": "zero-threshold", "runCostThreshold": 0.0 }""")
            ).andExpect(status().isCreated)
        }

        "POST /api/namespaces with zero maxToolRounds returns 400" {
            mockMvc.perform(
                post("/api/namespaces")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "name": "bad-rounds", "maxToolRounds": 0 }""")
            ).andExpect(status().isBadRequest)
        }

        "POST /api/namespaces with maxToolRounds returns 201 and echoes it" {
            mockMvc.perform(
                post("/api/namespaces")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "name": "rounds-ns", "maxToolRounds": 250 }""")
            )
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.maxToolRounds").value(250))
        }

        "PUT /api/namespaces/{id} sets then clears maxToolRounds" {
            val created = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "rounds-update"),
            )

            mockMvc.perform(
                put("/api/namespaces/${created.id}")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "${created.id}", "name": "rounds-update", "maxToolRounds": 42 }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.maxToolRounds").value(42))

            mockMvc.perform(
                put("/api/namespaces/${created.id}")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "${created.id}", "name": "rounds-update" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.maxToolRounds").doesNotExist())
        }

        "POST /api/namespaces with adminCaseListing returns 201 and echoes it" {
            mockMvc.perform(
                post("/api/namespaces")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "name": "listing-ns", "adminCaseListing": "SWITCH" }""")
            )
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.adminCaseListing").value("SWITCH"))
        }

        "POST /api/namespaces with an unknown adminCaseListing returns 400" {
            mockMvc.perform(
                post("/api/namespaces")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "name": "bad-listing", "adminCaseListing": "EVERYTHING" }""")
            ).andExpect(status().isBadRequest)
        }

        "PUT /api/namespaces/{id} sets, changes, then clears adminCaseListing" {
            val created = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "listing-update"),
            )
            val url = "/api/namespaces/${created.id}"

            mockMvc.perform(
                put(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "${created.id}", "name": "listing-update", "adminCaseListing": "ALL" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.adminCaseListing").value("ALL"))

            mockMvc.perform(
                put(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "${created.id}", "name": "listing-update", "adminCaseListing": "OWN" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.adminCaseListing").value("OWN"))

            mockMvc.perform(
                put(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "${created.id}", "name": "listing-update" }""")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.adminCaseListing").doesNotExist())
        }

        "GET /api/namespaces exposes the resolved adminCaseListing: the override wins, else the platform default (OWN)" {
            val forced = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "forced-${UUID.randomUUID()}", adminCaseListing = AdminCaseListing.ALL),
            )
            val inheriting = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "inheriting-${UUID.randomUUID()}"),
            )

            mockMvc.perform(get("/api/namespaces"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[?(@.id == '${forced.id}')].adminCaseListingEffective").value("ALL"))
                .andExpect(jsonPath("$[?(@.id == '${inheriting.id}')].adminCaseListingEffective").value("OWN"))
        }

        "PUT /api/namespaces/{id} with negative runCostThreshold returns 400" {
            val created = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "threshold-update-neg"),
            )

            mockMvc.perform(
                put("/api/namespaces/${created.id}")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "${created.id}", "name": "threshold-update-neg", "runCostThreshold": -1.0 }""")
            ).andExpect(status().isBadRequest)
        }

        "POST /api/namespaces with path-traversal in configPath returns 201" {
            mockMvc.perform(
                post("/api/namespaces")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "name": "coday", "configPath": "../../etc/passwd" }""")
            ).andExpect(status().isCreated)
        }

        // NOTE: Verifying the auto-ADMIN grant via [PermissionService.listEntitiesForUser]
        // is not possible in this test class because the "test" profile uses
        // [InMemoryPermissionServiceImpl], a permissive no-op stub. The auto-grant
        // behaviour is covered exhaustively by the mocked unit tests in
        // [NamespaceControllerSpec].

        // -------------------------------------------------------------------------
        // PUT /api/namespaces/{id} — update
        // -------------------------------------------------------------------------

        "PUT /api/namespaces/{id} with blank name returns 400" {
            val id = UUID.randomUUID()

            mockMvc.perform(
                put("/api/namespaces/$id")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "$id", "name": "" }""")
            ).andExpect(status().isBadRequest)
        }

        "PUT /api/namespaces/{id} with valid payload returns 200 (super-admin bypass)" {
            val created = namespaceService.create(
                Namespace(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    name = "platform",
                )
            )

            mockMvc.perform(
                put("/api/namespaces/${created.id}")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "id": "${created.id}", "name": "platform-updated", "configPath": "/opt/platform" }""")
            ).andExpect(status().isOk)
        }

        // -------------------------------------------------------------------------
        // DELETE /api/namespaces/{id} — super-admin only + cascade
        // -------------------------------------------------------------------------

        "DELETE /api/namespaces/{id} returns 204 for super-admin" {
            val created = namespaceService.create(
                Namespace(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    name = "to-delete",
                )
            )

            mockMvc.perform(delete("/api/namespaces/${created.id}"))
                .andExpect(status().isNoContent)
        }

        "DELETE /api/namespaces/{id} returns 404 when namespace does not exist" {
            val missingId = UUID.randomUUID()
            mockMvc.perform(delete("/api/namespaces/$missingId"))
                .andExpect(status().isNotFound)
        }

        // -------------------------------------------------------------------------
        // GET /api/namespaces — listAll
        // -------------------------------------------------------------------------

        "GET /api/namespaces returns items with role=SUPER-ADMIN for the super-admin caller" {
            namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "list-probe-${UUID.randomUUID()}"),
            )

            mockMvc.perform(get("/api/namespaces"))
                .andExpect(status().isOk)
                // At least one item must be present (we just created one)
                .andExpect(jsonPath("$[0].role").value("SUPER-ADMIN"))
                // Every item returned must carry role = "SUPER-ADMIN"
                .andExpect(jsonPath("$[*].role", org.hamcrest.Matchers.everyItem(org.hamcrest.Matchers.equalTo("SUPER-ADMIN"))))
        }

        // -------------------------------------------------------------------------
        // PUT / DELETE /api/namespaces/{id}/star — single favorite namespace
        // -------------------------------------------------------------------------

        "PUT /api/namespaces/{id}/star makes the namespace the only favorite, replacing the previous one" {
            val first = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "fav-first-${UUID.randomUUID()}"),
            )
            val second = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "fav-second-${UUID.randomUUID()}"),
            )

            mockMvc.perform(put("/api/namespaces/${first.id}/star")).andExpect(status().isOk)
            mockMvc.perform(put("/api/namespaces/${second.id}/star")).andExpect(status().isOk)

            mockMvc.perform(get("/api/namespaces"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[?(@.favorite == true)].id", org.hamcrest.Matchers.contains(second.id.toString())))
        }

        "PUT /api/namespaces/{id}/star on an unknown namespace returns 404" {
            mockMvc.perform(put("/api/namespaces/${UUID.randomUUID()}/star"))
                .andExpect(status().isNotFound)
        }

        "DELETE /api/namespaces/{id}/star returns 409: a favorite is replaced, never cleared" {
            val created = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "fav-clear-${UUID.randomUUID()}"),
            )
            mockMvc.perform(put("/api/namespaces/${created.id}/star")).andExpect(status().isOk)

            mockMvc.perform(delete("/api/namespaces/${created.id}/star")).andExpect(status().isConflict)

            mockMvc.perform(get("/api/namespaces"))
                .andExpect(jsonPath("$[?(@.favorite == true)].id", org.hamcrest.Matchers.contains(created.id.toString())))
        }

        // -------------------------------------------------------------------------
        // POST /api/namespaces/by-external-ids — bulk lookup by external ids
        // -------------------------------------------------------------------------

        "POST /api/namespaces/by-external-ids returns matching namespaces" {
            val externalId1 = "fed-${UUID.randomUUID()}"
            val externalId2 = "fed-${UUID.randomUUID()}"
            namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "ext-a", externalId = externalId1)
            )
            namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "ext-b", externalId = externalId2)
            )

            mockMvc.perform(
                post("/api/namespaces/by-external-ids")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("[\"$externalId1\", \"$externalId2\"]"),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(2)))
        }

        "POST /api/namespaces/by-external-ids with empty list returns 200 with empty result" {
            mockMvc.perform(
                post("/api/namespaces/by-external-ids")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("[]"),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(0)))
        }

        "POST /api/namespaces/by-external-ids silently omits unknown external ids" {
            mockMvc.perform(
                post("/api/namespaces/by-external-ids")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("[\"does-not-exist\"]"),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(0)))
        }

        // -------------------------------------------------------------------------
        // POST /api/namespaces/by-ids — batch authorization (story 5-3)
        // -------------------------------------------------------------------------

        "POST /api/namespaces/by-ids returns matching namespaces for super-admin (admin bypass)" {
            // The "test" profile resolves the caller to a super-admin. The new
            // by-ids implementation short-circuits permissionService.filterVisibleIds
            // for admins and returns all entities matching the requested ids.
            // Subset-filtering for non-admins is covered by the UnitSpec
            // (NamespaceControllerSpec) which mocks the permission lookup directly.
            val a = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "byid-a-${UUID.randomUUID()}"),
            )
            val b = namespaceService.create(
                Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "byid-b-${UUID.randomUUID()}"),
            )

            mockMvc.perform(
                post("/api/namespaces/by-ids")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "ids": ["${a.id}", "${b.id}"] }"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(2)))
        }

        "POST /api/namespaces/by-ids with empty array returns 200 with empty list" {
            mockMvc.perform(
                post("/api/namespaces/by-ids")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{ "ids": [] }"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(0)))
        }
    }
}
