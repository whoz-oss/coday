package io.whozoss.durable.web

import io.whozoss.durable.domain.RunRecord
import io.whozoss.durable.pipeline.ActivityPeriod
import io.whozoss.durable.pipeline.ActivityService
import io.whozoss.durable.pipeline.Bottlenecks
import io.whozoss.durable.pipeline.WeekPoint
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The activity figures (docs/activity-metrics-design.md): the frozen run records of a period, its figures, a CSV export and the weekly digest.
 * Reads only, except `POST /activity/digest`, which posts to Slack and is refused while no digest channel is configured. Same protection as the
 * other cockpit routes (`DURABLE_API_TOKEN` / proxy); the read-only viewers (`durable.security.viewers`) may call the GETs only ([ViewerFilter]).
 *
 * [from] and [to] are ISO dates (`2026-12-14`, UTC, `to` excluded) or instants; default: the last 28 days.
 */
@RestController
@RequestMapping("/api/durable/activity")
class ActivityController(private val activity: ActivityService) {
    @GetMapping("/runs")
    fun runs(@RequestParam(required = false) from: String?, @RequestParam(required = false) to: String?): List<RunRecord> {
        val (start, end) = range(from, to)
        return activity.records(start, end)
    }

    @GetMapping("/summary")
    fun summary(@RequestParam(required = false) from: String?, @RequestParam(required = false) to: String?): ActivityPeriod {
        val (start, end) = range(from, to)
        return activity.period(start, end)
    }

    /** The last `weeks` ISO weeks (1 to 52, default 12), oldest first: the trend of the Activity page. */
    @GetMapping("/weekly")
    fun weekly(@RequestParam(required = false) weeks: Int?): List<WeekPoint> =
        activity.weekly((weeks ?: 12).coerceIn(1, 52))

    /** The bottleneck view: at most three findings over the last four weeks, by fixed rules (docs/activity-metrics-design.md § 7). */
    @GetMapping("/bottlenecks")
    fun bottlenecks(): Bottlenecks = activity.bottlenecks()

    @GetMapping("/runs.csv", produces = ["text/csv"])
    fun csv(@RequestParam(required = false) from: String?, @RequestParam(required = false) to: String?): ResponseEntity<String> {
        val (start, end) = range(from, to)
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"durable-runs-${start.toString().take(10)}.csv\"")
            .contentType(MediaType("text", "csv", Charsets.UTF_8))
            .body(activity.csv(start, end))
    }

    /** The weekly digest as it would be sent (the last complete week, or the week containing `week`). Sends nothing. */
    @GetMapping("/digest", produces = [MediaType.TEXT_PLAIN_VALUE])
    fun digest(@RequestParam(required = false) week: String?): String = activity.digest(week?.let { parse(it) } ?: defaultWeek())

    /** Sends the weekly digest to `durable.activity.digest-channel`; 409 while it is blank. */
    @PostMapping("/digest")
    fun sendDigest(@RequestParam(required = false) week: String?): Map<String, Any> =
        mapOf("sent" to activity.sendDigest(week?.let { parse(it) } ?: defaultWeek()))

    private fun defaultWeek(): Instant = Instant.now().minus(Duration.ofDays(7))

    private fun range(from: String?, to: String?): Pair<Instant, Instant> {
        val end = to?.let { parse(it) } ?: Instant.now()
        val start = from?.let { parse(it) } ?: end.minus(Duration.ofDays(28))
        require(start < end) { "from must be before to" }
        require(Duration.between(start, end) <= Duration.ofDays(MAX_DAYS)) { "At most $MAX_DAYS days at a time" }
        return start to end
    }

    private fun parse(text: String): Instant =
        runCatching { LocalDate.parse(text.trim()).atStartOfDay(ZoneOffset.UTC).toInstant() }.getOrNull()
            ?: runCatching { Instant.parse(text.trim()) }.getOrNull()
            ?: throw IllegalArgumentException("Not a date: use 2026-12-14 or an ISO instant")

    companion object {
        private const val MAX_DAYS = 400L
    }
}
