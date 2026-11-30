package io.whozoss.durable.config

import io.whozoss.durable.domain.DurableSettings
import io.whozoss.durable.support.InMemorySettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DurableSettingsServiceTest {
    @Test fun `uses durable properties until an operator saves settings`() {
        val service = DurableSettingsService(DurableProperties(jira = DurableProperties.Jira(integration = "JIRA_API")), InMemorySettingsRepository())
        assertEquals("JIRA_API", service.current().jiraIntegration)
        service.update(DurableSettings(jiraIntegration = "ATLASSIAN_JIRA"))
        assertEquals("ATLASSIAN_JIRA", service.current().jiraIntegration)
    }

    @Test fun `rejects an unsupported judge operation and invalid quota`() {
        val service = DurableSettingsService(DurableProperties(), InMemorySettingsRepository())
        assertFailsWith<IllegalArgumentException> { service.update(DurableSettings(judgeOperation = "post")) }
        assertFailsWith<IllegalArgumentException> { service.update(DurableSettings(jiraMaxResults = 0)) }
    }
}
