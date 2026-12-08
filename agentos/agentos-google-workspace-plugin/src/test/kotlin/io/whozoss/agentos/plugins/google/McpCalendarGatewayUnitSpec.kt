package io.whozoss.agentos.plugins.google

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.plugins.google.calendar.CalendarTime
import io.whozoss.agentos.plugins.google.calendar.McpCalendarGateway
import io.whozoss.agentos.plugins.google.calendar.NewCalendarEvent
import io.whozoss.agentos.plugins.google.mcp.McpClient
import io.whozoss.agentos.plugins.google.mcp.McpTools
import io.whozoss.agentos.plugins.google.mcp.McpTransport

/** What `create_event` receives: the shape the Calendar MCP server accepts, and the guest rights it imposes. */
class McpCalendarGatewayUnitSpec : StringSpec({
    val mapper = jacksonObjectMapper()
    val sent = mutableListOf<JsonNode>()
    val gateway = McpCalendarGateway(McpClient(McpTransport { body, _, _, _ ->
        val message = mapper.readTree(body)
        sent.add(message.path("params").path("arguments"))
        GoogleResponse(200, "application/json", """{"jsonrpc":"2.0","id":${message.path("id").asInt()},"result":{"structuredContent":{"id":"e1"}}}""")
    }, "synthetic-token", McpTools.CALENDAR_WRITE))
    fun event(start: CalendarTime, end: CalendarTime, attendees: List<String> = listOf("a@whoz.com")) =
        NewCalendarEvent("primary", "Point", null, null, start, end, attendees)
    beforeTest { sent.clear() }

    "with a time zone, the times are local to that zone and carry no offset" {
        gateway.create(event(CalendarTime(dateTime = "2026-12-09T11:00:00+01:00", timeZone = "Europe/Paris"),
            CalendarTime(dateTime = "2026-12-09T12:00:00+01:00", timeZone = "Europe/Paris")))
        val args = sent.single()
        args.get("startTime").textValue() shouldBe "2026-12-09T11:00:00"
        args.get("endTime").textValue() shouldBe "2026-12-09T12:00:00"
        args.get("timeZone").textValue() shouldBe "Europe/Paris"
    }
    "an offset of another zone is converted to the local time of the zone named" {
        gateway.create(event(CalendarTime(dateTime = "2026-12-09T10:00:00Z", timeZone = "Europe/Paris"),
            CalendarTime(dateTime = "2026-12-09T11:00:00Z", timeZone = "Europe/Paris")))
        sent.single().get("startTime").textValue() shouldBe "2026-12-09T11:00:00"
    }
    "without a time zone, the times keep their offset and no time zone is sent" {
        gateway.create(event(CalendarTime(dateTime = "2026-12-09T11:00:00+01:00"), CalendarTime(dateTime = "2026-12-09T12:00:00+01:00")))
        val args = sent.single()
        args.get("startTime").textValue() shouldBe "2026-12-09T11:00:00+01:00"
        args.has("timeZone") shouldBe false
    }
    "an all-day event runs from midnight to midnight" {
        gateway.create(event(CalendarTime(date = "2026-12-09"), CalendarTime(date = "2026-12-10")))
        val args = sent.single()
        args.get("startTime").textValue() shouldBe "2026-12-09T00:00:00"
        args.get("endTime").textValue() shouldBe "2026-12-10T00:00:00"
        args.get("allDay").booleanValue() shouldBe true
    }
    "guests can neither modify the event nor invite others, and invitations follow the attendees" {
        gateway.create(event(CalendarTime(date = "2026-12-09"), CalendarTime(date = "2026-12-10")))
        gateway.create(event(CalendarTime(date = "2026-12-09"), CalendarTime(date = "2026-12-10"), attendees = emptyList()))
        val (invited, alone) = sent
        invited.get("guestPermissions") shouldBe mapper.readTree("""{"guestsCanModify":false,"guestsCanInviteOthers":false}""")
        invited.get("attendees") shouldBe mapper.readTree("""[{"email":"a@whoz.com"}]""")
        invited.get("notificationLevel").textValue() shouldBe "ALL"
        alone.get("notificationLevel").textValue() shouldBe "NONE"
        alone.has("attendees") shouldBe false
        invited.has("calendarId") shouldBe false
        invited.get("addGoogleMeetUrl").booleanValue() shouldBe false
    }
})
