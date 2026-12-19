package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import java.math.RoundingMode
import java.time.Instant

/**
 * How the candidates of a source are triaged (gate / dedupe / triage), see [io.whozoss.durable.pipeline.TriagePolicy].
 * [ISSUE] (GitHub issues) is deliberately not [TICKET]: a TICKET item IS a Jira ticket (its key becomes the item's `jiraKey`,
 * it can be commented and moved in Jira), an ISSUE item never gets a Jira key nor a Jira call.
 */
enum class TriageProfile { LOG, TICKET, TEST_CASE, RUN, ISSUE, FEEDBACK }

/**
 * What a watch source reads. [DATADOG_LOGS], [JIRA], [FACTORY_RUNS], [GITHUB_ISSUES], [GITHUB_ACTIONS] and [SLACK_CHANNEL] have an adapter for now.
 *
 * [alertOnly]: the kind only supports mode ALERT (Slack). GitHub Actions and Factory executions are alert-only on purpose:
 * coday-durable never creates a Jira ticket, a Factory run, a rerun, a retry, an answer or a cancel for a CI run or an execution it watches.
 * The ONE deliberate exception is the explicit, opt-in `WatchActions.failureAnalysis` of a Factory executions watch: an architect analysis of a
 * FAILED execution and, only when it finds a technical issue and the watch asks for it, one Jira ticket. It never starts, retries or repairs
 * anything in Factory, and a watch that does not set it keeps exactly the alert-only behaviour. GitHub issues support ALERT and FIX (a Factory
 * workflow per ready, unassigned issue, see `WatchService.unsupportedActionReason`), never TICKET: the issue already IS
 * the ticket. New kinds are appended: the order is the detection order of pasted addresses.
 */
enum class SourceKind(val profile: TriageProfile, val alertOnly: Boolean = false) {
    DATADOG_LOGS(TriageProfile.LOG),
    JIRA(TriageProfile.TICKET),
    TESTRAIL(TriageProfile.TEST_CASE),
    FACTORY_RUNS(TriageProfile.RUN, alertOnly = true),
    KIBANA(TriageProfile.LOG),
    GITHUB_ISSUES(TriageProfile.ISSUE),
    GITHUB_ACTIONS(TriageProfile.RUN, alertOnly = true),

    /**
     * A Slack channel of user feedback (docs/slack-feedback-design.md). Read and triaged (judge + rules), items and triage shown in the
     * cockpit, nothing written anywhere; alert-only until the tickets and the answers in the channel (lot 3) exist.
     */
    SLACK_CHANNEL(TriageProfile.FEEDBACK, alertOnly = true),
}

/**
 * One thing a watch reads: a Datadog log query (a widget, or one query of a multi-query widget), and
 * later a Jira filter, a TestRail section, the Factory runs...
 *
 * Reading is backward compatible ([WatchSourceDeserializer]): a source stored before the generalisation
 * has no `kind` (= [SourceKind.DATADOG_LOGS]), a top-level `widgetId` (moved to [config]) and a cursor
 * that was an Instant (ISO text or epoch seconds, kept readable by [Cursors]).
 */
@JsonDeserialize(using = WatchSourceDeserializer::class)
data class WatchSource(
    val id: String,
    val kind: SourceKind = SourceKind.DATADOG_LOGS,
    val title: String,
    /** Native query of the kind: a log query, a JQL... */
    val query: String,
    /** Specific to the kind (Datadog: `widgetId`). */
    val config: Map<String, Any?> = emptyMap(),
    val enabled: Boolean = true,
    /** Opaque for the engine, interpreted by the adapter (Datadog: the upper bound of the last window read, ISO instant). */
    val cursor: String? = null,
) {
    /** Kept in the JSON for the cockpit, which still reads it: the Datadog widget id now lives in [config]. */
    @get:JsonProperty("widgetId")
    val widgetId: String? get() = config["widgetId"] as? String

    @get:JsonIgnore
    val cursorInstant: Instant? get() = Cursors.instant(cursor)
}

/** Cursors written as an Instant by the previous version: ISO text, or epoch seconds (possibly decimal). */
object Cursors {
    fun instant(cursor: String?): Instant? {
        val value = cursor?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        runCatching { return Instant.parse(value) }
        val seconds = value.toBigDecimalOrNull() ?: return null
        return runCatching {
            val whole = seconds.setScale(0, RoundingMode.FLOOR)
            Instant.ofEpochSecond(whole.longValueExact(), seconds.subtract(whole).movePointRight(9).toLong())
        }.getOrNull()
    }
}

class WatchSourceDeserializer : JsonDeserializer<WatchSource>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WatchSource {
        val node: JsonNode = p.codec.readTree(p)
        val id = node.get("id")?.takeIf { !it.isNull }?.asText() ?: throw JsonMappingException.from(p, "WatchSource.id is required")
        val kind = node.get("kind")?.takeIf { it.isTextual }?.asText()?.let { SourceKind.valueOf(it) } ?: SourceKind.DATADOG_LOGS
        val config = LinkedHashMap<String, Any?>()
        node.get("config")?.takeIf { it.isObject }?.let {
            @Suppress("UNCHECKED_CAST")
            config.putAll(p.codec.treeToValue(it, Map::class.java) as Map<String, Any?>)
        }
        // Pre-generic documents carried the Datadog widget id at the top level.
        node.get("widgetId")?.takeIf { it.isTextual }?.let { config.putIfAbsent("widgetId", it.asText()) }
        return WatchSource(
            id = id,
            kind = kind,
            title = node.path("title").asText(""),
            query = node.path("query").asText(""),
            config = config,
            enabled = node.path("enabled").asBoolean(true),
            cursor = cursorOf(node.get("cursor")),
        )
    }

    private fun cursorOf(node: JsonNode?): String? = when {
        node == null || node.isNull -> null
        node.isNumber -> Cursors.instant(node.decimalValue().toPlainString())?.toString()
        else -> node.asText().takeIf { it.isNotBlank() }
    }
}
