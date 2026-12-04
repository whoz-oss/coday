package io.whozoss.agentos.plugins.google

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * The two writes of the plugin: a Gmail draft and a Calendar event, each created once, never updated, deleted or sent.
 *
 * Every byte sent to Google is built here from validated arguments: the MIME message of a draft, the JSON of an event.
 * Nothing an agent gives is passed through as a header, a field name or a raw body. All checks run before the first
 * request: a refused write sends nothing.
 *
 * When the administrator lists connected account domains, the address of the Google account that connected is
 * fetched and checked first. It is never compared with the AgentOS user: a personal Google account works as long as
 * the list is empty, which is what a test setup wants.
 */
internal class GoogleWriter(private val policy: GooglePolicy, private val transport: GoogleTransport, private val token: String) {
    /** What the tool returns, and the facts the host may record in its audit trail (no content, no full address). */
    class Result(val output: JsonNode, val audit: Map<String, Any?>)

    companion object {
        const val MAX_BODY_CHARS = 32000
        const val MAX_DESCRIPTION_CHARS = 8000
        private const val MAX_RECIPIENTS = 50
        private const val MAX_ATTENDEES = 100
        /** Audit keys, generic on purpose: the host records them without knowing anything about Google. */
        const val AUDIT_CREATED_ID = "createdId"
        const val AUDIT_RECIPIENT_DOMAINS = "recipientDomains"
        const val AUDIT_ACCOUNT_DOMAIN = "connectedAccountDomain"
        const val AUDIT_UPDATED_ID = "updatedId"
        /** The shared drive a Drive write went to, [AUDIT_MY_DRIVE] for the My Drive of the connected account. */
        const val AUDIT_DRIVE_ID = "driveId"
        const val AUDIT_MY_DRIVE = "my-drive"

        private val LOCAL_PART = Regex("[A-Za-z0-9.!#\$%&'*+/=?^_`{|}~-]{1,64}")
        private val DOMAIN = Regex("(?=.{1,253}\$)[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+")
        private val TIME_ZONE = Regex("[A-Za-z]+(?:/[A-Za-z0-9_+-]+){0,3}|UTC")
        private const val ADDRESS_RULE = "addresses must be plain, comma-separated email addresses such as name@example.com"

        /**
         * One address, as `local@domain` with its domain in lower case. Display names, angle brackets, quotes and
         * comments are refused rather than parsed: they are where header tricks hide.
         */
        fun address(raw: String): Pair<String, String> {
            val value = raw.trim()
            val at = value.lastIndexOf('@')
            requireGoverned(at > 0 && value.length <= 254, "INVALID_INPUT", reason = ADDRESS_RULE)
            val local = value.substring(0, at)
            val domain = value.substring(at + 1)
            requireGoverned(LOCAL_PART.matches(local) && !local.startsWith('.') && !local.endsWith('.') && ".." !in local && DOMAIN.matches(domain),
                "INVALID_INPUT", reason = ADDRESS_RULE)
            return "$local@${domain.lowercase()}" to domain.lowercase()
        }

        /** A comma-separated list of addresses, without duplicates (compared case-insensitively). */
        fun addresses(raw: String?): List<Pair<String, String>> =
            raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.map { address(it) }?.distinctBy { it.first.lowercase() } ?: emptyList()

        /**
         * A header value of the subject: ASCII as it is, anything else as RFC 2047 encoded words of at most 45 bytes
         * each (75 characters encoded), folded on separate lines. Line breaks were refused before this point.
         */
        fun subjectHeader(subject: String): String {
            if (subject.all { it.code in 32..126 }) return subject
            val words = mutableListOf<String>()
            val chunk = StringBuilder()
            var bytes = 0
            var index = 0
            while (index < subject.length) {
                val codePoint = subject.codePointAt(index)
                val char = String(Character.toChars(codePoint))
                val size = char.toByteArray(Charsets.UTF_8).size
                if (bytes + size > 45) {
                    words.add(chunk.toString()); chunk.clear(); bytes = 0
                }
                chunk.append(char); bytes += size
                index += Character.charCount(codePoint)
            }
            if (chunk.isNotEmpty()) words.add(chunk.toString())
            return words.joinToString("\r\n ") { "=?UTF-8?B?" + Base64.getEncoder().encodeToString(it.toByteArray(Charsets.UTF_8)) + "?=" }
        }

        /** The whole message, CRLF line endings, a fixed set of headers, the body in base64 so that no line of it is a header. */
        fun mimeMessage(to: List<String>, cc: List<String>, subject: String, body: String): ByteArray {
            val text = body.replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n")
            val encoded = Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(text.toByteArray(Charsets.UTF_8))
            val headers = buildList {
                add("To: " + to.joinToString(", "))
                if (cc.isNotEmpty()) add("Cc: " + cc.joinToString(", "))
                add("Subject: " + subjectHeader(subject))
                add("MIME-Version: 1.0")
                add("Content-Type: text/plain; charset=UTF-8")
                add("Content-Transfer-Encoding: base64")
            }
            return (headers.joinToString("\r\n") + "\r\n\r\n" + encoded + "\r\n").toByteArray(Charsets.US_ASCII)
        }
    }

    private val mapper = jacksonObjectMapper()

    private fun requireOk(response: GoogleResponse) = when (response.status) {
        200 -> Unit
        404 -> throw Refusal("NOT_FOUND", reason = "HTTP 404")
        else -> throw Refusal("UPSTREAM_ERROR", reason = "HTTP ${response.status}")
    }

    private fun json(request: GoogleRequest): JsonNode {
        val response = transport.send(request, token)
        requireOk(response)
        requireGoverned(response.contentType.substringBefore(';').trim() == "application/json" && response.body.size <= GoogleRequest.METADATA_MAX_BYTES, "UPSTREAM_ERROR")
        return mapper.readTree(response.text).also { requireGoverned(it.isObject, "UPSTREAM_ERROR") }
    }

    private fun text(node: JsonNode, key: String): String {
        requireGoverned(node.has(key) && node.get(key).isTextual && node.get(key).textValue().isNotBlank(), "UPSTREAM_ERROR")
        return node.get(key).textValue()
    }

    /**
     * The domain of the connected Google account, checked against [allowed] when the administrator listed any.
     * Nothing is fetched when the list is empty. [fetch] reads the address with what the scope of the service allows.
     */
    private fun accountDomain(allowed: Set<String>, fetch: () -> String): String? {
        if (allowed.isEmpty()) return null
        // A failed lookup keeps its own code (HTTP status included); only an answer that is not an address is UPSTREAM_ERROR.
        val connected = fetch()
        val (_, domain) = runCatching { address(connected) }.getOrElse { throw Refusal("UPSTREAM_ERROR") }
        requireGoverned(domain in allowed, reason = "the connected Google account is not in an allowed domain")
        return domain
    }

    private fun draft(args: JsonNode): Result {
        val to = addresses(args.get("to")?.textValue())
        val cc = addresses(args.get("cc")?.textValue())
        requireGoverned(to.isNotEmpty(), "INVALID_INPUT", reason = "to must name at least one address")
        requireGoverned(to.size + cc.size <= MAX_RECIPIENTS, "LIMIT_EXCEEDED", reason = "at most $MAX_RECIPIENTS recipients")
        val subject = args.get("subject").textValue()
        val body = args.get("body").textValue()
        requireGoverned(subject.none { it.isISOControl() }, "INVALID_INPUT")
        // The account is checked with the Gmail profile, which the compose scope can read.
        val account = accountDomain(policy.draftAccountDomains) {
            text(json(GoogleRequest("/gmail/v1/users/me/profile", mapOf("fields" to "emailAddress"))), "emailAddress")
        }
        val raw = Base64.getUrlEncoder().withoutPadding().encodeToString(mimeMessage(to.map { it.first }, cc.map { it.first }, subject, body))
        val payload = mapper.createObjectNode().apply { putObject("message").put("raw", raw) }.toString()
        requireGoverned(payload.length <= GoogleRequest.MAX_REQUEST_BODY_BYTES, "LIMIT_EXCEEDED")
        val created = json(GoogleRequest("/gmail/v1/users/me/drafts", mapOf("fields" to "id"), method = GoogleMethod.POST, jsonBody = payload))
        val draftId = text(created, "id").also { GooglePolicy.id(it) }
        val output = mapper.createObjectNode().put("draftId", draftId).put("sent", false)
            .put("note", "Draft created in Gmail, not sent. The user reviews and sends it from Gmail.")
        return Result(output, audit(draftId, (to + cc).map { it.second }, account))
    }

    /** One end of an event: a date for an all-day event, a date-time with its offset otherwise. */
    private sealed interface Moment
    private data class Day(val date: LocalDate) : Moment
    private data class At(val value: OffsetDateTime) : Moment

    private fun moment(raw: String): Moment =
        runCatching { Day(LocalDate.parse(raw)) }.getOrNull()
            ?: runCatching { At(OffsetDateTime.parse(raw)) }.getOrNull()
            ?: throw Refusal("INVALID_INPUT", reason = "start and end must be RFC3339 date-times with an offset, or two dates (YYYY-MM-DD)")

    private fun event(args: JsonNode): Result {
        val calendarId = args.get("calendarId").textValue()
        requireGoverned(calendarId in policy.writableCalendars || (policy.writeMyCalendar && calendarId == GooglePolicy.MY_CALENDAR),
            reason = "this calendar is not one the agent may write to")
        val start = moment(args.get("start").textValue())
        val end = moment(args.get("end").textValue())
        val length = when {
            start is Day && end is Day -> Duration.between(start.date.atStartOfDay(), end.date.atStartOfDay())
            start is At && end is At -> Duration.between(start.value.toInstant(), end.value.toInstant())
            else -> throw Refusal("INVALID_INPUT", reason = "start and end must both be dates or both be date-times")
        }
        requireGoverned(!length.isNegative && !length.isZero && length <= Duration.ofDays(31), "INVALID_INPUT",
            reason = "end must be after start, at most 31 days later")
        val timeZone = args.get("timeZone")?.textValue()?.also { zone ->
            requireGoverned(TIME_ZONE.matches(zone) && runCatching { ZoneId.of(zone) }.isSuccess, "INVALID_INPUT", reason = "timeZone must be an IANA name such as Europe/Paris")
        }
        val attendees = addresses(args.get("attendees")?.textValue())
        requireGoverned(attendees.size <= MAX_ATTENDEES, "LIMIT_EXCEEDED", reason = "at most $MAX_ATTENDEES attendees")
        // The rule of this service: nobody outside the allowed domains is invited. Exact domain, no subdomain.
        requireGoverned(attendees.all { it.second in policy.attendeeDomains }, reason = "attendees must belong to the allowed domains")
        // The account is checked with what the Calendar events scope can read: the event list of the primary calendar,
        // whose summary is the address of its owner. Anything else there fails closed.
        val account = accountDomain(policy.calendarAccountDomains) {
            val list = json(GoogleRequest("/calendar/v3/calendars/${GooglePolicy.MY_CALENDAR}/events", mapOf("maxResults" to "1", "fields" to "summary")))
            text(list, "summary")
        }
        fun writeMoment(node: ObjectNode, moment: Moment) = when (moment) {
            is Day -> node.put("date", moment.date.toString())
            // Always with seconds: OffsetDateTime.toString() drops them when they are zero, which is not RFC3339.
            is At -> node.put("dateTime", moment.value.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)).also { if (timeZone != null) it.put("timeZone", timeZone) }
        }
        val body = mapper.createObjectNode().apply {
            put("summary", args.get("summary").textValue())
            args.get("description")?.let { put("description", it.textValue()) }
            args.get("location")?.let { put("location", it.textValue()) }
            writeMoment(putObject("start"), start)
            writeMoment(putObject("end"), end)
            putArray("attendees").apply { attendees.forEach { addObject().put("email", it.first) } }
            // Imposed, never chosen by the agent: guests cannot widen the invitation list or change the event.
            put("guestsCanInviteOthers", false)
            put("guestsCanModify", false)
            putObject("reminders").put("useDefault", true)
        }.toString()
        val query = mapOf("sendUpdates" to if (attendees.isEmpty()) "none" else "all", "fields" to "id,htmlLink,start,end")
        val created = json(GoogleRequest("/calendar/v3/calendars/$calendarId/events", query, method = GoogleMethod.POST, jsonBody = body))
        val eventId = text(created, "id").also { GooglePolicy.id(it) }
        val output = mapper.createObjectNode().put("eventId", eventId).put("calendarId", calendarId)
        created.get("htmlLink")?.takeIf { it.isTextual }?.let { output.put("htmlLink", it.textValue()) }
        listOf("start", "end").forEach { key ->
            created.get(key)?.takeIf { it.isObject }?.let { node ->
                output.set<JsonNode>(key, mapper.createObjectNode().apply {
                    listOf("date", "dateTime", "timeZone").forEach { field -> node.get(field)?.takeIf { it.isTextual }?.let { put(field, it.textValue()) } }
                })
            }
        }
        output.put("invited", attendees.size)
        return Result(output, audit(eventId, attendees.map { it.second }, account))
    }

    private fun audit(createdId: String, domains: List<String>, account: String?): Map<String, Any?> = buildMap {
        put(AUDIT_CREATED_ID, createdId)
        put(AUDIT_RECIPIENT_DOMAINS, domains.distinct().sorted().joinToString(","))
        if (account != null) put(AUDIT_ACCOUNT_DOMAIN, account)
    }

    fun execute(operation: GoogleOperation, args: JsonNode): Result = when (operation) {
        GoogleOperation.GMAIL_DRAFT_CREATE -> draft(args)
        GoogleOperation.CALENDAR_EVENT_CREATE -> event(args)
        else -> throw Refusal("UNSUPPORTED")
    }
}
