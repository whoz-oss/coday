package io.whozoss.agentos.app

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

/** The three gates of `POST /api/apps/tool-calls`: app key, tool grant, namespace READ of the caller. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
@TestPropertySource(
    properties = [
        "agentos.apps.registrations[0].name=coday-durable",
        "agentos.apps.registrations[0].key=durable-secret",
        "agentos.apps.registrations[0].tools[0]=ATLASSIAN__createJiraIssue",
    ],
)
class AppToolCallControllerSecurityIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var permissionService: PermissionService

    @MockkBean lateinit var appToolCallService: AppToolCallService

    private val namespaceId = UUID.randomUUID()
    private val caller = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "owner@example.com")

    private fun canRead(granted: Boolean) {
        every { userService.getCurrentUser() } returns caller
        every {
            permissionService.hasPermission(caller.id.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.READ)
        } returns granted
    }

    private fun call(
        key: String?,
        tool: String = "ATLASSIAN__createJiraIssue",
        caseId: UUID? = null,
    ): ResultActions {
        val actions =
            mockMvc.perform(
                post("/api/apps/tool-calls")
                    .contentType(MediaType.APPLICATION_JSON)
                    .apply { key?.let { header(AppToolCallController.APP_KEY_HEADER, it) } }
                    .content(
                        """{ "namespaceId": "$namespaceId", "toolName": "$tool", "payload": { "summary": "boom" }""" +
                            (caseId?.let { """, "caseId": "$it" }""" } ?: " }"),
                    ),
            )
        val result = actions.andReturn()
        return if (result.request.isAsyncStarted) mockMvc.perform(asyncDispatch(result)) else actions
    }

    init {
        beforeEach {
            coEvery { appToolCallService.call(any(), any(), any(), any(), any(), any()) } returns ToolExecutionResult.success("PROJ-1")
        }

        "a granted call runs for the caller, with the payload as JSON" {
            canRead(true)

            call("durable-secret")
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.app").value("coday-durable"))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.output").value("PROJ-1"))

            coVerify(exactly = 1) {
                appToolCallService.call("coday-durable", namespaceId, caller, "ATLASSIAN__createJiraIssue", """{"summary":"boom"}""", null)
            }
        }

        "a missing or wrong app key is 401" {
            canRead(true)

            call(null).andExpect(status().isUnauthorized)
            call("guess").andExpect(status().isUnauthorized)

            coVerify(exactly = 0) { appToolCallService.call(any(), any(), any(), any(), any(), any()) }
        }

        "a tool outside the app's grant is 403" {
            canRead(true)

            call("durable-secret", tool = "GIT__git").andExpect(status().isForbidden)

            coVerify(exactly = 0) { appToolCallService.call(any(), any(), any(), any(), any(), any()) }
        }

        "a caller who cannot read the namespace is refused, even with the right key" {
            canRead(false)

            call("durable-secret").andExpect(status().isForbidden)

            coVerify(exactly = 0) { appToolCallService.call(any(), any(), any(), any(), any(), any()) }
        }

        "a case the caller cannot read is refused" {
            canRead(true)
            val caseId = UUID.randomUUID()
            every { permissionService.hasPermission(caller.id.toString(), EntityType.CASE, caseId.toString(), Action.READ) } returns false

            call("durable-secret", caseId = caseId).andExpect(status().isForbidden)

            coVerify(exactly = 0) { appToolCallService.call(any(), any(), any(), any(), any(), any()) }
        }
    }
}
