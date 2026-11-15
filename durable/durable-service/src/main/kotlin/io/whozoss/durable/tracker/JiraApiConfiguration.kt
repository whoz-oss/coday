package io.whozoss.durable.tracker

import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import mu.KLogging
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Jira REST v3 through an HTTP_API integration, or the Atlassian MCP server (`durable.jira.mode`). */
@Configuration
class JiraApiConfiguration {
    @Bean
    fun jiraApi(properties: DurableProperties, tools: AppTools): JiraApi {
        val jira = properties.jira
        require(jira.mode.trim().lowercase() in MODES) { "durable.jira.mode must be rest or mcp, got '${jira.mode}'" }
        return if (jira.mcp) {
            logger.info { "[Durable] Jira through the Atlassian MCP server, AgentOS integration ${jira.integrationName}" }
            McpJiraApi(jira, tools)
        } else {
            logger.info { "[Durable] Jira through the REST API v3, AgentOS HTTP_API integration ${jira.integrationName}" }
            RestJiraApi(jira, tools)
        }
    }

    companion object : KLogging() {
        private val MODES = setOf("rest", "mcp")
    }
}
