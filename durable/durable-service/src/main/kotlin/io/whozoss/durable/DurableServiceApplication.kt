package io.whozoss.durable

import io.whozoss.durable.config.DurableProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication

/**
 * coday-durable: durable, checkpointed sweeps of Datadog logs (the log queries of a Datadog
 * dashboard) that turn critical, code-fixable errors into Jira tickets and Factory bug-fix
 * workflows, and report on Slack.
 *
 * Triggered by an AgentOS ScheduledPrompt (one per watch); the agent drives the sweep through
 * the HTTP_API contract in `openapi/durable-agent-http-api.yaml`. Its own Neo4j, like Factory.
 */
@SpringBootApplication
@EnableConfigurationProperties(DurableProperties::class)
class DurableServiceApplication

fun main(args: Array<String>) {
    runApplication<DurableServiceApplication>(*args)
}
