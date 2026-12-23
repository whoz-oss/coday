package io.whozoss.agentos.agentConfig

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.security.SuperAdminCallerSpec
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

/**
 * MVC-layer test for [AgentConfigController] — verifies that Bean Validation is
 * triggered by the Spring MVC dispatcher on create and update endpoints.
 *
 * Uses a full Spring Boot context (webEnvironment = MOCK) with the "test" profile
 * so that the dispatcher, message converters, and validation are all active.
 * The "test" profile enables in-memory persistence so no external services are needed.
 *
 * These tests complement [AgentConfigControllerSpec], which exercises the controller
 * logic directly without a Spring context (and therefore cannot test @Valid activation).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class AgentConfigControllerIntegrationSpec : SuperAdminCallerSpec() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var agentConfigService: AgentConfigService

    @Autowired
    lateinit var agentConfigRepository: AgentConfigRepository

    @Autowired
    lateinit var aiProviderService: AiProviderService

    @Autowired
    lateinit var aiModelService: AiModelService

    private val namespaceId = UUID.randomUUID()

    /** `getDefinition` is a suspend handler: its response is produced by the async dispatch. */
    private fun getDefinition(id: UUID): ResultActions {
        val actions = mockMvc.perform(get("/api/agent-configs/$id/definition"))
        val result = actions.andReturn()
        return if (result.request.isAsyncStarted) mockMvc.perform(asyncDispatch(result)) else actions
    }

    init {
        "timeout override survives persistence and PUT null or omission restores inheritance" {
            val created =
                mockMvc
                    .perform(
                        post("/api/agent-configs")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                """{"namespaceId":"$namespaceId","name":"timeout-agent","modelName":"BIG","delegationTimeoutSeconds":3600}""",
                            ),
                    ).andExpect(status().isCreated)
                    .andExpect(jsonPath("$.delegationTimeoutSeconds").value(3600))
                    .andReturn()
                    .response.contentAsString
            val id =
                tools.jackson.module.kotlin
                    .jacksonObjectMapper()
                    .readTree(created)["id"]
                    .asText()
            mockMvc
                .perform(get("/api/agent-configs/$id"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.delegationTimeoutSeconds").value(3600))
            for (reset in listOf(
                """{"name":"timeout-agent","modelName":"BIG","delegationTimeoutSeconds":null}""",
                """{"name":"timeout-agent","modelName":"BIG"}""",
            )) {
                mockMvc
                    .perform(
                        put("/api/agent-configs/$id")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{"name":"timeout-agent","modelName":"BIG","delegationTimeoutSeconds":1200}"""),
                    ).andExpect(status().isOk)
                    .andExpect(jsonPath("$.delegationTimeoutSeconds").value(1200))
                mockMvc
                    .perform(put("/api/agent-configs/$id").contentType(MediaType.APPLICATION_JSON).content(reset))
                    .andExpect(status().isOk)
                    .andExpect(jsonPath("$.delegationTimeoutSeconds").doesNotExist())
                agentConfigService.findById(UUID.fromString(id))!!.delegationTimeoutSeconds shouldBe null
            }
            for (invalid in listOf("0", "-1", "2147483648")) {
                mockMvc
                    .perform(
                        post("/api/agent-configs")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                """{"namespaceId":"$namespaceId","name":"invalid-timeout","modelName":"BIG","delegationTimeoutSeconds":$invalid}""",
                            ),
                    ).andExpect(status().isBadRequest)
                mockMvc
                    .perform(
                        put("/api/agent-configs/$id")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{"name":"timeout-agent","modelName":"BIG","delegationTimeoutSeconds":$invalid}"""),
                    ).andExpect(status().isBadRequest)
            }
        }

        "delegation models survive creation update and read" {
            val created =
                mockMvc
                    .perform(
                        post("/api/agent-configs")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                """{"namespaceId":"$namespaceId","name":"delegator-models","modelName":"BIG","delegationModels":[" small "," ","Large"]}""",
                            ),
                    ).andExpect(status().isCreated)
                    .andExpect(jsonPath("$.delegationModels[0]").value("small"))
                    .andExpect(jsonPath("$.delegationModels[1]").value("Large"))
                    .andReturn()
                    .response.contentAsString
            val id = jacksonObjectMapper().readTree(created)["id"].asString()
            mockMvc
                .perform(
                    put("/api/agent-configs/$id")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{"name":"delegator-models","modelName":"BIG","delegationModels":["other"]}"""),
                ).andExpect(status().isOk)
                .andExpect(jsonPath("$.delegationModels[0]").value("other"))
            mockMvc
                .perform(get("/api/agent-configs/$id"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.delegationModels[0]").value("other"))
        }

        "defaults endpoint exposes the configured timeout" {
            mockMvc
                .perform(get("/api/agent-configs/defaults"))
                .andExpect(status().isOk)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.delegationTimeoutSeconds").value(600))
        }

        // -------------------------------------------------------------------------
        // POST /api/agent-configs — create
        // -------------------------------------------------------------------------

        "POST /api/agent-configs with blank name returns 400" {
            mockMvc
                .perform(
                    post("/api/agent-configs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "namespaceId": "$namespaceId", "name": "" }"""),
                ).andExpect(status().isBadRequest)
        }

        "POST /api/agent-configs with valid minimal payload returns 201" {
            mockMvc
                .perform(
                    post("/api/agent-configs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "namespaceId": "$namespaceId", "name": "my-agent", "modelName": "BIG" }"""),
                ).andExpect(status().isCreated)
        }

        "POST /api/agent-configs without modelName returns 400" {
            mockMvc
                .perform(
                    post("/api/agent-configs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "namespaceId": "$namespaceId", "name": "no-model" }"""),
                ).andExpect(status().isBadRequest)
        }

        "POST /api/agent-configs with a blank modelName returns 400" {
            for (blank in listOf("", "   ")) {
                mockMvc
                    .perform(
                        post("/api/agent-configs")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{ "namespaceId": "$namespaceId", "name": "blank-model", "modelName": "$blank" }"""),
                    ).andExpect(status().isBadRequest)
            }
        }

        "POST /api/agent-configs with all fields returns 201" {
            mockMvc
                .perform(
                    post("/api/agent-configs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            """
                            {
                                "namespaceId": "$namespaceId",
                                "name": "full-agent",
                                "description": "A fully configured agent",
                                "instructions": "You are a helpful assistant.",
                                "modelName": "BIG"
                            }
                            """.trimIndent(),
                        ),
                ).andExpect(status().isCreated)
        }

        "POST /api/agent-configs without advancedExecution defaults to false" {
            mockMvc
                .perform(
                    post("/api/agent-configs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "namespaceId": "$namespaceId", "name": "no-advanced", "modelName": "BIG" }"""),
                ).andExpect(status().isCreated)
                .andExpect(jsonPath("$.advancedExecution").doesNotExist())
        }

        "POST /api/agent-configs with advancedExecution=true returns true" {
            mockMvc
                .perform(
                    post("/api/agent-configs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            """{ "namespaceId": "$namespaceId", "name": "advanced-agent", "modelName": "BIG", "advancedExecution": true }""",
                        ),
                ).andExpect(status().isCreated)
                .andExpect(jsonPath("$.advancedExecution").value(true))
        }

        "POST /api/agent-configs with executionMode=ADVANCED only also returns advancedExecution=true" {
            mockMvc
                .perform(
                    post("/api/agent-configs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            """{ "namespaceId": "$namespaceId", "name": "advanced-by-mode", "modelName": "BIG", "executionMode": "ADVANCED" }""",
                        ),
                ).andExpect(status().isCreated)
                .andExpect(jsonPath("$.executionMode").value("ADVANCED"))
                .andExpect(jsonPath("$.advancedExecution").value(true))
        }

        // -------------------------------------------------------------------------
        // PUT /api/agent-configs/{id} — update
        // -------------------------------------------------------------------------

        "PUT /api/agent-configs/{id} with blank name returns 400" {
            val id = UUID.randomUUID()

            mockMvc
                .perform(
                    put("/api/agent-configs/$id")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "id": "$id", "namespaceId": "$namespaceId", "name": "" }"""),
                ).andExpect(status().isBadRequest)
        }

        "PUT /api/agent-configs/{id} without modelName returns 400, even for an agent stored without one" {
            val legacy =
                agentConfigService.create(
                    AgentConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "legacy-without-model",
                    ),
                )

            // Still readable as stored: the rule refuses a write, it does not hide old agents.
            mockMvc.perform(get("/api/agent-configs/${legacy.id}")).andExpect(status().isOk)

            mockMvc
                .perform(
                    put("/api/agent-configs/${legacy.id}")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "name": "legacy-without-model" }"""),
                ).andExpect(status().isBadRequest)
        }

        "PUT /api/agent-configs/{id} with valid payload returns 200" {
            val created =
                agentConfigService.create(
                    AgentConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "initial-agent",
                    ),
                )

            mockMvc
                .perform(
                    put("/api/agent-configs/${created.id}")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            """
                            {
                                "id": "${created.id}",
                                "namespaceId": "$namespaceId",
                                "name": "updated-agent",
                                "modelName": "SMALL"
                            }
                            """.trimIndent(),
                        ),
                ).andExpect(status().isOk)
        }

        // -------------------------------------------------------------------------
        // Agent name rule (WZ-36434): A-Z a-z 0-9 - _ only, legacy names kept on unchanged update
        // -------------------------------------------------------------------------

        "POST /api/agent-configs with a name containing a space returns 400 and persists nothing" {
            mockMvc
                .perform(
                    post("/api/agent-configs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "namespaceId": "$namespaceId", "name": "my agent", "modelName": "BIG" }"""),
                ).andExpect(status().isBadRequest)

            agentConfigService.findByNamespace(namespaceId).none { it.name == "my agent" } shouldBe true
        }

        "PUT /api/agent-configs/{id} renaming to a name with a special character returns 400 and keeps the name" {
            val created =
                agentConfigService.create(
                    AgentConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "rename-target",
                        modelName = "BIG",
                    ),
                )

            mockMvc
                .perform(
                    put("/api/agent-configs/${created.id}")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "name": "agent!", "modelName": "BIG" }"""),
                ).andExpect(status().isBadRequest)

            agentConfigService.findById(created.id)!!.name shouldBe "rename-target"
        }

        "PUT /api/agent-configs/{id} keeps a legacy non-compliant name editable when the name is unchanged" {
            val legacy =
                agentConfigRepository.save(
                    AgentConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "Legacy Agent",
                        modelName = "BIG",
                    ),
                )

            mockMvc
                .perform(
                    put("/api/agent-configs/${legacy.id}")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "name": "Legacy Agent", "modelName": "SMALL" }"""),
                ).andExpect(status().isOk)
                .andExpect(jsonPath("$.name").value("Legacy Agent"))
                .andExpect(jsonPath("$.modelName").value("SMALL"))
        }

        // -------------------------------------------------------------------------
        // GET /api/agent-configs/platform
        // -------------------------------------------------------------------------

        "GET /api/agent-configs/platform returns only enabled platform agents by default" {
            agentConfigService.create(
                AgentConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = null,
                    name = "enabled-platform",
                    enabled = true,
                ),
            )
            agentConfigService.create(
                AgentConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = null,
                    name = "disabled-platform",
                    enabled = false,
                ),
            )

            mockMvc
                .perform(get("/api/agent-configs/platform"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(1)))
                .andExpect(jsonPath("$[0].name").value("enabled-platform"))
        }

        "GET /api/agent-configs/platform?withDisabled=true returns disabled platform agents" {
            // The DB is shared across tests in this spec — do not assert on total count.
            // Instead verify that a disabled agent created here is present in the response.
            val disabledName = "platform-disabled-${UUID.randomUUID()}"
            agentConfigService.create(
                AgentConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = null,
                    name = disabledName,
                    enabled = false,
                ),
            )

            mockMvc
                .perform(get("/api/agent-configs/platform").param("withDisabled", "true"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[?(@.name == '$disabledName')]", org.hamcrest.Matchers.hasSize<Any>(1)))
        }

        // -------------------------------------------------------------------------
        // GET /api/agent-configs/by-parentId/{namespaceId}
        // -------------------------------------------------------------------------

        "GET /api/agent-configs/by-parentId/{namespaceId} returns configs for a super-admin caller" {
            val listNamespaceId = UUID.randomUUID()
            agentConfigService.create(
                AgentConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = listNamespaceId,
                    name = "agent-a",
                ),
            )
            agentConfigService.create(
                AgentConfig(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = listNamespaceId,
                    name = "agent-b",
                ),
            )

            // The response includes namespace agents UNION platform agents — assert on presence
            // of the two namespace-scoped agents rather than total count, since platform agents
            // created by other tests in this spec also appear in the result.
            mockMvc
                .perform(get("/api/agent-configs/by-parentId/$listNamespaceId"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[?(@.name == 'agent-a')]", org.hamcrest.Matchers.hasSize<Any>(1)))
                .andExpect(jsonPath("$[?(@.name == 'agent-b')]", org.hamcrest.Matchers.hasSize<Any>(1)))
        }

        // -------------------------------------------------------------------------
        // GET /api/agent-configs/{id} — happy path
        // -------------------------------------------------------------------------

        "GET /api/agent-configs/{id} returns 200 with payload for super-admin caller" {
            val created =
                agentConfigService.create(
                    AgentConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "fetched-agent",
                        description = "loaded by id",
                    ),
                )

            mockMvc
                .perform(get("/api/agent-configs/${created.id}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.id").value(created.id.toString()))
                .andExpect(jsonPath("$.name").value("fetched-agent"))
                .andExpect(jsonPath("$.description").value("loaded by id"))
        }

        // -------------------------------------------------------------------------
        // DELETE /api/agent-configs/{id} — happy path
        // -------------------------------------------------------------------------

        "DELETE /api/agent-configs/{id} returns 204 when entity exists" {
            val created =
                agentConfigService.create(
                    AgentConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "to-be-deleted",
                    ),
                )

            mockMvc
                .perform(delete("/api/agent-configs/${created.id}"))
                .andExpect(status().isNoContent)
        }

        // -------------------------------------------------------------------------
        // POST /api/agent-configs/by-ids — batch authorization (story 5-3)
        // -------------------------------------------------------------------------

        "POST /api/agent-configs/by-ids returns matching entities for super-admin (admin bypass)" {
            // The "test" profile resolves the caller to a super-admin (bootstrap
            // disabled, but the test fixture identity is admin). The new
            // implementation short-circuits permissionService.filterVisibleIds
            // for admins and returns all entities matching the requested ids.
            // Subset-filtering for non-admins is covered by the UnitSpec
            // (AgentConfigControllerUnitSpec) which mocks PermissionService directly.
            val a =
                agentConfigService.create(
                    AgentConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "byid-a",
                    ),
                )
            val b =
                agentConfigService.create(
                    AgentConfig(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "byid-b",
                    ),
                )

            mockMvc
                .perform(
                    post("/api/agent-configs/by-ids")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "ids": ["${a.id}", "${b.id}"] }"""),
                ).andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(2)))
        }

        "POST /api/agent-configs/by-ids with empty array returns 200 with empty list" {
            mockMvc
                .perform(
                    post("/api/agent-configs/by-ids")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "ids": [] }"""),
                ).andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(0)))
        }

        // -------------------------------------------------------------------------
        // POST /api/agent-configs/search
        // -------------------------------------------------------------------------

        "POST /api/agent-configs/search with blank namespaceId returns 400" {
            mockMvc
                .perform(
                    post("/api/agent-configs/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "namespaceId": "", "userExternalId": "alice@example.com" }"""),
                ).andExpect(status().isBadRequest)
        }

        "POST /api/agent-configs/search with blank userExternalId returns 400" {
            mockMvc
                .perform(
                    post("/api/agent-configs/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "namespaceId": "242c4c1b-a41f-4a90-9613-e13b2a51c377", "userExternalId": "" }"""),
                ).andExpect(status().isBadRequest)
        }

        "GET /api/agent-configs/{id}/definition returns 422 with the descriptive message when no model resolves" {
            val nsId = UUID.randomUUID()
            val agent =
                agentConfigService.create(
                    AgentConfig(metadata = EntityMetadata(), namespaceId = nsId, name = "modelless", modelName = "NOPE"),
                )

            val result = getDefinition(agent.id).andExpect(status().isUnprocessableEntity).andReturn()

            result.resolvedException?.message.orEmpty().let {
                it shouldContain "AgentConfig 'modelless' could not resolve an AiModel"
                it shouldContain "modelName=NOPE"
                it shouldContain "namespace=$nsId"
            }
        }

        "GET /api/agent-configs/{id}/definition returns 200 when the model resolves" {
            val nsId = UUID.randomUUID()
            val provider =
                aiProviderService.create(
                    AiProvider(metadata = EntityMetadata(), namespaceId = nsId, name = "prov-${UUID.randomUUID()}", apiType = AiApiType.Anthropic, apiKey = "k"),
                )
            aiModelService.create(
                AiModel(aiProviderId = provider.id, namespaceId = nsId, apiModelName = "m-${UUID.randomUUID()}", alias = "BIG"),
            )
            val agent =
                agentConfigService.create(
                    AgentConfig(metadata = EntityMetadata(), namespaceId = nsId, name = "modelled", modelName = "BIG"),
                )

            getDefinition(agent.id)
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.name").value("modelled"))
        }

        "POST /api/agent-configs/search with unknown user returns 404" {
            mockMvc
                .perform(
                    post("/api/agent-configs/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "namespaceId": "242c4c1b-a41f-4a90-9613-e13b2a51c377", "userExternalId": "ghost@example.com" }"""),
                ).andExpect(status().isNotFound)
        }
    }
}
