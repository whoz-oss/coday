package io.whozoss.agentos.plugins.google

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.plugins.google.mcp.McpTransport
import java.time.OffsetDateTime
import java.util.Base64

/**
 * Answers the plugin as the Google Workspace MCP servers would (`/mcp/v1self`), from a [GoogleWorld]: one JSON-RPC
 * `tools/call` per POST, the tool result as `structuredContent`, the field names of the MCP servers (`title`,
 * `fileSize`, `viewUrl`, `sharedDriveId`, `owner`, `sender`, `toRecipients`, `plaintextBody`...).
 *
 * Like [RestEmulator], it returns more than the plugin may show (content snippets, owners, attendees, organizer,
 * attachments, thread IDs), so a scenario proves the plugin projects what it hands to an agent. It records the same
 * semantic operations in [GoogleWorld.calls], and a failure registered with [GoogleWorld.fail] is an HTTP status.
 *
 * Every MCP server is answered by this one emulator: the tool names of the servers the plugin calls do not overlap.
 */
internal class McpEmulator(private val world: GoogleWorld) : McpTransport {
    private val mapper = jacksonObjectMapper()

    /** The tools the emulator knows. Any other name is an error of the plugin, not a refusal of Google. */
    val known = setOf(
        "search_files", "get_file_metadata", "download_file_content", "list_events", "get_event", "create_event",
        "search_threads", "get_thread", "get_message", "list_drafts", "get_draft", "create_draft", "get_user_profile",
    )

    override fun post(body: String, token: String, maxBytes: Long, long: Boolean): GoogleResponse {
        val message = mapper.readTree(body)
        check(message.path("jsonrpc").asText() == "2.0" && message.path("method").asText() == "tools/call") { "not a tools/call: $body" }
        val tool = message.path("params").path("name").asText()
        check(tool in known) { "McpEmulator: unexpected tool $tool" }
        val args = message.path("params").path("arguments")
        val (operation, handler) = route(tool, args)
        world.calls.add(operation)
        world.failure(operation)?.let { return GoogleResponse(it, "application/json", "SECRET-BODY $token") }
        val result: ObjectNode = when (val outcome = handler()) {
            null -> mapper.createObjectNode().put("isError", true).also {
                it.putArray("content").addObject().put("type", "text").put("text", "NOT_FOUND: SECRET-DETAIL")
            }
            else -> mapper.createObjectNode().also { it.set<JsonNode>("structuredContent", mapper.valueToTree(outcome)) }
        }
        val answer = mapper.createObjectNode().put("jsonrpc", "2.0").put("id", message.path("id").asInt())
        answer.set<JsonNode>("result", result)
        return GoogleResponse(200, "application/json", mapper.writeValueAsBytes(answer))
    }

    /** The semantic operation (same names as [RestEmulator]) and what answers it; a null answer is a missing object. */
    private fun route(tool: String, args: JsonNode): Pair<String, () -> Any?> = when (tool) {
        "get_file_metadata" -> {
            val id = args.path("fileId").asText()
            if (id == "root") "drive.account" to { mapOf("id" to "root", "title" to "My Drive", "mimeType" to GoogleContent.FOLDER, "owner" to world.account) }
            else "drive.get:$id" to { world.files[id]?.let { fileJson(it) } }
        }
        "search_files" -> "drive.list" to { searchFiles(args) }
        "download_file_content" -> args.path("fileId").asText().let { id -> "drive.content:$id" to { download(id, args) } }
        "list_events" -> args.path("calendarId").asText("primary").let { calendar -> "calendar.list:$calendar" to { listEvents(calendar, args) } }
        "get_event" -> {
            val calendar = args.path("calendarId").asText("primary")
            val id = args.path("eventId").asText()
            "calendar.get:$calendar/$id" to { world.events.firstOrNull { it.calendarId == calendar && it.id == id }?.let { eventJson(it) } }
        }
        "create_event" -> args.path("calendarId").asText("primary").let { calendar -> "calendar.create:$calendar" to { createEvent(calendar, args) } }
        "search_threads" -> "gmail.search" to { searchThreads(args) }
        "get_thread" -> args.path("threadId").asText().let { id -> "gmail.thread:$id" to { thread(id) } }
        "get_message" -> args.path("messageId").asText().let { id -> "gmail.get:$id" to { world.messages[id]?.let { messageJson(it, args.path("messageFormat").asText()) } } }
        "create_draft" -> "gmail.draft" to { createDraft(args) }
        "list_drafts" -> "gmail.drafts" to { listDrafts(args) }
        "get_draft" -> args.path("draftId").asText().let { id -> "gmail.draftGet:$id" to { world.savedDrafts[id]?.let { messageJson(it, args.path("messageFormat").asText()) } } }
        else -> "people.profile" to { mapOf("name" to "Connected", "emailAddress" to world.account) }
    }

    // -------------------------------------------------------------------------------------------------------------
    // Drive
    // -------------------------------------------------------------------------------------------------------------

    private fun fileJson(file: WorldFile): Map<String, Any> = buildMap {
        put("id", file.id)
        put("title", file.name)
        put("mimeType", file.mimeType)
        file.sharedDrive?.let { put("sharedDriveId", it) }
        put("trashed", file.trashed)
        if (!file.mimeType.startsWith(GoogleContent.GOOGLE_TYPE_PREFIX)) put("fileSize", file.content.size.toString())
        put("modifiedTime", file.modifiedTime)
        put("viewUrl", "https://drive.google.com/file/d/${file.id}/view")
        put("owner", if (file.sharedDrive == null && file.ownedByMe) world.account else "someone@example.test")
        file.shortcutTarget?.let { put("shortcutDetails", mapOf("targetId" to it)) }
        // Raw fields the plugin never asks for and must never return.
        file.parent?.let { put("parentId", it) }
        put("contentSnippet", "SECRET-SNIPPET")
    }

    /** Understands the query the plugin writes: ancestors, parentId, owner, mimeType, trashed and contains. */
    private fun searchFiles(args: JsonNode): Map<String, Any> {
        val q = args.path("query").asText()
        check(args.path("excludeContentSnippets").asBoolean(false)) { "the plugin must not ask for content snippets" }
        var candidates = world.files.values.filter { !it.trashed || "trashed = false" !in q }
        ANCESTOR.find(q)?.let { match -> candidates = candidates.filter { it.sharedDrive == unquote(match.groupValues[1]) } }
        if ("owner = 'me'" in q) candidates = candidates.filter { it.sharedDrive == null && it.ownedByMe }
        PARENT.find(q)?.let { match -> candidates = candidates.filter { it.parent == unquote(match.groupValues[1]) } }
        MIME.find(q)?.let { match -> candidates = candidates.filter { it.mimeType == unquote(match.groupValues[1]) } }
        val terms = CONTAINS.findAll(q).map { unquote(it.groupValues[1]) }.distinct().toList()
        candidates = candidates.filter { file -> terms.all { file.name.contains(it, ignoreCase = true) || file.text.contains(it, ignoreCase = true) } }
        val (items, next) = page(candidates, args.path("pageToken").takeIf { it.isTextual }?.textValue())
        return buildMap {
            put("files", items.map { fileJson(it) })
            next?.let { put("nextPageToken", it) }
        }
    }

    private fun download(id: String, args: JsonNode): Map<String, Any>? {
        val file = world.files[id] ?: return null
        val format = args.path("exportMimeType").takeIf { it.isTextual }?.textValue()
        val bytes = if (file.mimeType.startsWith(GoogleContent.GOOGLE_TYPE_PREFIX)) {
            file.exports[format ?: "text/plain"] ?: return null
        } else {
            file.content
        }
        world.afterContent?.let { hook ->
            world.afterContent = null
            hook(file)
        }
        return mapOf("id" to file.id, "title" to file.name, "mimeType" to file.mimeType, "content" to Base64.getEncoder().encodeToString(bytes))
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
        put("conferenceUrl", "https://meet.google.com/SECRET-LINK")
        put("htmlLink", "https://calendar.google.com/event?eid=${event.id}")
    }

    private fun listEvents(calendarId: String, args: JsonNode): Map<String, Any> {
        val min = args.path("startTime").takeIf { it.isTextual }?.let { OffsetDateTime.parse(it.textValue()).toInstant() }
        val max = args.path("endTime").takeIf { it.isTextual }?.let { OffsetDateTime.parse(it.textValue()).toInstant() }
        val matching = world.events.filter {
            it.calendarId == calendarId && (min == null || OffsetDateTime.parse(it.end).toInstant() > min) &&
                (max == null || OffsetDateTime.parse(it.start).toInstant() < max)
        }
        val (items, next) = page(matching, args.path("pageToken").takeIf { it.isTextual }?.textValue())
        // As with the REST API, the summary of the event list of the primary calendar is the address of its owner.
        return buildMap {
            put("summary", world.account)
            put("events", items.map { eventJson(it) })
            next?.let { put("nextPageToken", it) }
        }
    }

    private fun createEvent(calendarId: String, args: JsonNode): Map<String, Any> {
        check(!args.path("addGoogleMeetUrl").asBoolean(false) && !args.has("attachments") && !args.has("visibility")) { "unexpected event options" }
        val permissions = args.path("guestPermissions")
        val id = world.nextId("created")
        world.createdEvents.add(
            WorldCreatedEvent(
                calendarId, args.path("summary").asText(), args.path("attendees").map { it.path("email").asText() },
                // Missing means Google's default, which lets guests act: the plugin must say false.
                guestsCanModify = permissions.path("guestsCanModify").asBoolean(true),
                guestsCanInviteOthers = permissions.path("guestsCanInviteOthers").asBoolean(true),
                invitationsSent = args.path("notificationLevel").asText("ALL") == "ALL",
            ),
        )
        fun end(key: String): Map<String, String> = if (args.path("allDay").asBoolean(false)) {
            mapOf("date" to args.path(key).asText().substringBefore('T'))
        } else {
            mapOf("dateTime" to args.path(key).asText())
        }
        return mapOf("id" to id, "htmlLink" to "https://calendar.google.com/event?eid=$id", "start" to end("startTime"), "end" to end("endTime"))
    }

    // -------------------------------------------------------------------------------------------------------------
    // Gmail
    // -------------------------------------------------------------------------------------------------------------

    private fun searchThreads(args: JsonNode): Map<String, Any> {
        val q = args.path("query").takeIf { it.isTextual }?.textValue()
        val matching = world.messages.values.filter { message ->
            q == null || message.subject.contains(q, ignoreCase = true) || message.body.contains(q, ignoreCase = true)
        }
        val (items, next) = page(matching, args.path("pageToken").takeIf { it.isTextual }?.textValue())
        return buildMap {
            put("threads", items.map { message ->
                mapOf("id" to message.threadId, "messageCount" to 1, "messages" to listOf(mapOf("id" to message.id, "snippet" to "SNIPPET-${message.body}")))
            })
            next?.let { put("nextPageToken", it) }
        }
    }

    private fun thread(threadId: String): Map<String, Any>? {
        val messages = world.messages.values.filter { it.threadId == threadId }.takeIf { it.isNotEmpty() } ?: return null
        return mapOf("id" to threadId, "messageCount" to messages.size, "messages" to messages.map { mapOf("id" to it.id) })
    }

    private fun messageJson(message: WorldMessage, format: String): Map<String, Any> = buildMap {
        put("id", message.id)
        put("threadId", message.threadId)
        put("subject", message.subject)
        put("sender", message.from)
        put("toRecipients", listOf(message.to))
        put("date", "2026-12-01T10:00:00Z")
        put("labelIds", message.labels)
        put("snippet", "SNIPPET-${message.body}")
        if (format == "PLAIN_TEXT" || format == "FULL_CONTENT") {
            // Google gives the plain-text part, or converts the HTML to text when there is none.
            put("plaintextBody", message.body)
            if (message.attachment) {
                put("attachmentIds", listOf("ATT1"))
                put("attachments", listOf(mapOf("id" to "ATT1", "filename" to "ATTACHMENT-NAME.pdf", "mimeType" to "application/pdf")))
            }
        }
    }

    private fun listDrafts(args: JsonNode): Map<String, Any> {
        val q = args.path("query").takeIf { it.isTextual }?.textValue()
        val matching = world.savedDrafts.values.filter { q == null || it.subject.contains(q, ignoreCase = true) || it.body.contains(q, ignoreCase = true) }
        val (items, next) = page(matching, args.path("pageToken").takeIf { it.isTextual }?.textValue())
        return buildMap {
            put("drafts", items.map { mapOf("id" to it.id, "threadId" to it.threadId, "toRecipients" to listOf(it.to)) })
            next?.let { put("nextPageToken", it) }
        }
    }

    private fun createDraft(args: JsonNode): Map<String, Any> {
        check(!args.has("bcc") && !args.has("htmlBody") && !args.has("attachments") && !args.has("replyToMessageId")) { "unexpected draft options" }
        world.drafts.add(WorldDraft(
            args.path("to").map { it.asText() }, args.path("cc").map { it.asText() }, args.path("subject").asText(), args.path("body").asText(),
        ))
        return mapOf("id" to world.nextId("r"), "threadId" to "SECRET-THREAD")
    }

    // -------------------------------------------------------------------------------------------------------------

    private fun <T> page(items: List<T>, token: String?): Pair<List<T>, String?> {
        val start = token?.removePrefix("p")?.toInt() ?: 0
        val end = minOf(items.size, start + world.pageSize)
        return items.subList(start, end) to (if (end < items.size) "p$end" else null)
    }

    private companion object {
        const val QUOTED = "'((?:[^'\\\\]|\\\\.)*)'"
        val ANCESTOR = Regex("$QUOTED in ancestors")
        val PARENT = Regex("parentId = $QUOTED")
        val MIME = Regex("mimeType = $QUOTED")
        val CONTAINS = Regex("contains $QUOTED")
        val ESCAPED = Regex("\\\\(.)")
        fun unquote(value: String) = value.replace(ESCAPED, "$1")
    }
}
