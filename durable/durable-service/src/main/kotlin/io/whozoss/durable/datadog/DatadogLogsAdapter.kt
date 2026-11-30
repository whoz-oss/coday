package io.whozoss.durable.datadog

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import org.springframework.web.util.UriUtils
import java.nio.charset.StandardCharsets
import io.whozoss.durable.domain.EvidenceSample
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.pipeline.Candidate
import io.whozoss.durable.pipeline.Fingerprinter
import io.whozoss.durable.pipeline.GatherPage
import io.whozoss.durable.pipeline.InspectResult
import io.whozoss.durable.pipeline.Scrubber
import io.whozoss.durable.pipeline.SourceAdapter
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

/**
 * The Datadog logs source: wraps the [DatadogClient] (REST or AgentOS), the dashboard parser, the
 * [Fingerprinter] and the [Scrubber]. The cursor is the upper bound of the last window read (ISO instant).
 */
@Component
class DatadogLogsAdapter(
    private val datadog: DatadogClient,
    properties: DurableProperties,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) : SourceAdapter {
    private val sweepProps = properties.sweep

    override val kind = SourceKind.DATADOG_LOGS
    override val label = "Datadog logs"
    override val inspectHint = "Datadog dashboard URL or id (abc-def-ghi)"
    override val examples = listOf("https://app.datadoghq.eu/dashboard/abc-def-ghi/my-dashboard", "abc-def-ghi")

    /** A bare dashboard id, or a dashboard URL of any Datadog site (datadoghq.com / .eu, us3, us5, ap1, ddog-gov.com...). */
    override fun recognizes(input: String): Boolean {
        val text = input.trim()
        if (DASHBOARD_ID.matches(text)) return true
        val host = URL_HOST.find(text)?.groupValues?.get(1)?.substringBefore(':')?.lowercase() ?: return false
        return DATADOG_HOSTS.any { it in host } && runCatching { dashboardId(text) }.isSuccess
    }

    override fun inspect(namespaceId: String, owner: String?, url: String): InspectResult {
        val id = dashboardId(url)
        val inspection = DashboardParser.parse(datadog.getDashboard(id, DatadogAccess(namespaceId, owner)))
        val link = inspection.url?.let { if (it.startsWith("http")) it else null } ?: datadog.dashboardUrl(id)
        return InspectResult(
            origin = WatchOrigin(kind, inspection.dashboardId, inspection.title, link),
            sources = inspection.sources.map { source ->
                siteOf(url).takeIf { it.isNotBlank() }?.let { site -> source.copy(config = source.config + ("site" to site)) } ?: source
            },
            ignored = inspection.ignoredWidgets,
        )
    }

    override fun gather(watch: Watch, source: WatchSource, until: Instant): GatherPage {
        val from = maxOf(
            source.cursorInstant ?: until.minus(Duration.ofMinutes(sweepProps.firstLookbackMinutes)),
            until.minus(MAX_LOOKBACK),
        )
        // The cursor moves to the end of the window in every case, as it always did.
        if (!from.isBefore(until)) return GatherPage(emptyList(), false, until.toString(), windowFrom = from)

        val query = withStatusFilter(source.query, watch.rules.statuses)
        val page = datadog.searchLogs(query, from, until, sweepProps.maxEventsPerSource, DatadogAccess(watch.namespaceId, watch.owner))
        val groups = linkedMapOf<String, Candidate>()
        for (event in page.events) {
            val fp = Fingerprinter.of(event)
            val sample = EvidenceSample(
                timestamp = event.timestamp,
                service = event.service,
                status = event.status,
                message = Scrubber.scrub(listOfNotNull(event.message, event.errorStack).joinToString("\n").take(4000)),
                host = event.host,
                logId = event.id,
            )
            val current = groups[fp.value]
            groups[fp.value] = if (current == null) {
                Candidate.forLog(
                    fingerprint = fp.value, service = fp.service, errorType = fp.errorType, pattern = fp.pattern,
                    frames = fp.frames, sourceId = source.id, sourceQuery = source.query, status = event.status,
                    count = 1, firstSeen = event.timestamp, lastSeen = event.timestamp, samples = listOf(sample),
                )
            } else {
                current.copy(
                    count = current.count + 1,
                    firstSeen = minOf(current.firstSeen, event.timestamp),
                    lastSeen = maxOf(current.lastSeen, event.timestamp),
                    // Keep the most recent samples.
                    evidence = (current.evidence + sample).sortedByDescending { it.timestamp }.take(sweepProps.samplesPerIncident),
                )
            }
        }
        return GatherPage(groups.values.toList(), page.truncated, until.toString(), windowFrom = from)
    }

    override fun link(source: WatchSource, candidate: Candidate): String {
        val site = (source.config["site"] as? String)?.takeIf { it.isNotBlank() } ?: settings.current().datadogDefaultSite
        val host = if (site == "datadoghq.com" || site == "datadoghq.eu") "app.$site" else site
        val query = UriUtils.encodeQueryParam(candidate.sourceQuery ?: source.query, StandardCharsets.UTF_8)
        return "https://$host/logs?query=$query&from_ts=${candidate.firstSeen.minusSeconds(60).toEpochMilli()}&to_ts=${candidate.lastSeen.plusSeconds(60).toEpochMilli()}&live=false"
    }

    private fun withStatusFilter(query: String, statuses: List<String>): String =
        if (statuses.isEmpty()) query else "($query) status:(${statuses.joinToString(" OR ")})"

    companion object {
        private val MAX_LOOKBACK: Duration = Duration.ofHours(24)
        private val DASHBOARD_URL = Regex("/dashboard/([a-z0-9]{3}-[a-z0-9]{3}-[a-z0-9]{3})")
        private val DASHBOARD_ID = Regex("^[a-z0-9]{3}-[a-z0-9]{3}-[a-z0-9]{3}$")
        private val URL_HOST = Regex("^https?://([^/?#]+)", RegexOption.IGNORE_CASE)
        private val DATADOG_HOSTS = listOf("datadoghq", "ddog-gov")

        /** A dashboard id (`abc-def-ghi`) or any Datadog dashboard URL → the id. */
        fun siteOf(input: String): String {
            val host = URL_HOST.find(input.trim())?.groupValues?.get(1)?.substringBefore(':')?.lowercase()
            return host?.removePrefix("app.")?.takeIf { DATADOG_HOSTS.any { marker -> marker in it } } ?: ""
        }

        fun dashboardId(input: String): String {
            val trimmed = input.trim()
            if (DASHBOARD_ID.matches(trimmed)) return trimmed
            return DASHBOARD_URL.find(trimmed)?.groupValues?.get(1)
                ?: throw IllegalArgumentException("Not a Datadog dashboard id or URL: $input")
        }
    }
}
