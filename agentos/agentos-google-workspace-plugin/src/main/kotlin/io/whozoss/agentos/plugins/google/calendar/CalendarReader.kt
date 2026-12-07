package io.whozoss.agentos.plugins.google.calendar

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.plugins.google.GoogleOperation
import io.whozoss.agentos.plugins.google.GooglePolicy
import io.whozoss.agentos.plugins.google.ListBudget
import io.whozoss.agentos.plugins.google.Paging
import io.whozoss.agentos.plugins.google.Refusal
import io.whozoss.agentos.plugins.google.requireGoverned
import java.time.Duration
import java.time.OffsetDateTime

/**
 * The read policy of Calendar: only the allowed calendars (and `primary` when my calendar is allowed), a window of at
 * most 31 days, only the event ID returned for the one asked, and a projection that leaves out attendees, organizer,
 * links and conference data whatever the gateway returns.
 */
internal class CalendarReader(private val policy: GooglePolicy, private val calendar: CalendarGateway) {
    private val mapper = jacksonObjectMapper()

    /** The JSON an agent receives for one event: the event ID is a bare ID, or the answer is refused. */
    private fun render(event: CalendarEvent): JsonNode {
        GooglePolicy.id(event.id)
        return mapper.createObjectNode().apply {
            put("id", event.id)
            event.summary?.let { put("summary", it) }
            event.description?.let { put("description", it) }
            event.location?.let { put("location", it) }
            event.status?.let { put("status", it) }
            event.start?.let { set<JsonNode>("start", it.toJson()) }
            event.end?.let { set<JsonNode>("end", it.toJson()) }
        }
    }

    fun execute(operation: GoogleOperation, args: JsonNode): JsonNode {
        val calendarId = args.get("calendarId").textValue()
        requireGoverned(calendarId in policy.calendars || (policy.myCalendar && calendarId == GooglePolicy.MY_CALENDAR))
        return when (operation) {
            GoogleOperation.CALENDAR_GET -> {
                val id = args.get("eventId").textValue()
                val event = calendar.event(calendarId, id)
                requireGoverned(event.id == id, "UPSTREAM_ERROR")
                render(event)
            }
            GoogleOperation.CALENDAR_LIST -> {
                val min = OffsetDateTime.parse(args.get("timeMin").textValue()).toInstant()
                val max = OffsetDateTime.parse(args.get("timeMax").textValue()).toInstant()
                requireGoverned(max > min && Duration.between(min, max) <= Duration.ofDays(31), "INVALID_INPUT")
                val events = Paging.collect<CalendarEvent>(ListBudget(policy.maxPages, policy.maxItems)) { cursor ->
                    calendar.events(calendarId, min, max, cursor)
                }
                mapper.createObjectNode().set<JsonNode>("events", mapper.valueToTree(events.map { render(it) }.distinct()))
            }
            else -> throw Refusal("UNSUPPORTED")
        }
    }
}
