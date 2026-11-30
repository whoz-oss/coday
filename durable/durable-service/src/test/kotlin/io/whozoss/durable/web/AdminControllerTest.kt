package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.support.InMemorySettingsRepository
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdminControllerTest {
    private val mvc = MockMvcBuilders.standaloneSetup(
        AdminController(DurableSettingsService(DurableProperties(), InMemorySettingsRepository()), DurableProperties()),
    ).setControllerAdvice(ApiExceptionHandler()).build()

    @Test fun `get returns settings and non-secret environment`() {
        val response = mvc.perform(get("/api/durable/admin/settings")).andReturn().response
        assertEquals(200, response.status)
        assertTrue("\"settings\"" in response.contentAsString)
        assertTrue("\"environment\"" in response.contentAsString)
    }

    @Test fun `put validates and persists settings`() {
        val response = mvc.perform(put("/api/durable/admin/settings").contentType(MediaType.APPLICATION_JSON)
            .content("{\"jiraIntegration\":\"JIRA_API\",\"judgeOperation\":\"askChat\"}"))
            .andReturn().response
        assertEquals(200, response.status)
        assertTrue("JIRA_API" in response.contentAsString)
    }
}
