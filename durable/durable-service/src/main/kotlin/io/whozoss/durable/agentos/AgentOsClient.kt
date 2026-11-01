package io.whozoss.durable.agentos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.Watch
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The slice of the AgentOS API coday-durable uses: the scheduled prompt that triggers a watch.
 * AgentOS keeps the schedule (MINUTE interval unit); coday-durable never schedules anything itself.
 */
interface AgentOsScheduler {
    /** Creates or updates the watch's ScheduledPrompt and returns its id. */
    fun upsert(watch: Watch, enabled: Boolean): String

    fun setEnabled(watch: Watch, enabled: Boolean)

    fun delete(watch: Watch)
}

@Component
class AgentOsClient(
    properties: DurableProperties,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) : AgentOsScheduler {
    private val props = properties.agentos

    private val rest: RestClient by lazy {
        val builder = RestClient.builder().baseUrl(props.url.trimEnd('/'))
        if (props.bearerToken.isNotBlank()) builder.defaultHeader("Authorization", "Bearer ${props.bearerToken}")
        builder.build()
    }

    private fun RestClient.RequestHeadersSpec<*>.asOwner(watch: Watch): RestClient.RequestHeadersSpec<*> = apply {
        if (!watch.owner.isNullOrBlank()) header(props.userHeader, watch.owner)
    }

    override fun upsert(watch: Watch, enabled: Boolean): String {
        val agentConfigId = watch.agentConfigId?.takeIf { it.isNotBlank() } ?: props.agentConfigId
        require(agentConfigId.isNotBlank()) {
            "No coday-durable agent configured: set DURABLE_AGENTOS_AGENT_CONFIG_ID or the watch's agentConfigId"
        }
        val existing = watch.scheduledPromptId
        val body = scheduledPrompt(watch, agentConfigId, enabled)
        val saved = if (existing == null) {
            // User x namespace scope: only the owner gets a Case per run.
            body.put("userId", me(watch))
            rest.post().uri("/api/scheduled-prompts").contentType(MediaType.APPLICATION_JSON).body(body)
                .asOwner(watch).retrieve().body(JsonNode::class.java)
        } else {
            val current = rest.get().uri("/api/scheduled-prompts/{id}", existing).asOwner(watch)
                .retrieve().body(JsonNode::class.java) as? ObjectNode ?: error("ScheduledPrompt $existing not found")
            // PUT keeps namespaceId / userId / agentConfigId immutable: send them back as they are.
            listOf("namespaceId", "userId", "agentConfigId").forEach { body.set<JsonNode>(it, current.path(it)) }
            rest.put().uri("/api/scheduled-prompts/{id}", existing).contentType(MediaType.APPLICATION_JSON).body(body)
                .asOwner(watch).retrieve().body(JsonNode::class.java)
        }
        return saved?.path("id")?.asText()?.takeIf { it.isNotBlank() } ?: error("AgentOS returned no ScheduledPrompt id")
    }

    override fun setEnabled(watch: Watch, enabled: Boolean) {
        val id = watch.scheduledPromptId ?: return
        rest.patch().uri("/api/scheduled-prompts/{id}/{action}", id, if (enabled) "enable" else "disable")
            .asOwner(watch).retrieve().toBodilessEntity()
    }

    override fun delete(watch: Watch) {
        val id = watch.scheduledPromptId ?: return
        rest.delete().uri("/api/scheduled-prompts/{id}", id).asOwner(watch).retrieve().toBodilessEntity()
    }

    private fun me(watch: Watch): String =
        rest.get().uri("/api/users/me").asOwner(watch).retrieve().body(JsonNode::class.java)
            ?.path("id")?.asText()?.takeIf { it.isNotBlank() } ?: error("AgentOS /api/users/me returned no id")

    private fun scheduledPrompt(watch: Watch, agentConfigId: String, enabled: Boolean): ObjectNode =
        mapper.createObjectNode().apply {
            put("namespaceId", watch.namespaceId)
            put("agentConfigId", agentConfigId)
            put("name", "coday-durable · ${watch.name}")
            put("description", "Datadog log sweep of dashboard ${watch.dashboard.dashboardId} (managed by coday-durable)")
            put("promptContent", sweepPrompt(watch))
            putObject("recurrence").apply {
                put("unit", "MINUTE")
                put("every", watch.schedule.everyMinutes)
                put("timeUtc", "00:00")
                putArray("days").apply { watch.schedule.days.forEach { add(it.name) } }
            }
            putObject("planning").apply {
                put("startDate", LocalDate.now(clock.withZone(ZoneOffset.UTC)).toString())
                put("endType", "NEVER")
            }
            put("enabled", enabled)
            putObject("externalMetadata").put("codayDurableWatchId", watch.id)
        }

    companion object {
        /** The opening message of every scheduled run: the agent's instructions do the rest. */
        fun sweepPrompt(watch: Watch): String =
            "Run the coday-durable log sweep for watch ${watch.id} (\"${watch.name}\"): call run_log_sweep with " +
                "this watchId, handle every required action it returns, then call complete_sweep."
    }
}
