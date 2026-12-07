package io.whozoss.agentos.plugins.google.calendar

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.plugins.google.GoogleMethod
import io.whozoss.agentos.plugins.google.GooglePolicy
import io.whozoss.agentos.plugins.google.GoogleRequest
import io.whozoss.agentos.plugins.google.Page
import io.whozoss.agentos.plugins.google.RestClient
import java.time.Instant

/** [CalendarGateway] over the Calendar REST API v3 (`/calendar/v3/calendars/{id}/events`). */
internal class RestCalendarGateway(private val rest: RestClient) : CalendarGateway {
    private val mapper = jacksonObjectMapper()

    private fun path(calendarId: String) = "/calendar/v3/calendars/$calendarId/events"

    override fun events(calendarId: String, from: Instant, to: Instant, cursor: String?): Page<CalendarEvent> {
        val query = mapOf(
            "timeMin" to from.toString(), "timeMax" to to.toString(), "maxResults" to "100", "singleEvents" to "true",
            "fields" to "nextPageToken,items($FIELDS)",
        ) + (cursor?.let { mapOf("pageToken" to it) } ?: emptyMap())
        val page = rest.get(path(calendarId), query)
        return Page(RestClient.objects(page, "items").map { calendarEventOf(it) }, RestClient.cursor(page))
    }

    override fun event(calendarId: String, eventId: String): CalendarEvent =
        calendarEventOf(rest.get("${path(calendarId)}/$eventId", mapOf("fields" to FIELDS)))

    override fun create(event: NewCalendarEvent): CreatedCalendarEvent {
        val body = mapper.createObjectNode().apply {
            put("summary", event.summary)
            event.description?.let { put("description", it) }
            event.location?.let { put("location", it) }
            write(putObject("start"), event.start)
            write(putObject("end"), event.end)
            putArray("attendees").apply { event.attendees.forEach { addObject().put("email", it) } }
            put("guestsCanInviteOthers", false)
            put("guestsCanModify", false)
            putObject("reminders").put("useDefault", true)
        }.toString()
        val query = mapOf("sendUpdates" to if (event.attendees.isEmpty()) "none" else "all", "fields" to "id,htmlLink,start,end")
        return createdEventOf(rest.send(GoogleRequest(path(event.calendarId), query, method = GoogleMethod.POST, jsonBody = body)))
    }

    /** The event list of the primary calendar answers its owner's address as its summary, which `calendar.events` can read. */
    override fun primaryOwner(): String =
        RestClient.text(rest.get(path(GooglePolicy.MY_CALENDAR), mapOf("maxResults" to "1", "fields" to "summary")), "summary")

    private fun write(node: ObjectNode, time: CalendarTime) {
        time.date?.let { node.put("date", it) }
        time.dateTime?.let { node.put("dateTime", it) }
        time.timeZone?.let { node.put("timeZone", it) }
    }

    private companion object {
        const val FIELDS = "id,summary,description,location,status,start,end"
    }
}
