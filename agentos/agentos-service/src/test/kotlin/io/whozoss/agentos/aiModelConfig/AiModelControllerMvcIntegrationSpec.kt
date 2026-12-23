package io.whozoss.agentos.aiModelConfig

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.security.SuperAdminCallerSpec
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class AiModelControllerMvcIntegrationSpec : SuperAdminCallerSpec() {

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var aiModelService: AiModelService

    @Autowired lateinit var aiProviderService: AiProviderService

    private val namespaceId = UUID.randomUUID()

    private fun createParentAiProvider(
        nsId: UUID = namespaceId,
        apiType: AiApiType = AiApiType.Anthropic,
    ): AiProvider =
        aiProviderService.create(
            AiProvider(
                metadata = EntityMetadata(id = UUID.randomUUID()),
                namespaceId = nsId,
                name = "${apiType.name.lowercase()}-${UUID.randomUUID()}",
                apiType = apiType,
            ),
        )

    init {

        "POST /api/ai-models with missing aiProviderId returns 400" {
            mockMvc
                .perform(
                    post("/api/ai-models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "apiName": "claude-haiku-4-5" }"""),
                ).andExpect(status().isBadRequest)
        }

        "POST /api/ai-models with blank apiName returns 400" {
            val parent = createParentAiProvider()
            mockMvc
                .perform(
                    post("/api/ai-models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "aiProviderId": "${parent.id}", "apiModelName": "" }"""),
                ).andExpect(status().isBadRequest)
        }

        "POST /api/ai-models with valid payload returns 201" {
            val parent = createParentAiProvider()
            mockMvc
                .perform(
                    post("/api/ai-models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "aiProviderId": "${parent.id}", "apiModelName": "claude-haiku-4-5" }"""),
                ).andExpect(status().isCreated)
        }

        "POST /api/ai-models stores the reasoning effort of an OpenAI model and returns it" {
            val parent = createParentAiProvider(apiType = AiApiType.OpenAI)
            mockMvc
                .perform(
                    post("/api/ai-models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "aiProviderId": "${parent.id}", "apiModelName": "gpt-6-astra", "reasoningEffort": "XHIGH" }"""),
                ).andExpect(status().isCreated)
                .andExpect(jsonPath("$.reasoningEffort").value("XHIGH"))
        }

        "the api of a model is created, read back, and cleared by a PUT without it" {
            val parent = createParentAiProvider(apiType = AiApiType.OpenAI)
            val body = """"aiProviderId": "${parent.id}", "apiModelName": "gpt-6-astra""""
            mockMvc
                .perform(post("/api/ai-models").contentType(MediaType.APPLICATION_JSON).content("""{ $body, "api": "RESPONSES" }"""))
                .andExpect(status().isCreated)
                .andExpect(jsonPath("$.api").value("RESPONSES"))

            val id = aiModelService.findByParent(parent.id).single().id
            mockMvc
                .perform(put("/api/ai-models/$id").contentType(MediaType.APPLICATION_JSON).content("{ $body }"))
                .andExpect(status().isOk)
            aiModelService.findById(id)?.api shouldBe null
        }

        "POST /api/ai-models with an unknown reasoning effort returns 400" {
            val parent = createParentAiProvider(apiType = AiApiType.OpenAI)
            mockMvc
                .perform(
                    post("/api/ai-models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "aiProviderId": "${parent.id}", "apiModelName": "gpt-5-mini", "reasoningEffort": "minimal" }"""),
                ).andExpect(status().isBadRequest)
            aiModelService.findByParent(parent.id).shouldBeEmpty()
        }

        "POST /api/ai-models with a reasoning effort under an Anthropic provider returns 400" {
            val parent = createParentAiProvider(apiType = AiApiType.Anthropic)
            mockMvc
                .perform(
                    post("/api/ai-models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "aiProviderId": "${parent.id}", "apiModelName": "claude-opus-5-5", "reasoningEffort": "HIGH" }"""),
                ).andExpect(status().isBadRequest)
            aiModelService.findByParent(parent.id).shouldBeEmpty()
        }

        "PUT /api/ai-models/{id} with blank apiName returns 400" {
            val id = UUID.randomUUID()
            val parent = createParentAiProvider()
            mockMvc
                .perform(
                    put("/api/ai-models/$id")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{ "id": "$id", "aiProviderId": "${parent.id}", "apiModelName": "" }"""),
                ).andExpect(status().isBadRequest)
        }

        "PUT /api/ai-models/{id} with valid payload returns 200" {
            val parent = createParentAiProvider()
            val created =
                aiModelService.create(
                    AiModel(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        aiProviderId = parent.id,
                        namespaceId = namespaceId,
                        apiModelName = "gpt-4o-to-update",
                    ),
                )
            mockMvc
                .perform(
                    put("/api/ai-models/${created.id}")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            """{ "id": "${created.id}", "aiProviderId": "${parent.id}", "apiModelName": "gpt-4o-to-update", "alias": "BIG" }""",
                        ),
                ).andExpect(status().isOk)
        }

        // Secured listing through /by-parentId/{providerId}
        "GET /api/ai-models/by-parentId/{providerId} returns models for super-admin caller" {
            val parent = createParentAiProvider()
            aiModelService.create(
                AiModel(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    aiProviderId = parent.id,
                    namespaceId = namespaceId,
                    apiModelName = "claude-haiku-4-5",
                ),
            )
            aiModelService.create(
                AiModel(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    aiProviderId = parent.id,
                    namespaceId = namespaceId,
                    apiModelName = "claude-opus-4-6",
                ),
            )

            mockMvc.perform(get("/api/ai-models/by-parentId/${parent.id}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(2)))
        }

        // Secured listing through /by-namespaceId/{namespaceId}
        "GET /api/ai-models/by-namespaceId/{namespaceId} returns models in namespace" {
            val listNs = UUID.randomUUID()
            val parent = createParentAiProvider(nsId = listNs)
            aiModelService.create(
                AiModel(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    aiProviderId = parent.id,
                    namespaceId = listNs,
                    apiModelName = "gpt-4o",
                ),
            )

            mockMvc.perform(get("/api/ai-models/by-namespaceId/$listNs"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize<Any>(1)))
        }
    }
}
