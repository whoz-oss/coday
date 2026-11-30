package io.whozoss.durable.tracker

import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Jira is always reached through an AgentOS HTTP_API integration. */
@Configuration
class JiraApiConfiguration {
    @Bean
    fun jiraApi(properties: DurableProperties, tools: AppTools, settings: DurableSettingsService): JiraApi =
        RestJiraApi(properties.jira, tools, settings)
}
