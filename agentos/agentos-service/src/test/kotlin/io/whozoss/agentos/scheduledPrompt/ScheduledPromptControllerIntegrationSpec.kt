package io.whozoss.agentos.scheduledPrompt

import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.security.SuperAdminCallerSpec
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ScheduledPromptControllerIntegrationSpec : SuperAdminCallerSpec() {

    @Autowired lateinit var mockMvc: MockMvc

    private val namespaceId = UUID.randomUUID()
    private val agentConfigId = UUID.randomUUID()

    private val validPayload
        get() = """
            {
                "namespaceId": "$namespaceId",
                "agentConfigId": "$agentConfigId",
                "promptContent": "Hello from the scheduled prompt",
                "name": "daily-digest",
                "recurrence": {
                    "unit": "WEEK",
                    "days": [],
                    "timeUtc": "08:00"
                },
                "planning": {
                    "startDate": "2026-01-01",
                    "endType": "NEVER"
                },
                "enabled": true
            }
        """.trimIndent()

    private fun postSp(body: String = validPayload) =
        post("/api/scheduled-prompts")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body)

    init {
        // -------------------------------------------------------------------------
        // Bean Validation — top-level required fields
        // -------------------------------------------------------------------------

        "POST with blank name returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "agentConfigId": "$agentConfigId",
                    "promptContent": "Hello",
                    "name": "",
                    "recurrence": {"unit": "WEEK", "timeUtc": "08:00"},
                    "planning": {"startDate": "2026-01-01", "endType": "NEVER"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        "POST with missing agentConfigId returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "promptContent": "Hello",
                    "name": "my-prompt",
                    "recurrence": {"unit": "WEEK", "timeUtc": "08:00"},
                    "planning": {"startDate": "2026-01-01", "endType": "NEVER"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        "POST with blank promptContent returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "agentConfigId": "$agentConfigId",
                    "promptContent": "",
                    "name": "my-prompt",
                    "recurrence": {"unit": "WEEK", "timeUtc": "08:00"},
                    "planning": {"startDate": "2026-01-01", "endType": "NEVER"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        "POST with missing recurrence returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "agentConfigId": "$agentConfigId",
                    "promptContent": "Hello",
                    "name": "my-prompt",
                    "planning": {"startDate": "2026-01-01", "endType": "NEVER"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        "POST with missing planning returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "agentConfigId": "$agentConfigId",
                    "promptContent": "Hello",
                    "name": "my-prompt",
                    "recurrence": {"unit": "WEEK", "timeUtc": "08:00"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        // -------------------------------------------------------------------------
        // Bean Validation — recurrence nested fields
        // -------------------------------------------------------------------------

        "POST with missing unit in recurrence returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "agentConfigId": "$agentConfigId",
                    "promptContent": "Hello",
                    "name": "my-prompt",
                    "recurrence": {"timeUtc": "08:00"},
                    "planning": {"startDate": "2026-01-01", "endType": "NEVER"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        "POST with invalid unit in recurrence returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "agentConfigId": "$agentConfigId",
                    "promptContent": "Hello",
                    "name": "my-prompt",
                    "recurrence": {"unit": "YEAR", "timeUtc": "08:00"},
                    "planning": {"startDate": "2026-01-01", "endType": "NEVER"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        "POST with invalid timeUtc format returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "agentConfigId": "$agentConfigId",
                    "promptContent": "Hello",
                    "name": "my-prompt",
                    "recurrence": {"unit": "WEEK", "timeUtc": "9:00"},
                    "planning": {"startDate": "2026-01-01", "endType": "NEVER"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        // interval (#1935): cross-field validation runs on the real HTTP path
        "POST with a MINUTE interval of 60 returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "agentConfigId": "$agentConfigId",
                    "promptContent": "Hello",
                    "name": "my-prompt",
                    "recurrence": {"unit": "MINUTE", "interval": 60, "timeUtc": "08:00"},
                    "planning": {"startDate": "2026-01-01", "endType": "NEVER"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        "POST with an interval other than 1 on a WEEK recurrence returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "agentConfigId": "$agentConfigId",
                    "promptContent": "Hello",
                    "name": "my-prompt",
                    "recurrence": {"unit": "WEEK", "interval": 2, "timeUtc": "08:00"},
                    "planning": {"startDate": "2026-01-01", "endType": "NEVER"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        // -------------------------------------------------------------------------
        // Bean Validation — planning nested fields
        // -------------------------------------------------------------------------

        "POST with missing startDate in planning returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "agentConfigId": "$agentConfigId",
                    "promptContent": "Hello",
                    "name": "my-prompt",
                    "recurrence": {"unit": "WEEK", "timeUtc": "08:00"},
                    "planning": {"endType": "NEVER"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        "POST with missing endType in planning returns 400" {
            mockMvc.perform(postSp(body = """
                {
                    "namespaceId": "$namespaceId",
                    "agentConfigId": "$agentConfigId",
                    "promptContent": "Hello",
                    "name": "my-prompt",
                    "recurrence": {"unit": "WEEK", "timeUtc": "08:00"},
                    "planning": {"startDate": "2026-01-01"}
                }
            """.trimIndent()))
                .andExpect(status().isBadRequest)
        }

        // -------------------------------------------------------------------------
        // PUT — validation
        // -------------------------------------------------------------------------

        "PUT with blank name returns 400" {
            mockMvc.perform(
                put("/api/scheduled-prompts/${UUID.randomUUID()}")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {
                            "agentConfigId": "$agentConfigId",
                            "promptContent": "Hello",
                            "name": "",
                            "recurrence": {"unit": "WEEK", "timeUtc": "08:00"},
                            "planning": {"startDate": "2026-01-01", "endType": "NEVER"}
                        }
                    """.trimIndent()),
            ).andExpect(status().isBadRequest)
        }

        // -------------------------------------------------------------------------
        // search endpoint
        // -------------------------------------------------------------------------

        "POST /search with valid body returns 200" {
            mockMvc.perform(
                post("/api/scheduled-prompts/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"namespaceId": "$namespaceId"}"""),
            ).andExpect(status().isOk)
        }

        "POST /search with null scope (platform) returns 200" {
            mockMvc.perform(
                post("/api/scheduled-prompts/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{}"""),
            ).andExpect(status().isOk)
        }

        // -------------------------------------------------------------------------
        // effective endpoint
        // -------------------------------------------------------------------------

        "POST /effective without namespaceId or namespaceExternalId returns 400" {
            mockMvc.perform(
                post("/api/scheduled-prompts/effective")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{}"""),
            ).andExpect(status().isBadRequest)
        }

        // -------------------------------------------------------------------------
        // enable / disable and delete — 404 on unknown id
        // -------------------------------------------------------------------------

        "PATCH /enable on non-existent id returns 404" {
            mockMvc.perform(patch("/api/scheduled-prompts/${UUID.randomUUID()}/enable"))
                .andExpect(status().isNotFound)
        }

        "PATCH /disable on non-existent id returns 404" {
            mockMvc.perform(patch("/api/scheduled-prompts/${UUID.randomUUID()}/disable"))
                .andExpect(status().isNotFound)
        }

        "DELETE on non-existent id returns 404" {
            mockMvc.perform(delete("/api/scheduled-prompts/${UUID.randomUUID()}"))
                .andExpect(status().isNotFound)
        }

        // -------------------------------------------------------------------------
        // by-ids
        // -------------------------------------------------------------------------

        "POST /by-ids with valid body returns 200" {
            mockMvc.perform(
                post("/api/scheduled-prompts/by-ids")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"ids": []}"""),
            ).andExpect(status().isOk)
        }
    }
}
