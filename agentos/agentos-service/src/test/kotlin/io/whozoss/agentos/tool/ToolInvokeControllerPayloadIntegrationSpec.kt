package io.whozoss.agentos.tool

import com.ninjasquad.springmockk.MockkBean
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * `POST /api/tools/invoke` answers a payload that does not fit the tool's input type with 400, naming the
 * property but never echoing a payload value, while a genuine tool failure stays a 200 with `success = false`.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ToolInvokeControllerPayloadIntegrationSpec : SuperAdminCallerSpec() {
    @Autowired lateinit var mockMvc: MockMvc

    @MockkBean lateinit var toolResolverService: ToolResolverService

    private val namespaceId = UUID.randomUUID()

    data class Input(
        val label: String,
        val count: Int,
    )

    private val tool =
        object : StandardTool<Input> {
            override val name = "TEST__echo"
            override val description = "echo"
            override val inputSchema = """{"type":"object"}"""
            override val version = "1.0.0"
            override val paramType: Class<Input> = Input::class.java

            override suspend fun execute(
                input: Input?,
                context: ToolContext,
            ): ToolExecutionResult =
                when {
                    input == null -> ToolExecutionResult.error("no input", errorType = "INVALID_INPUT")
                    input.count < 0 -> ToolExecutionResult.error("negative count", errorType = "BOOM")
                    else -> ToolExecutionResult.success("echo ${input.label} x${input.count}")
                }
        }

    private fun invoke(
        payload: String?,
        toolName: String = tool.name,
    ): ResultActions {
        val body =
            JsonMapper.builder().build().writeValueAsString(
                mapOf("namespaceId" to namespaceId, "toolName" to toolName, "payload" to payload),
            )
        val actions =
            mockMvc.perform(post("/api/tools/invoke").contentType(MediaType.APPLICATION_JSON).content(body))
        val result = actions.andReturn()
        return if (result.request.isAsyncStarted) mockMvc.perform(asyncDispatch(result)) else actions
    }

    private fun assertRejected(
        payload: String,
        expectedMessagePart: String,
        secret: String? = null,
    ) {
        val result = invoke(payload).andExpect(status().isBadRequest).andReturn()
        val message = result.resolvedException?.message.orEmpty()
        message shouldContain "TEST__echo"
        message shouldContain expectedMessagePart
        secret?.let {
            message shouldNotContain it
            result.response.contentAsString shouldNotContain it
        }
        message shouldNotContain "Exception"
        message shouldNotContain "\tat "
    }

    init {
        beforeEach {
            every { toolResolverService.resolveToolsForRun(any(), any(), any(), any()) } returns
                ToolResolution(tools = listOf(tool), failedIntegrations = emptyList())
        }

        "an empty object payload is a 400 naming a missing required property" {
            assertRejected("{}", "required property 'label'")
        }

        "a payload missing one required property is a 400 naming it" {
            assertRejected("""{"label":"hush-secret"}""", "property 'count' is missing", secret = "hush-secret")
        }

        "a payload of the wrong type is a 400 naming the property, without its value" {
            assertRejected("""{"label":"x","count":"hush-secret"}""", "property 'count'", secret = "hush-secret")
        }

        "a payload with an unknown property is a 400 naming it, without its value" {
            assertRejected("""{"label":"x","count":1,"extra":"hush-secret"}""", "unknown property 'extra'", secret = "hush-secret")
        }

        "a malformed JSON payload is a 400 saying the payload is invalid, without a fragment of it" {
            assertRejected("""{"label":"hush-secret""", "not valid JSON", secret = "hush-secret")
        }

        "a valid payload is a 200 with the tool output" {
            invoke("""{"label":"a","count":2}""")
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.output").value("echo a x2"))
        }

        "a failure the tool reports itself stays a 200 with success false" {
            invoke("""{"label":"a","count":-1}""")
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorType").value("BOOM"))
        }

        "an absent or blank payload still reaches the tool as no input" {
            for (payload in listOf(null, "")) {
                invoke(payload)
                    .andExpect(status().isOk)
                    .andExpect(jsonPath("$.errorType").value("INVALID_INPUT"))
            }
        }

        "an unknown tool is a 404" {
            val result = invoke("{}", toolName = "TEST__missing").andExpect(status().isNotFound).andReturn()
            result.resolvedException?.message shouldContain "TEST__missing"
            result.response.status shouldBe 404
        }
    }
}
