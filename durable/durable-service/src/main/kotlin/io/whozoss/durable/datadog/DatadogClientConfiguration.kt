package io.whozoss.durable.datadog

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.agentos.AppConnections
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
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
    ): DatadogClient =
        if (properties.datadog.useApi) {
            logger.info { "[Durable] Datadog through the REST API (${properties.datadog.baseUrl})" }
            HttpDatadogClient(properties, mapper)
        } else {
            logger.info { "[Durable] Datadog through AgentOS, integration ${properties.datadog.integration}" }
            McpDatadogClient(properties, tools, connections, mapper)
        }

    companion object : KLogging()
}
