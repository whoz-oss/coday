package io.whozoss.durable.agentos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.domain.Watch
import mu.KLogging
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The slice of the AgentOS API coday-durable uses: the scheduled prompt that triggers a watch.
 * AgentOS keeps the schedule (MINUTE interval unit); coday-durable never schedules anything itself.
 */
interface AgentOsScheduler {
    /** Creates or updates the watch's ScheduledPrompt and returns its id. */
    fun upsert(watch: Watch, enabled: Boolean): String

    fun setEnabled(watch: Watch, enabled: Boolean)

    fun delete(watch: Watch)

    /**
     * What AgentOS says of the watch's ScheduledPrompt (it, not coday-durable, decides when the next run is).
     * Null when the watch has no ScheduledPrompt, or AgentOS cannot be read: a view must never fail because of it.
     */
    fun schedule(watch: Watch): ScheduleState?

    /** The deterministic AgentOS root Case ID created/reused by the watch's ScheduledPrompt, or null when it cannot be resolved. */
    fun watchCaseId(watch: Watch): String? = null
}

/** The scheduling fields of an AgentOS ScheduledPrompt. */
data class ScheduleState(val enabled: Boolean, val nextRunAt: Instant?, val lastRunAt: Instant?)

/** A namespace the caller can read in AgentOS, to pick instead of typing its UUID. [default] is false when AgentOS does not say. */
data class AgentOsNamespaceOption(val id: String, val name: String, val default: Boolean = false)

/** An agent stored in an AgentOS namespace, to pick instead of typing its UUID. */
data class AgentOsAgentOption(
    val id: String,
    val name: String,
    val namespaceId: String? = null,
    val description: String? = null,
    val modelName: String? = null,
)

/**
 * What the cockpit forms need to offer names instead of UUIDs: the namespaces the caller can read, and the agents of one.
 * Never throws: when AgentOS cannot be read the lists are empty and the forms fall back to a text field.
 */
interface AgentOsDirectory {
    fun namespaces(owner: String?): List<AgentOsNamespaceOption>

    fun agents(namespaceId: String, owner: String?): List<AgentOsAgentOption>

    /** Lists the AI model aliases available for the Supervisor in [namespaceId] (defaults to the dedicated supervisor models). */
    fun models(namespaceId: String, owner: String?): List<String> = SUPERVISOR_MODELS

    /** Updates the `modelName` of an AgentConfig in AgentOS and returns the applied `modelName`. */
    fun updateAgentModel(namespaceId: String, agentName: String, modelName: String, owner: String?): String? = null

    companion object {
        val SUPERVISOR_MODELS: List<String> = listOf("BIGGEST_SUPERVISOR", "BIG_SUPERVISOR", "SMALL_SUPERVISOR")
    }
}

@Component
class AgentOsClient(
    properties: DurableProperties,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) : AgentOsScheduler, AgentOsDirectory {
    private val props = properties.agentos

    private val rest: RestClient by lazy {
        val builder = RestClient.builder().baseUrl(props.url.trimEnd('/'))
        if (props.bearerToken.isNotBlank()) builder.defaultHeader("Authorization", "Bearer ${props.bearerToken}")
        builder.build()
    }

    private fun RestClient.RequestHeadersSpec<*>.asOwner(watch: Watch): RestClient.RequestHeadersSpec<*> = asOwner(watch.owner)

    private fun RestClient.RequestHeadersSpec<*>.asOwner(owner: String?): RestClient.RequestHeadersSpec<*> = apply {
        if (!owner.isNullOrBlank()) header(props.userHeader, owner)
    }

    /** `GET /api/namespaces`: AgentOS answers the namespaces the caller can read (a super-admin sees every one). */
    override fun namespaces(owner: String?): List<AgentOsNamespaceOption> = try {
        rest.get().uri("/api/namespaces").asOwner(owner).retrieve().body(JsonNode::class.java).items()
            .mapNotNull { node ->
                val id = node.text("id") ?: return@mapNotNull null
                AgentOsNamespaceOption(id, node.text("name") ?: id, node.path("default").asBoolean(false))
            }
            .sortedBy { it.name.lowercase() }
    } catch (e: Exception) {
        logger.warn { "[AgentOS] namespaces not listed: ${e.message}" }
        emptyList()
    }

    /**
     * `GET /api/agent-configs/by-parentId/{namespaceId}`: the agents of a namespace the caller can read. An entry AgentOS
     * marks `source: FILESYSTEM` is left out, since a ScheduledPrompt cannot target it (AgentOS answers 422). AgentOS does
     * not send `source` on an AgentConfig today, so in practice every agent with an id and a name is kept.
     */
    override fun agents(namespaceId: String, owner: String?): List<AgentOsAgentOption> {
        if (namespaceId.isBlank()) return emptyList()
        return try {
            rest.get().uri("/api/agent-configs/by-parentId/{id}", namespaceId.trim()).asOwner(owner)
                .retrieve().body(JsonNode::class.java).items()
                .filter { !it.path("source").asText("").equals("FILESYSTEM", ignoreCase = true) }
                .mapNotNull { node ->
                    val id = node.text("id") ?: return@mapNotNull null
                    val name = node.text("name") ?: return@mapNotNull null
                    AgentOsAgentOption(id, name, node.text("namespaceId"), node.text("description"), node.text("modelName"))
                }
                .sortedBy { it.name.lowercase() }
        } catch (e: Exception) {
            logger.warn { "[AgentOS] agents of namespace $namespaceId not listed: ${e.message}" }
            emptyList()
        }
    }

    override fun models(namespaceId: String, owner: String?): List<String> {
        val standard = AgentOsDirectory.SUPERVISOR_MODELS
        if (namespaceId.isBlank()) return standard
        return try {
            val fromNamespace = runCatching {
                rest.get().uri("/api/ai-models/by-namespaceId/{id}", namespaceId.trim()).asOwner(owner)
                    .retrieve().body(JsonNode::class.java).items()
                    .mapNotNull { it.text("alias") ?: it.text("apiModelName") }
            }.getOrDefault(emptyList())
            val fromPlatform = runCatching {
                rest.get().uri("/api/ai-models/platform").asOwner(owner)
                    .retrieve().body(JsonNode::class.java).items()
                    .mapNotNull { it.text("alias") ?: it.text("apiModelName") }
            }.getOrDefault(emptyList())
            val configured = (fromNamespace + fromPlatform).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val supervisorConfigured = configured.filter { it in standard }
            if (supervisorConfigured.isNotEmpty()) {
                (standard.filter { it in supervisorConfigured } + standard).distinct()
            } else {
                standard
            }
        } catch (e: Exception) {
            logger.debug { "[AgentOS] models of namespace $namespaceId not listed: ${e.message}" }
            standard
        }
    }

    override fun updateAgentModel(namespaceId: String, agentName: String, modelName: String, owner: String?): String? {
        if (namespaceId.isBlank() || agentName.isBlank() || modelName.isBlank()) return null
        return try {
            val list = rest.get().uri("/api/agent-configs/by-parentId/{id}", namespaceId.trim()).asOwner(owner)
                .retrieve().body(JsonNode::class.java).items()
            val current = list.firstOrNull { it.text("name").equals(agentName.trim(), ignoreCase = true) } as? ObjectNode
                ?: return null
            val id = current.text("id") ?: return null
            val updated = current.deepCopy().apply { put("modelName", modelName.trim()) }
            val saved = rest.put().uri("/api/agent-configs/{id}", id)
                .contentType(MediaType.APPLICATION_JSON)
                .body(updated)
                .asOwner(owner)
                .retrieve()
                .body(JsonNode::class.java)
            saved?.text("modelName") ?: modelName.trim()
        } catch (e: Exception) {
            logger.warn { "[AgentOS] could not update modelName of agent $agentName in $namespaceId: ${e.message}" }
            null
        }
    }

    /** A non blank text field; null when absent, null or not text. */
    private fun JsonNode.text(field: String): String? =
        path(field).takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() }

    override fun upsert(watch: Watch, enabled: Boolean): String {
        val configured = settings.current()
        val agentConfigId = watch.agentConfigId?.takeIf { it.isNotBlank() }
            ?: configured.schedulerAgentConfigId.takeIf { it.isNotBlank() }
            ?: discoverDurablay(watch, configured.supervisorNamespaceId)
            ?: error("No scheduler agent is configured. Set schedulerAgentConfigId on the Durable Admin page, or deploy one unique enabled Durablay agent.")
        val body = scheduledPrompt(watch, agentConfigId, enabled)
        // The AgentOS user id, asked at most once per upsert (and only when needed).
        val userId = lazy { me(watch) }
        // A watch without id may still have a ScheduledPrompt in AgentOS (the id was lost): adopt it, a second one would be a 409.
        val existing = watch.scheduledPromptId ?: findExisting(watch, userId)
        val saved = if (existing == null) create(watch, body, userId) else update(watch, existing, body)
        return saved?.path("id")?.asText()?.takeIf { it.isNotBlank() } ?: error("AgentOS returned no ScheduledPrompt id")
    }

    private fun discoverDurablay(watch: Watch, supervisorNamespaceId: String): String? {
        val namespaces = listOf(watch.namespaceId, supervisorNamespaceId).filter { it.isNotBlank() }.distinct()
        val candidates = namespaces.flatMap { agents(it, watch.owner) }.filter { it.name.equals("Durablay", ignoreCase = true) }
        return candidates.singleOrNull()?.id
    }

    private fun create(watch: Watch, body: ObjectNode, userId: Lazy<String>): JsonNode? {
        // User x namespace scope: only the owner gets a Case per run.
        body.put("userId", userId.value)
        return try {
            post(watch, body)
        } catch (conflict: HttpClientErrorException.Conflict) {
            // AgentOS creates the generic Prompt first, then the ScheduledPrompt, without a transaction: a creation that
            // failed once leaves an orphan Prompt and every next creation is a 409. Remove it and retry, once.
            val orphan = findOrphanPrompt(watch, userId.value, body.path("name").asText()) ?: throw conflict
            try {
                rest.delete().uri("/api/prompts/{id}", orphan).asOwner(watch).retrieve().toBodilessEntity()
            } catch (e: Exception) {
                // Still referenced by an active ScheduledPrompt, or not ours to delete: the original error is the useful one.
                logger.warn { "[AgentOS] orphan prompt $orphan of watch ${watch.id} could not be removed: ${e.message}" }
                throw conflict
            }
            logger.warn { "[AgentOS] orphan prompt $orphan removed for watch ${watch.id}" }
            post(watch, body)
        }
    }

    private fun post(watch: Watch, body: ObjectNode): JsonNode? =
        rest.post().uri("/api/scheduled-prompts").contentType(MediaType.APPLICATION_JSON).body(body)
            .asOwner(watch).retrieve().body(JsonNode::class.java)

    /**
     * The id of the generic Prompt AgentOS created for a ScheduledPrompt that does not exist: titled as the ScheduledPrompt
     * is named, and without agent (the Prompt of a ScheduledPrompt never has one). Null when there is none, or the search fails.
     */
    private fun findOrphanPrompt(watch: Watch, userId: String, title: String): String? = try {
        rest.post().uri("/api/prompts/search").contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("namespaceId" to watch.namespaceId, "userId" to userId))
            .asOwner(watch).retrieve().body(JsonNode::class.java).items()
            .firstOrNull { it.path("title").asText() == title && it.path("agentConfigId").isNullOrMissing() }
            ?.path("id")?.asText()?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        logger.warn { "[AgentOS] Prompt search failed for watch ${watch.id}: ${e.message}" }
        null
    }

    private fun JsonNode?.items(): List<JsonNode> = if (this != null && isArray) toList() else emptyList()

    private fun JsonNode.isNullOrMissing(): Boolean = isNull || isMissingNode

    private fun update(watch: Watch, id: String, body: ObjectNode): JsonNode? {
        val current = rest.get().uri("/api/scheduled-prompts/{id}", id).asOwner(watch)
            .retrieve().body(JsonNode::class.java) as? ObjectNode ?: error("ScheduledPrompt $id not found")
        // PUT keeps namespaceId / userId / agentConfigId immutable: send them back as they are.
        listOf("namespaceId", "userId", "agentConfigId").forEach { body.set<JsonNode>(it, current.path(it)) }
        return rest.put().uri("/api/scheduled-prompts/{id}", id).contentType(MediaType.APPLICATION_JSON).body(body)
            .asOwner(watch).retrieve().body(JsonNode::class.java)
    }

    /**
     * The id of the watch's ScheduledPrompt when AgentOS already has one: the one tagged with the watch id
     * (`externalMetadata.codayDurableWatchId`), else the one named as we name it, or as we named it before the name
     * carried the watch id. A failing search is not fatal: the caller then creates.
     */
    private fun findExisting(watch: Watch, userId: Lazy<String>): String? = try {
        val alive = rest.post().uri("/api/scheduled-prompts/search").contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("namespaceId" to watch.namespaceId, "userId" to userId.value))
            .asOwner(watch).retrieve().body(JsonNode::class.java).items()
            .filter { !it.path("removed").asBoolean(false) }
        val names = setOf(scheduledName(watch), legacyScheduledName(watch))
        (alive.firstOrNull { it.path("externalMetadata").path("codayDurableWatchId").asText() == watch.id }
            ?: alive.firstOrNull { it.path("name").asText() in names })
            ?.path("id")?.asText()?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        logger.warn { "[AgentOS] ScheduledPrompt search failed for watch ${watch.id}, creating: ${e.message}" }
        null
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

    override fun schedule(watch: Watch): ScheduleState? {
        val id = watch.scheduledPromptId?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val node = rest.get().uri("/api/scheduled-prompts/{id}", id).asOwner(watch)
                .retrieve().body(JsonNode::class.java)
            if (node == null || !node.isObject) {
                null
            } else {
                ScheduleState(
                    enabled = node.path("enabled").asBoolean(false),
                    nextRunAt = node.instant("nextRunAt"),
                    lastRunAt = node.instant("lastRunAt"),
                )
            }
        } catch (e: Exception) {
            logger.debug { "[AgentOS] schedule of watch ${watch.id} (ScheduledPrompt $id) not read: ${e.message}" }
            null
        }
    }

    override fun watchCaseId(watch: Watch): String? {
        val spId = watch.scheduledPromptId?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val existing = rest.get().uri("/api/cases/by-parentId/{ns}", watch.namespaceId).asOwner(watch)
                .retrieve().body(JsonNode::class.java).items()
                .filter { it.text("scheduledPromptId") == spId && it.text("parentCaseId") == null && !it.path("removed").asBoolean(false) }
                .firstOrNull()?.text("id")
            existing ?: UUID.nameUUIDFromBytes("scheduled-prompt-case|$spId".toByteArray()).toString()
        } catch (e: Exception) {
            logger.debug { "[AgentOS] watchCaseId of watch ${watch.id} fallback: ${e.message}" }
            UUID.nameUUIDFromBytes("scheduled-prompt-case|$spId".toByteArray()).toString()
        }
    }

    /** An ISO instant field; null when absent, null or not parsable. */
    private fun JsonNode.instant(field: String): Instant? =
        path(field).takeIf { it.isTextual }?.asText()?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() }

    private fun me(watch: Watch): String =
        rest.get().uri("/api/users/me").asOwner(watch).retrieve().body(JsonNode::class.java)
            ?.path("id")?.asText()?.takeIf { it.isNotBlank() } ?: error("AgentOS /api/users/me returned no id")

    private fun scheduledPrompt(watch: Watch, agentConfigId: String, enabled: Boolean): ObjectNode =
        mapper.createObjectNode().apply {
            put("namespaceId", watch.namespaceId)
            put("agentConfigId", agentConfigId)
            put("name", scheduledName(watch))
            put("description", "${watch.origin?.kind?.name ?: "Source"} sweep of ${watch.origin?.title ?: watch.origin?.ref} (managed by coday-durable)")
            put("promptContent", sweepPrompt(watch))
            val (unit, interval) = toAgentOsRecurrence(watch.schedule.everyMinutes)
            putObject("recurrence").apply {
                put("unit", unit)
                put("interval", interval)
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

    /** Unique per watch: AgentOS derives the name of the generic Prompt from it, and a Prompt name is unique in its scope. */
    private fun scheduledName(watch: Watch) = "${legacyScheduledName(watch)} · ${watch.id.take(8)}"

    /** The name before it carried the watch id: still recognised to find the ScheduledPrompts created with it. */
    private fun legacyScheduledName(watch: Watch) = "coday-durable · ${watch.name}"

    companion object : KLogging() {
        /** The tool the AgentLoop of Durablay calls for every scheduled run (integration CODAY_DURABLE, operation run_log_sweep). */
        const val SWEEP_TOOL = "CODAY_DURABLE__run_log_sweep"

        private val promptMapper = ObjectMapper()

        /**
         * The message of every scheduled run: the JSON payload of AgentOS' AgentLoop (a LOOP agent, no LLM turn). It names the tool
         * to call and its parameters, so one Durablay agent serves every watch. `act` is absent: the loop only triggers the sweep.
         */
        fun sweepPrompt(watch: Watch): String =
            promptMapper.writeValueAsString(
                mapOf("search" to mapOf("tool" to SWEEP_TOOL, "params" to mapOf("body" to mapOf("watchId" to watch.id)))),
            )

        /**
         * Maps coday-durable's `everyMinutes` (1..1440) onto AgentOS's fixed-period recurrence contract
         * (`MINUTE` 1..59, `HOUR` 1..23, `DAY` 1..31).
         */
        fun toAgentOsRecurrence(everyMinutes: Int): Pair<String, Int> = when {
            everyMinutes in 1..59 -> "MINUTE" to everyMinutes
            everyMinutes == 1440 -> "DAY" to 1
            everyMinutes % 60 == 0 && everyMinutes / 60 in 1..23 -> "HOUR" to (everyMinutes / 60)
            else -> throw IllegalArgumentException(
                "schedule.everyMinutes ($everyMinutes) must be 1..59, a multiple of 60 up to 1380 (1..23h), or 1440 (24h)",
            )
        }
    }
}


