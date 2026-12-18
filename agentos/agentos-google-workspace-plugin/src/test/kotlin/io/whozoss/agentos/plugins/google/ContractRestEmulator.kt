package io.whozoss.agentos.plugins.google

import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant
import java.util.Base64

/**
 * Answers the plugin as the Google REST APIs would, from a [GoogleWorld].
 *
 * It is deliberately generous: it returns raw fields the plugin never asked for (parents, owners, attendees, organizer,
 * snippets, extra headers), so that a scenario proves the plugin projects its answers, rather than trusting Google to
 * honour a `fields` mask. A failure registered with [GoogleWorld.fail] answers with a body that names the token, so a
 * scenario proves neither ever reaches the agent.
 */
internal class RestEmulator(private val world: GoogleWorld) : GoogleTransport {
    private val mapper = jacksonObjectMapper()

    override fun send(request: GoogleRequest, token: String): GoogleResponse {
        val (operation, handler) = route(request)
        world.calls.add(operation)
        world.failure(operation)?.let { return GoogleResponse(it, "application/json", "SECRET-BODY $token") }
        return handler()
    }

    private fun route(request: GoogleRequest): Pair<String, () -> GoogleResponse> {
        val path = request.path
        val query = request.query
        EXPORT.matchEntire(path)?.let { match ->
            val id = match.groupValues[1]
            return "drive.content:$id" to { export(id, query.getValue("mimeType")) }
        }
        if (request.method == GoogleMethod.GET) {
            FILE.matchEntire(path)?.let { match ->
                val id = match.groupValues[1]
                return if (query["alt"] == "media") "drive.content:$id" to { content(id) } else "drive.get:$id" to { metadata(id) }
            }
        }
        if (path == "/drive/v3/files") return "drive.list" to { driveList(query) }
        if (path == "/upload/drive/v3/files") return "drive.upload" to { upload(request) }
        UPLOAD_UPDATE.matchEntire(path)?.let { match ->
            val id = match.groupValues[1]
            return "drive.update:$id" to { update(id, request) }
        }
        EVENT.matchEntire(path)?.let { match ->
            val (calendarId, eventId) = match.destructured
            return "calendar.get:$calendarId/$eventId" to { event(calendarId, eventId) }
        }
        EVENTS.matchEntire(path)?.let { match ->
            val calendar = match.groupValues[1]
            return if (request.method == GoogleMethod.POST) {
                "calendar.create:$calendar" to { createEvent(calendar, request) }
            } else {
                "calendar.list:$calendar" to { events(calendar, query) }
            }
        }
        if (path == "/gmail/v1/users/me/messages") return "gmail.search" to { search(query) }
        MESSAGE.matchEntire(path)?.let { match ->
            val id = match.groupValues[1]
            return "gmail.get:$id" to { message(id, query) }
        }
        if (path == "/gmail/v1/users/me/profile") return "gmail.profile" to { ok(mapOf("emailAddress" to world.account)) }
        if (path == "/gmail/v1/users/me/drafts") {
            return if (request.method == GoogleMethod.POST) "gmail.draft" to { draft(request) } else "gmail.drafts" to { drafts(query) }
        }
        DRAFT.matchEntire(path)?.let { match ->
            val id = match.groupValues[1]
            return "gmail.draftGet:$id" to { savedDraft(id, query) }
        }
        error("RestEmulator: unexpected ${request.method} $path")
    }

    // -------------------------------------------------------------------------------------------------------------
    // Drive
    // -------------------------------------------------------------------------------------------------------------

    private fun driveJson(file: WorldFile): Map<String, Any> = buildMap {
        put("id", file.id)
        put("name", file.name)
        put("mimeType", file.mimeType)
        file.sharedDrive?.let { put("driveId", it) }
        put("ownedByMe", file.sharedDrive == null && file.ownedByMe)
        put("trashed", file.trashed)
        if (!file.mimeType.startsWith(GoogleContent.GOOGLE_TYPE_PREFIX)) put("size", file.content.size.toString())
        put("modifiedTime", file.modifiedTime)
        put("webViewLink", "https://drive.google.com/file/d/${file.id}/view")
        put("isAppAuthorized", file.appAuthorized)
        file.appMarker?.let { put("appProperties", mapOf("agentosCreated" to "true", "agentosIntegration" to it)) }
        file.shortcutTarget?.let { target ->
            put("shortcutDetails", buildMap<String, String> {
                put("targetId", target)
                world.files[target]?.let { put("targetMimeType", it.mimeType) }
            })
        }
        // Raw fields the plugin never asks for and must never return.
        file.parent?.let { put("parents", listOf(it)) }
        val owner = if (file.sharedDrive == null && file.ownedByMe) world.account else "someone@example.test"
        put("owners", listOf(mapOf("emailAddress" to owner)))
    }

    private fun metadata(id: String): GoogleResponse = world.files[id]?.let { ok(driveJson(it)) } ?: NOT_FOUND

    private fun content(id: String): GoogleResponse {
        val file = world.files[id] ?: return NOT_FOUND
        return served(file, GoogleResponse(200, file.mimeType, file.content))
    }

    private fun export(id: String, format: String): GoogleResponse {
        val file = world.files[id] ?: return NOT_FOUND
        val bytes = file.exports[format] ?: return GoogleResponse(400, "", ByteArray(0))
        return served(file, GoogleResponse(200, format, bytes))
    }

    private fun served(file: WorldFile, response: GoogleResponse): GoogleResponse {
        world.afterContent?.let { hook ->
            world.afterContent = null
            hook(file)
        }
        return response
    }

    /** Understands the `q` the plugin writes: corpora, trashed, parents, mimeType, contains and `'me' in owners`. */
    private fun driveList(query: Map<String, String>): GoogleResponse {
        val q = query["q"].orEmpty()
        var candidates = world.files.values.filter { !it.trashed || "trashed = false" !in q }
        when (query["corpora"]) {
            "drive" -> candidates = candidates.filter { it.sharedDrive == query["driveId"] }
            "user" -> candidates = candidates.filter { it.sharedDrive == null && ("'me' in owners" !in q || it.ownedByMe) }
        }
        PARENT.find(q)?.let { match -> candidates = candidates.filter { it.parent == unquote(match.groupValues[1]) } }
        MIME.find(q)?.let { match -> candidates = candidates.filter { it.mimeType == unquote(match.groupValues[1]) } }
        val terms = CONTAINS.findAll(q).map { unquote(it.groupValues[1]) }.distinct().toList()
        candidates = candidates.filter { file -> terms.all { file.name.contains(it, ignoreCase = true) || file.text.contains(it, ignoreCase = true) } }
        val (items, next) = page(candidates, query["pageToken"])
        return ok(buildMap<String, Any> {
            put("files", items.map { driveJson(it) })
            next?.let { put("nextPageToken", it) }
            if (world.incompleteSearch) put("incompleteSearch", true)
        })
    }

    /** The two parts of a `multipart/related` upload: its JSON metadata and the bytes of the file. */
    private fun parts(upload: GoogleUpload): Pair<JsonNode, ByteArray> {
        val boundary = upload.contentType.substringAfter("boundary=")
        val sections = String(upload.bytes, Charsets.ISO_8859_1).split("--$boundary")
        fun body(section: String) = section.substringAfter("\r\n\r\n").removeSuffix("\r\n").toByteArray(Charsets.ISO_8859_1)
        return mapper.readTree(body(sections[1])) to body(sections[2])
    }

    private fun writtenJson(file: WorldFile): Map<String, Any> = buildMap {
        put("id", file.id)
        put("name", file.name)
        put("mimeType", file.mimeType)
        file.sharedDrive?.let { put("driveId", it) }
        put("webViewLink", "https://drive.google.com/file/d/${file.id}/view")
    }

    private fun upload(request: GoogleRequest): GoogleResponse {
        val (metadata, bytes) = parts(request.upload!!)
        val parent = metadata.path("parents").values().firstOrNull()?.asString()
        val folder = parent?.let { world.files[it] }
        val drive = folder?.sharedDrive ?: parent?.takeIf { it in world.sharedDrives }
        val file = world.file(
            world.nextId("up"), metadata.path("name").asText(), metadata.path("mimeType").asText(), drive,
            bytes = bytes, parent = folder?.id,
            uploadedBy = metadata.path("appProperties").path("agentosIntegration").takeIf { it.isTextual }?.textValue(),
        )
        return ok(writtenJson(file))
    }

    private fun update(id: String, request: GoogleRequest): GoogleResponse {
        val file = world.files[id] ?: return NOT_FOUND
        val (metadata, bytes) = parts(request.upload!!)
        metadata.path("name").takeIf { it.isTextual }?.let { file.name = it.textValue() }
        file.content = bytes
        return ok(writtenJson(file))
    }

    // -------------------------------------------------------------------------------------------------------------
    // Calendar
    // -------------------------------------------------------------------------------------------------------------

    private fun eventJson(event: WorldEvent): Map<String, Any> = buildMap {
        put("id", event.id)
        put("summary", event.summary)
        put("status", "confirmed")
        event.description?.let { put("description", it) }
        put("start", mapOf("dateTime" to event.start))
        put("end", mapOf("dateTime" to event.end))
        // Raw fields the plugin must never return.
        put("attendees", event.attendees.map { mapOf("email" to it) })
        put("organizer", mapOf("email" to "ORGANIZER-SECRET@example.test"))
        put("hangoutLink", "https://meet.google.com/SECRET-LINK")
    }

    private fun events(calendarId: String, query: Map<String, String>): GoogleResponse {
        val min = query["timeMin"]?.let { Instant.parse(it) }
        val max = query["timeMax"]?.let { Instant.parse(it) }
        val matching = world.events.filter {
            it.calendarId == calendarId && (min == null || Instant.parse(it.end) > min) && (max == null || Instant.parse(it.start) < max)
        }
        val (items, next) = page(matching, query["pageToken"])
        // The summary of an event list is the address of the owner of the calendar.
        return ok(buildMap<String, Any> {
            put("summary", world.account)
            put("items", items.map { eventJson(it) })
            next?.let { put("nextPageToken", it) }
        })
    }

    private fun event(calendarId: String, eventId: String): GoogleResponse =
        world.events.firstOrNull { it.calendarId == calendarId && it.id == eventId }?.let { ok(eventJson(it)) } ?: NOT_FOUND

    private fun createEvent(calendarId: String, request: GoogleRequest): GoogleResponse {
        val body = mapper.readTree(request.jsonBody)
        val id = world.nextId("created")
        world.createdEvents.add(
            WorldCreatedEvent(
                calendarId, body.path("summary").asText(), body.path("attendees").values().map { it.path("email").asString() },
                // Missing means Google's default, which lets guests act: the plugin must say false.
                guestsCanModify = body.path("guestsCanModify").asBoolean(true),
                guestsCanInviteOthers = body.path("guestsCanInviteOthers").asBoolean(true),
                invitationsSent = request.query["sendUpdates"] == "all",
            ),
        )
        return ok(mapOf("id" to id, "htmlLink" to "https://calendar.google.com/event?eid=$id", "start" to body.get("start"), "end" to body.get("end")))
    }

    // -------------------------------------------------------------------------------------------------------------
    // Gmail
    // -------------------------------------------------------------------------------------------------------------

    private fun search(query: Map<String, String>): GoogleResponse {
        val label = query["labelIds"]
        val q = query["q"]
        val matching = world.messages.values.filter { message ->
            (label == null || label in message.labels) &&
                (q == null || message.subject.contains(q, ignoreCase = true) || message.body.contains(q, ignoreCase = true))
        }
        val (items, next) = page(matching, query["pageToken"])
        return ok(buildMap<String, Any> {
            put("messages", items.map { mapOf("id" to it.id, "threadId" to it.threadId) })
            put("resultSizeEstimate", matching.size)
            next?.let { put("nextPageToken", it) }
        })
    }

    private fun b64(text: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun message(id: String, query: Map<String, String>): GoogleResponse {
        val message = world.messages[id] ?: return NOT_FOUND
        return ok(messageJson(message, query))
    }

    private fun drafts(query: Map<String, String>): GoogleResponse {
        val q = query["q"]
        val matching = world.savedDrafts.values.filter { q == null || it.subject.contains(q, ignoreCase = true) || it.body.contains(q, ignoreCase = true) }
        val (items, next) = page(matching, query["pageToken"])
        return ok(buildMap<String, Any> {
            put("drafts", items.map { mapOf("id" to it.id, "message" to mapOf("id" to "msg-${it.id}", "threadId" to it.threadId)) })
            put("resultSizeEstimate", matching.size)
            next?.let { put("nextPageToken", it) }
        })
    }

    /** A draft: its ID, and its message under another ID, as Gmail gives it. */
    private fun savedDraft(id: String, query: Map<String, String>): GoogleResponse {
        val message = world.savedDrafts[id] ?: return NOT_FOUND
        return ok(mapOf("id" to id, "message" to messageJson(message, query) + mapOf("id" to "msg-$id")))
    }

    private fun messageJson(message: WorldMessage, query: Map<String, String>): Map<String, Any> {
        val headers = listOf(
            mapOf("name" to "Subject", "value" to message.subject),
            mapOf("name" to "From", "value" to message.from),
            mapOf("name" to "To", "value" to message.to),
            mapOf("name" to "Date", "value" to "Mon, 1 Dec 2026 10:00:00 +0000"),
            mapOf("name" to "X-Internal", "value" to "SECRET-HEADER"),
        )
        val payload: Map<String, Any> = when {
            query["format"] != "full" -> mapOf("headers" to headers)
            message.attachment -> mapOf(
                "mimeType" to "multipart/mixed", "headers" to headers,
                "parts" to listOf(
                    mapOf("mimeType" to "text/plain", "body" to mapOf("data" to b64(message.body))),
                    mapOf("mimeType" to "application/pdf", "filename" to "ATTACHMENT-NAME.pdf", "body" to mapOf("attachmentId" to "ATT1")),
                ),
            )
            message.html -> mapOf(
                "mimeType" to "multipart/alternative", "headers" to headers,
                "parts" to listOf(
                    mapOf("mimeType" to "text/plain", "body" to mapOf("data" to b64(message.body))),
                    mapOf("mimeType" to "text/html", "body" to mapOf("data" to b64("<p>${message.body}</p>"))),
                ),
            )
            else -> mapOf("mimeType" to "text/plain", "headers" to headers, "body" to mapOf("data" to b64(message.body)))
        }
        return mapOf(
            "id" to message.id, "threadId" to message.threadId, "labelIds" to message.labels,
            "snippet" to "SNIPPET-${message.body}", "payload" to payload,
        )
    }

    private fun draft(request: GoogleRequest): GoogleResponse {
        val raw = mapper.readTree(request.jsonBody).path("message").path("raw").asText()
        val mime = String(Base64.getUrlDecoder().decode(raw), Charsets.UTF_8)
        val (head, body) = mime.split("\r\n\r\n", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val headers = head.split("\r\n").filter { ":" in it }.associate { it.substringBefore(":").lowercase() to it.substringAfter(": ") }
        fun addresses(key: String) = headers[key]?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        val text = String(Base64.getMimeDecoder().decode(body.trim()), Charsets.UTF_8).replace("\r\n", "\n")
        world.drafts.add(WorldDraft(addresses("to"), addresses("cc"), headers["subject"].orEmpty(), text))
        return ok(mapOf("id" to world.nextId("r")))
    }

    // -------------------------------------------------------------------------------------------------------------

    private fun <T> page(items: List<T>, token: String?): Pair<List<T>, String?> {
        val start = token?.removePrefix("p")?.toInt() ?: 0
        val end = minOf(items.size, start + world.pageSize)
        return items.subList(start, end) to (if (end < items.size) "p$end" else null)
    }

    private fun ok(body: Any): GoogleResponse = GoogleResponse(200, "application/json; charset=UTF-8", mapper.writeValueAsBytes(body))

    private companion object {
        val NOT_FOUND = GoogleResponse(404, "", ByteArray(0))
        val FILE = Regex("/drive/v3/files/([^/]+)")
        val EXPORT = Regex("/drive/v3/files/([^/]+)/export")
        val UPLOAD_UPDATE = Regex("/upload/drive/v3/files/([^/]+)")
        val EVENTS = Regex("/calendar/v3/calendars/([^/]+)/events")
        val EVENT = Regex("/calendar/v3/calendars/([^/]+)/events/([^/]+)")
        val MESSAGE = Regex("/gmail/v1/users/me/messages/([^/]+)")
        val DRAFT = Regex("/gmail/v1/users/me/drafts/([^/]+)")
        const val QUOTED = "'((?:[^'\\\\]|\\\\.)*)'"
        val PARENT = Regex("$QUOTED in parents")
        val MIME = Regex("mimeType = $QUOTED")
        val CONTAINS = Regex("contains $QUOTED")
        val ESCAPED = Regex("\\\\(.)")
        fun unquote(value: String) = value.replace(ESCAPED, "$1")
    }
}
