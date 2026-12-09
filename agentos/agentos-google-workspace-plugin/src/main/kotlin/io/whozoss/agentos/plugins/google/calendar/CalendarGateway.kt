package io.whozoss.agentos.plugins.google.calendar

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import io.whozoss.agentos.plugins.google.Page
import io.whozoss.agentos.plugins.google.RestClient
import io.whozoss.agentos.plugins.google.requireGoverned
import java.time.Instant

/** One end of an event: a date for an all-day event, or a date-time (with its time zone when Google gives one). */
internal data class CalendarTime(val date: String? = null, val dateTime: String? = null, val timeZone: String? = null)

/** What the plugin knows of an event: exactly what an agent may see, nothing of attendees, organizer or links. */
internal data class CalendarEvent(
    val id: String,
    val summary: String?,
    val description: String?,
    val location: String?,
    val status: String?,
    val start: CalendarTime?,
    val end: CalendarTime?,
)

/** An event to create, already checked by the policy: allowed calendar, attendees of the allowed domains, bounded window. */
internal data class NewCalendarEvent(
    val calendarId: String,
    val summary: String,
    val description: String?,
    val location: String?,
    val start: CalendarTime,
    val end: CalendarTime,
    val attendees: List<String>,
)

internal data class CreatedCalendarEvent(val id: String, val link: String?, val start: CalendarTime?, val end: CalendarTime?)

/**
 * Google Calendar as the policy needs it. A gateway translates and fails closed on a malformed answer
 * (`UPSTREAM_ERROR`); it takes no authorization decision: which calendar, which window, which attendees is decided
 * before it is called, and what it returns is checked again by the policy.
 */
internal interface CalendarGateway {
    /** One page of the events of [calendarId] in [from, to). */
    fun events(calendarId: String, from: Instant, to: Instant, cursor: String?): Page<CalendarEvent>

    fun event(calendarId: String, eventId: String): CalendarEvent

    /**
     * Creates [event], always with guests that can neither modify it nor invite others and with the default
     * reminders. Google sends the invitations when the event has attendees, none otherwise.
     */
    fun create(event: NewCalendarEvent): CreatedCalendarEvent

    /** The address of the owner of the primary calendar of the connected account. */
    fun primaryOwner(): String
}

/** The JSON an agent receives for one end of an event. */
internal fun CalendarTime.toJson(): ObjectNode = JsonNodeFactory.instance.objectNode().apply {
    date?.let { put("date", it) }
    dateTime?.let { put("dateTime", it) }
    timeZone?.let { put("timeZone", it) }
}

/** An event as the REST API and the MCP server both write it (same field names for what the plugin reads). */
internal fun calendarEventOf(node: JsonNode): CalendarEvent {
    requireGoverned(node.isObject, "UPSTREAM_ERROR")
    return CalendarEvent(
        RestClient.text(node, "id"),
        RestClient.optionalText(node, "summary"),
        RestClient.optionalText(node, "description"),
        RestClient.optionalText(node, "location"),
        RestClient.optionalText(node, "status"),
        calendarTimeOf(node.get("start")),
        calendarTimeOf(node.get("end")),
    )
}

internal fun calendarTimeOf(node: JsonNode?): CalendarTime? = node?.takeUnless { it.isNull }?.let {
    requireGoverned(it.isObject, "UPSTREAM_ERROR")
    CalendarTime(RestClient.optionalText(it, "date"), RestClient.optionalText(it, "dateTime"), RestClient.optionalText(it, "timeZone"))
}

/** The ends Google echoes after a creation: kept only when well formed, as they are a courtesy of the answer. */
internal fun echoedTimeOf(node: JsonNode?): CalendarTime? = node?.takeIf { it.isObject }?.let { value ->
    fun field(key: String) = value.get(key)?.takeIf { it.isTextual }?.textValue()
    CalendarTime(field("date"), field("dateTime"), field("timeZone"))
}

/** The created event, as both protocols answer it. */
internal fun createdEventOf(node: JsonNode): CreatedCalendarEvent = CreatedCalendarEvent(
    RestClient.text(node, "id"),
    node.get("htmlLink")?.takeIf { it.isTextual }?.textValue(),
    echoedTimeOf(node.get("start")),
    echoedTimeOf(node.get("end")),
)
