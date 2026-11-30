package io.whozoss.durable.datadog

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.agentos.AppConnections
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import mu.KLogging
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration



/** coday-durable's own API keys, or the Datadog MCP integration in AgentOS (`durable.datadog.mode`). */
@Configuration
class DatadogClientConfiguration {
    @Bean
    fun datadogClient(
        properties: DurableProperties,
        tools: AppTools,
        connections: AppConnections,
        mapper: ObjectMapper,
        settings: DurableSettingsService,
    ): DatadogClient {
        logger.info { "[Durable] Datadog through AgentOS; the integration is selected at runtime from Durable settings" }
        return McpDatadogClient(properties, tools, connections, mapper, settings)
    }

    companion object : KLogging()
}
