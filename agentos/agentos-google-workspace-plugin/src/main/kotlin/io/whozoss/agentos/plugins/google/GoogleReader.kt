package io.whozoss.agentos.plugins.google

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * [editMarker], when set, is the mark of the files the integration uploaded ([GoogleDriveWriter.marker]): Drive
 * metadata then says which files `drive_update` may change (`editable: true`). It is null when that tool does not exist.
 */
internal class GoogleReader(
    private val policy: GooglePolicy,
    private val transport: GoogleTransport,
    private val token: String,
    private val editMarker: String? = null,
) {
    companion object {
        /** The folder of the case exchange that downloaded Drive files go to: what `savedTo` paths start with. */
        const val DOWNLOAD_FOLDER = "google-drive"
        /** Room kept in the output budget for the metadata around an inline text and its truncation marker. */
        private const val INLINE_HEADROOM = 512
    }
    private val mapper = jacksonObjectMapper()

    /** Page and item budgets of one tool call, shared by every upstream query that call makes. */
    private class Budget { var pages = 0; var items = 0 }

    /** The status of an upstream answer, as a stable code and the bare HTTP number: never a body, a URL or a header. */
    private fun requireOk(response: GoogleResponse) = when (response.status) {
        200 -> Unit
        404 -> throw Refusal("NOT_FOUND", reason = "HTTP 404")
        else -> throw Refusal("UPSTREAM_ERROR", reason = "HTTP ${response.status}")
    }

    private fun json(path: String, query: Map<String, String> = emptyMap()): JsonNode {
        val response = transport.send(GoogleRequest(path, query), token)
        requireOk(response)
        requireGoverned(response.contentType.substringBefore(';').trim() == "application/json" && response.body.size <= GoogleRequest.METADATA_MAX_BYTES, "UPSTREAM_ERROR")
        return mapper.readTree(response.text).also { requireGoverned(it.isObject, "UPSTREAM_ERROR") }
    }
    private fun projected(node: JsonNode, keys: List<String>): JsonNode = mapper.createObjectNode().apply {
        keys.forEach { key -> node.get(key)?.let { value ->
            requireGoverned(value.isValueNode, "UPSTREAM_ERROR")
            set<JsonNode>(key, value)
        } }
    }
    private fun text(node: JsonNode, key: String): String {
        requireGoverned(node.has(key) && node.get(key).isTextual && node.get(key).textValue().isNotBlank(), "UPSTREAM_ERROR")
        return node.get(key).textValue()
    }
    /**
     * Full pagination is internal. No result escapes until all pages and checks succeed.
     * [counts] tells which upstream items use the item budget: a Drive list only counts the files the policy lets
     * through, so what the policy hides never eats the budget.
     */
    private fun pages(path: String, key: String, query: Map<String, String>, budget: Budget = Budget(), counts: (JsonNode) -> Boolean = { true }): List<JsonNode> {
        val items = mutableListOf<JsonNode>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            requireGoverned(budget.pages++ < policy.maxPages, "LIMIT_EXCEEDED")
            val page = json(path, query + (cursor?.let { mapOf("pageToken" to it) } ?: emptyMap()))
            requireGoverned(!page.has("incompleteSearch") || (page.get("incompleteSearch").isBoolean && !page.get("incompleteSearch").booleanValue()), "UPSTREAM_ERROR")
            requireGoverned(!page.has(key) || page.get(key).isArray, "UPSTREAM_ERROR")
            page.get(key)?.forEach { item ->
                requireGoverned(item.isObject, "UPSTREAM_ERROR")
                items.add(item)
                requireGoverned(!counts(item) || ++budget.items <= policy.maxItems, "LIMIT_EXCEEDED")
            }
            cursor = page.get("nextPageToken")?.let { value ->
                requireGoverned(value.isTextual && value.textValue().length in 1..2048 && value.textValue().none { it.isISOControl() }, "UPSTREAM_ERROR")
                value.textValue().also { requireGoverned(seen.add(it), "UPSTREAM_ERROR") }
            }
        } while (cursor != null)
        return items
    }
    // isAppAuthorized and appProperties tell whether this integration uploaded the file (see GoogleDriveWriter.editable).
    private val driveFields = "id,name,mimeType,driveId,ownedByMe,trashed,size,modifiedTime,webViewLink,isAppAuthorized,appProperties,shortcutDetails(targetId,targetMimeType)"
    /** Whether [file] passes the read policy. Used by [GoogleDriveWriter] too: it writes only where it may read. */
    fun driveAllowed(file: JsonNode): Boolean {
        text(file, "id"); text(file, "mimeType")
        requireGoverned(!file.has("trashed") || file.get("trashed").isBoolean, "UPSTREAM_ERROR")
        val drive = file.get("driveId")
        requireGoverned(drive == null || (drive.isTextual && drive.textValue().isNotBlank()), "UPSTREAM_ERROR")
        requireGoverned(!file.has("ownedByMe") || file.get("ownedByMe").isBoolean, "UPSTREAM_ERROR")
        return !file.path("trashed").asBoolean(false) && when (drive) {
            null -> policy.myDrive && file.path("ownedByMe").asBoolean(false)
            else -> drive.textValue() in policy.allowedDrives && drive.textValue() !in policy.blockedDrives
        }
    }
    /** The live metadata of one file, refused unless it passes the read policy. */
    fun driveFile(id: String): JsonNode {
        GooglePolicy.id(id)
        val file = json("/drive/v3/files/$id", mapOf("fields" to driveFields, "supportsAllDrives" to "true"))
        requireGoverned(text(file, "id") == id, "UPSTREAM_ERROR")
        requireGoverned(driveAllowed(file))
        return file
    }
    /** The file a read is about: the file itself, or the target of a shortcut once the target passes the policy too. */
    private fun readable(file: JsonNode): JsonNode = when (text(file, "mimeType")) {
        GoogleContent.SHORTCUT -> {
            val details = file.get("shortcutDetails") ?: throw Refusal("UPSTREAM_ERROR")
            val target = driveFile(text(details, "targetId").also { GooglePolicy.id(it) })
            // Deliberately no recursive shortcut traversal.
            requireGoverned(text(target, "mimeType") != GoogleContent.SHORTCUT, "UNSUPPORTED", reason = "a shortcut to a shortcut is not followed")
            target
        }
        else -> file
    }
    private fun checkShortcut(file: JsonNode): Boolean { readable(file); return true }
    private fun driveMetadata(file: JsonNode): JsonNode {
        val metadata = projected(file, listOf("id", "name", "mimeType", "size", "modifiedTime", "webViewLink")) as ObjectNode
        if (editMarker != null && GoogleDriveWriter.editable(policy, file, editMarker)) metadata.put("editable", true)
        return metadata
    }
    private fun quoted(value: String) = "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"
    private fun driveList(args: JsonNode): JsonNode {
        requireGoverned(policy.myDrive || policy.allowedDrives.isNotEmpty())
        val filters = mutableListOf("trashed = false")
        // A keyword is looked for in the name and in the content: what a user means by "search my Drive".
        args.get("query")?.textValue()?.let { filters.add("(name contains ${quoted(it)} or fullText contains ${quoted(it)})") }
        args.get("fullText")?.textValue()?.let { filters.add("fullText contains ${quoted(it)}") }
        args.get("mimeType")?.textValue()?.let {
            requireGoverned(GoogleContent.MIME_TYPE.matches(it), "INVALID_INPUT", reason = "mimeType must be a bare MIME type such as application/pdf")
            filters.add("mimeType = '$it'")
        }
        // A folder is browsed only once it passes the policy itself, and then only its own drive is asked.
        val folder = args.get("folderId")?.textValue()?.let { id ->
            driveFile(id).also {
                requireGoverned(text(it, "mimeType") == GoogleContent.FOLDER, "INVALID_INPUT", reason = "folderId must be the ID of a folder")
                filters.add("${quoted(id)} in parents")
            }
        }
        val q = filters.joinToString(" and ")
        val common = mapOf("q" to q, "pageSize" to "100", "spaces" to "drive", "supportsAllDrives" to "true", "fields" to "nextPageToken,incompleteSearch,files($driveFields)")
        val folderDrive = folder?.get("driveId")?.textValue()
        val drives = if (folder == null) policy.allowedDrives.toList() else listOfNotNull(folderDrive)
        // Shared drives are not reliably returned by the user corpus: each allowed one is asked for explicitly,
        // and My Drive is asked for (without the shared drives) only when it is allowed.
        val perSharedDrive = drives.map { id -> common + mapOf("corpora" to "drive", "driveId" to id, "includeItemsFromAllDrives" to "true") }
        // My Drive is asked for only the files I own: what others shared into it is denied anyway.
        val askMyDrive = policy.myDrive && (folder == null || folderDrive == null)
        val myDrive = if (askMyDrive) listOf(common + mapOf("q" to "$q and 'me' in owners", "corpora" to "user", "includeItemsFromAllDrives" to "false")) else emptyList()
        val budget = Budget()
        val files = (perSharedDrive + myDrive).flatMap { pages("/drive/v3/files", "files", it, budget) { file -> driveAllowed(file) } }
        val result = files.filter { file ->
            driveAllowed(file) && try { checkShortcut(file) } catch (e: Refusal) {
                // A shortcut whose target is missing or not readable is left out; any other failure fails the list.
                when (e.code) { "POLICY_DENIED", "UNSUPPORTED", "NOT_FOUND" -> false; else -> throw e }
            }
        }.distinctBy { text(it, "id") }.map { driveMetadata(it) }
        return mapper.createObjectNode().set<JsonNode>("files", mapper.valueToTree(result))
    }

    /**
     * Reads any allowed file. A Google type is exported (its default format, or the one asked for among those Google
     * offers for it); any other file is downloaded as it is. The policy facts are fetched again after the content and
     * the content is discarded, before anything is returned or written, if they changed or no longer pass.
     *
     * Text is returned inline when it fits the output budget. Otherwise, and for every binary file, it is saved to the
     * case exchange when a download directory is configured; without one, text is truncated with a marker and a binary
     * file is refused. One file the agent may read is not a list, so a cut is not a partial authorization claim.
     */
    private fun driveRead(args: JsonNode): JsonNode {
        val id = args.get("fileId").textValue()
        val requested = args.get("format")?.textValue()
        val file = readable(driveFile(id))
        val mime = text(file, "mimeType")
        requireGoverned(mime != GoogleContent.FOLDER, "UNSUPPORTED", reason = "a folder has no content: list it with drive_list and folderId")
        val fileId = text(file, "id")
        val (request, expected) = if (mime.startsWith(GoogleContent.GOOGLE_TYPE_PREFIX)) {
            val formats = GoogleContent.EXPORTS[mime]
                ?: throw Refusal("UNSUPPORTED", reason = "Google cannot export this type of file (forms, sites, maps...)")
            // A Sheet exported as CSV loses every tab but the first: with somewhere to save it, xlsx keeps them all.
            val format = requested ?: if (mime == GoogleContent.SPREADSHEET && policy.downloadDirectory != null) GoogleContent.XLSX else formats.first()
            requireGoverned(format in formats, "INVALID_INPUT", reason = "format must be one of: ${formats.joinToString(", ")}")
            GoogleRequest("/drive/v3/files/$fileId/export", mapOf("mimeType" to format), content = true, maxBytes = policy.maxDownloadBytes) to format
        } else {
            requireGoverned(requested == null || requested == mime, "UNSUPPORTED",
                reason = "format only applies to Google Docs, Sheets, Slides and Drawings; other files are read as they are")
            GoogleRequest("/drive/v3/files/$fileId", mapOf("alt" to "media", "supportsAllDrives" to "true"), content = true, maxBytes = policy.maxDownloadBytes) to mime
        }
        // Known before the download: a binary file with nowhere to save it is refused without fetching its content.
        requireGoverned(GoogleContent.isTextual(expected) || policy.downloadDirectory != null, "UNSUPPORTED",
            reason = "this file is binary ($expected): set drive.downloadDirectory to {{CASE_EXCHANGE}} to read it")
        val response = transport.send(request, token)
        requireOk(response)
        val after = readable(driveFile(id))
        requireGoverned(after == file, "UPSTREAM_ERROR", reason = "the file changed while it was read; read it again")
        val type = response.contentType.substringBefore(';').trim().ifEmpty { expected }
        val result = mapper.createObjectNode().put("id", fileId).put("name", file.path("name").asText("")).put("mimeType", mime)
        if (type != mime) result.put("format", type)
        return when {
            GoogleContent.isTextual(type) -> inlineOrSaved(result, response, file, type)
            policy.downloadDirectory != null -> saved(result, response, file, type)
            else -> throw Refusal("UNSUPPORTED", reason = "this file is binary ($type): set drive.downloadDirectory to {{CASE_EXCHANGE}} to read it")
        }
    }

    private fun inlineOrSaved(result: ObjectNode, response: GoogleResponse, file: JsonNode, type: String): JsonNode {
        val content = response.text
        val budget = policy.maxOutputChars - INLINE_HEADROOM
        val inline = result.deepCopy().put("text", content)
        return when {
            inline.toString().length <= budget -> inline
            policy.downloadDirectory != null -> saved(result, response, file, type)
            else -> {
                // The longest prefix whose JSON fits: escaping can make the JSON longer than the text.
                var shown = minOf(content.length, budget)
                var node: ObjectNode
                do {
                    node = result.deepCopy().put("truncated", true).put("text", content.take(shown) +
                        "... [truncated: showing $shown of ${content.length} chars; set drive.downloadDirectory to {{CASE_EXCHANGE}} to read the whole file]")
                    shown = shown * 3 / 4
                } while (node.toString().length > policy.maxOutputChars && shown > 0)
                node
            }
        }
    }

    /** Writes the file under the download folder of the case exchange, atomically, and answers its relative path. */
    private fun saved(result: ObjectNode, response: GoogleResponse, file: JsonNode, type: String): JsonNode {
        val root = policy.downloadDirectory?.let { runCatching { Path.of(it) }.getOrNull() }
        // The saved token is resolved by the service for each run; an unresolved one is never used as a path.
        requireGoverned(root != null && root.isAbsolute, "UNSUPPORTED", reason = "the case exchange is not available to this run")
        val folder = root!!.resolve(DOWNLOAD_FOLDER).normalize()
        val name = GoogleContent.fileName(text(file, "id"), file.path("name").asText(""), GoogleContent.extension(type))
        val target = folder.resolve(name).normalize()
        requireGoverned(target.parent == folder, "UNSUPPORTED")
        Files.createDirectories(folder)
        val temporary = Files.createTempFile(folder, ".download-", ".part")
        try {
            Files.write(temporary, response.body)
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temporary)
        }
        return result.put("savedTo", "$DOWNLOAD_FOLDER/$name").put("bytes", response.body.size)
            .put("hint", "Open it with the case exchange file tools: readDocument (docx), readAsImage (pdf, pptx, images), readSpreadsheet (xlsx), readFile (text).")
    }
    private fun calendarEvent(node: JsonNode): JsonNode {
        GooglePolicy.id(text(node, "id"))
        return mapper.createObjectNode().apply {
            val flat = projected(node, listOf("id", "summary", "description", "location", "status"))
            flat.properties().forEach { (k, v) -> set<JsonNode>(k, v) }
            listOf("start", "end").forEach { key -> node.get(key)?.let {
                requireGoverned(it.isObject, "UPSTREAM_ERROR")
                set<JsonNode>(key, projected(it, listOf("date", "dateTime", "timeZone")))
            } }
        }
    }
    private fun calendar(operation: GoogleOperation, args: JsonNode): JsonNode {
        val calendarId = args.get("calendarId").textValue()
        requireGoverned(calendarId in policy.calendars || (policy.myCalendar && calendarId == GooglePolicy.MY_CALENDAR))
        val path = "/calendar/v3/calendars/$calendarId/events"
        return when (operation) {
            GoogleOperation.CALENDAR_GET -> {
                val id = args.get("eventId").textValue()
                val event = json("$path/$id", mapOf("fields" to "id,summary,description,location,status,start,end"))
                requireGoverned(text(event, "id") == id, "UPSTREAM_ERROR")
                calendarEvent(event)
            }
            else -> {
                val min = java.time.OffsetDateTime.parse(args.get("timeMin").textValue()).toInstant()
                val max = java.time.OffsetDateTime.parse(args.get("timeMax").textValue()).toInstant()
                requireGoverned(max > min && java.time.Duration.between(min, max) <= java.time.Duration.ofDays(31), "INVALID_INPUT")
                val events = pages(path, "items", mapOf("timeMin" to min.toString(), "timeMax" to max.toString(), "maxResults" to "100", "singleEvents" to "true", "fields" to "nextPageToken,items(id,summary,description,location,status,start,end)"))
                mapper.createObjectNode().set<JsonNode>("events", mapper.valueToTree(events.map { calendarEvent(it) }.distinct()))
            }
        }
    }
    /**
     * The required labels, when listed, narrow the mailbox: a message is readable only if it carries all of them,
     * checked on the live message at every access. None listed: every message of the connected mailbox is readable.
     * Labels are user-mutable, so they are a filter and not a confidentiality boundary.
     */
    private fun message(id: String, full: Boolean = false): JsonNode {
        GooglePolicy.id(id)
        val message = json("/gmail/v1/users/me/messages/$id", mapOf("format" to if (full) "full" else "metadata", "fields" to if (full) "id,labelIds,payload" else "id,labelIds,payload(headers)"))
        requireGoverned(text(message, "id") == id, "UPSTREAM_ERROR")
        val labels = message.get("labelIds")
        requireGoverned(labels != null && labels.isArray && labels.all { it.isTextual }, "UPSTREAM_ERROR")
        requireGoverned(labels!!.map { it.textValue() }.containsAll(policy.labels))
        return message
    }
    private fun messageMetadata(node: JsonNode): JsonNode {
        val payload = node.get("payload") ?: throw Refusal("UPSTREAM_ERROR")
        requireGoverned(payload.isObject, "UPSTREAM_ERROR")
        val headers = payload.get("headers")
        requireGoverned(headers == null || headers.isArray, "UPSTREAM_ERROR")
        val result = mapper.createObjectNode().put("id", text(node, "id"))
        val safe = mapper.createObjectNode()
        headers?.forEach { header ->
            val name = text(header, "name").lowercase()
            if (name in setOf("subject", "from", "to", "date")) safe.put(name, text(header, "value"))
        }
        result.set<JsonNode>("headers", safe)
        // Label IDs are selection facts only; do not return unselected labels.
        return result
    }
    private fun gmail(operation: GoogleOperation, args: JsonNode): JsonNode = when (operation) {
        GoogleOperation.GMAIL_SEARCH -> {
            // With labels, the list is narrowed by the first one and the live labels of every candidate are checked for
            // all of them. Without, the whole mailbox is searched.
            val query = mapOf("maxResults" to "100", "fields" to "nextPageToken,messages(id)") +
                (policy.labels.firstOrNull()?.let { mapOf("labelIds" to it) } ?: emptyMap()) +
                (args.get("query")?.let { mapOf("q" to it.textValue()) } ?: emptyMap())
            val candidates = pages("/gmail/v1/users/me/messages", "messages", query)
            val selected = candidates.map { text(it, "id") }.distinct().mapNotNull { id ->
                try { messageMetadata(message(id)) } catch (e: Refusal) {
                    if (e.code == "POLICY_DENIED") null else throw e
                }
            }
            mapper.createObjectNode().set<JsonNode>("messages", mapper.valueToTree(selected))
        }
        GoogleOperation.GMAIL_METADATA -> messageMetadata(message(args.get("messageId").textValue()))
        else -> {
            val id = args.get("messageId").textValue()
            val before = message(id, true)
            val payload = before.get("payload") ?: throw Refusal("UPSTREAM_ERROR")
            requireGoverned(text(payload, "mimeType") == "text/plain" && !payload.has("parts") && !payload.path("body").has("attachmentId"), "UNSUPPORTED")
            val encoded = text(payload.path("body"), "data")
            requireGoverned(encoded.length <= policy.maxOutputChars, "LIMIT_EXCEEDED")
            val bytes = java.util.Base64.getUrlDecoder().decode(encoded)
            val content = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            requireGoverned(content.length <= policy.maxOutputChars / 2, "LIMIT_EXCEEDED")
            val after = message(id, true)
            requireGoverned(before == after, "UPSTREAM_ERROR")
            (messageMetadata(before) as com.fasterxml.jackson.databind.node.ObjectNode).put("text", content)
        }
    }
    fun execute(operation: GoogleOperation, args: JsonNode): JsonNode = when (operation) {
        GoogleOperation.DRIVE_LIST -> driveList(args)
        GoogleOperation.DRIVE_METADATA -> driveFile(args.get("fileId").textValue()).also { checkShortcut(it) }.let { driveMetadata(it) }
        GoogleOperation.DRIVE_READ -> driveRead(args)
        GoogleOperation.CALENDAR_LIST, GoogleOperation.CALENDAR_GET -> calendar(operation, args)
        GoogleOperation.GMAIL_SEARCH, GoogleOperation.GMAIL_METADATA, GoogleOperation.GMAIL_READ -> gmail(operation, args)
        // The writes belong to GoogleWriter and GoogleDriveWriter: the reader never sends a POST.
        GoogleOperation.GMAIL_DRAFT_CREATE, GoogleOperation.CALENDAR_EVENT_CREATE,
        GoogleOperation.DRIVE_UPLOAD, GoogleOperation.DRIVE_UPDATE -> throw Refusal("UNSUPPORTED")
    }
}
