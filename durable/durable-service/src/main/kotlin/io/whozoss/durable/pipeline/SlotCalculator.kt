package io.whozoss.durable.pipeline

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The slot of a sweep: `now` floored to the watch interval on a grid anchored at 00:00 UTC (the
 * same grid as the ScheduledPrompt, which fires at `00:00 + k × every`). One sweep per slot.
 */
object SlotCalculator {
    private val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm").withZone(ZoneOffset.UTC)

    fun slotStart(now: Instant, everyMinutes: Int): Instant {
        val every = everyMinutes.coerceAtLeast(1).toLong()
        val day = now.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant()
        val minutes = (now.epochSecond - day.epochSecond) / 60
        return day.plusSeconds((minutes / every) * every * 60)
    }

    fun slot(now: Instant, everyMinutes: Int): String = FORMAT.format(slotStart(now, everyMinutes))
}
