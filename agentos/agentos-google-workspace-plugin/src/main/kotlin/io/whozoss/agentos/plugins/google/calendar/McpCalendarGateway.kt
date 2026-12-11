package io.whozoss.agentos.plugins.google.calendar

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.whozoss.agentos.plugins.google.GooglePolicy
import io.whozoss.agentos.plugins.google.Page
import io.whozoss.agentos.plugins.google.Refusal
import io.whozoss.agentos.plugins.google.RestClient
import io.whozoss.agentos.plugins.google.mcp.McpClient
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * [CalendarGateway] over the Calendar MCP server (`list_events`, `get_event`, `create_event`).
 *
 * A creation always sends `guestPermissions` that let guests neither modify the event nor invite others, the default
 * reminders, no Meet link, and `notificationLevel` ALL with attendees, NONE without. Google adds the connected account
 * itself as an attendee of an event of its primary calendar that has other attendees: the attendees the policy
 * checked are the ones the plugin sends.
 */
internal class McpCalendarGateway(private val mcp: McpClient) : CalendarGateway {
    private val nodes = JsonNodeFactory.instance

    private fun iso(instant: Instant) = instant.atOffset(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    override fun events(calendarId: String, from: Instant, to: Instant, cursor: String?): Page<CalendarEvent> {
        val args = nodes.objectNode().put("calendarId", calendarId).put("startTime", iso(from)).put("endTime", iso(to)).put("pageSize", 100)
        cursor?.let { args.put("pageToken", it) }
        val page = mcp.call("list_events", args)
        return Page(RestClient.objects(page, "events").map { calendarEventOf(it) }, RestClient.cursor(page))
    }

    override fun event(calendarId: String, eventId: String): CalendarEvent =
        calendarEventOf(mcp.call("get_event", nodes.objectNode().put("eventId", eventId).put("calendarId", calendarId)))

    override fun create(event: NewCalendarEvent): CreatedCalendarEvent {
        val args = nodes.objectNode().put("summary", event.summary)
        // The primary calendar is the default of create_event, which documents calendarId as an email address.
        if (event.calendarId != GooglePolicy.MY_CALENDAR) args.put("calendarId", event.calendarId)
        event.description?.let { args.put("description", it) }
        event.location?.let { args.put("location", it) }
        // An all-day event: midnight to midnight, the end being the day after the last day, as for the REST API.
        val allDay = event.start.date != null
        args.put("startTime", start(event.start)).put("endTime", start(event.end))
        if (allDay) args.put("allDay", true)
        event.start.timeZone?.let { args.put("timeZone", it) }
        if (event.attendees.isNotEmpty()) args.putArray("attendees").apply { event.attendees.forEach { addObject().put("email", it) } }
        args.putObject("guestPermissions").put("guestsCanModify", false).put("guestsCanInviteOthers", false)
        args.put("notificationLevel", if (event.attendees.isEmpty()) "NONE" else "ALL")
        // Default reminders are the default of create_event. A Meet link is not: Google adds one unless told otherwise,
        // and the REST writes never create one.
        args.put("addGoogleMeetUrl", false)
        val created = mcp.call("create_event", args)
        return runCatching { createdEventOf(created) }.getOrElse {
            throw Refusal("UPSTREAM_ERROR", reason = "create_event: unexpected answer, check the calendar")
        }
    }

    /** The summary of the event list of the primary calendar is the address of its owner, as with the REST API. */
    override fun primaryOwner(): String =
        RestClient.text(mcp.call("list_events", nodes.objectNode().put("calendarId", GooglePolicy.MY_CALENDAR).put("pageSize", 1)), "summary")

    /**
     * The start or end as `create_event` takes it. With a time zone, the local time in that zone **without offset**: the
     * server refuses an offset together with `timeZone` (HTTP 400). Without, the date-time with its offset as given.
     * An all-day event is midnight to midnight.
     */
    private fun start(time: CalendarTime): String = when {
        time.date != null -> "${time.date}T00:00:00"
        time.timeZone != null -> OffsetDateTime.parse(time.dateTime).atZoneSameInstant(ZoneId.of(time.timeZone)).toLocalDateTime()
            .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        else -> time.dateTime!!
    }
}
