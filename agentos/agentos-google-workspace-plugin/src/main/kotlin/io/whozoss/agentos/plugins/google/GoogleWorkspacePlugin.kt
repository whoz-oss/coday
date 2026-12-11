package io.whozoss.agentos.plugins.google

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.plugins.google.calendar.CalendarReader
import io.whozoss.agentos.plugins.google.calendar.McpCalendarGateway
import io.whozoss.agentos.plugins.google.calendar.RestCalendarGateway
import io.whozoss.agentos.plugins.google.drive.DriveReader
import io.whozoss.agentos.plugins.google.drive.McpDriveGateway
import io.whozoss.agentos.plugins.google.drive.RestDriveGateway
import io.whozoss.agentos.plugins.google.gmail.GmailReader
import io.whozoss.agentos.plugins.google.gmail.McpGmailGateway
import io.whozoss.agentos.plugins.google.gmail.RestGmailGateway
import io.whozoss.agentos.plugins.google.mcp.McpClient
import io.whozoss.agentos.plugins.google.mcp.McpTools
import io.whozoss.agentos.plugins.google.mcp.McpTransport
import io.whozoss.agentos.sdk.tool.*
import io.whozoss.agentos.sdk.credential.CredentialType
import org.pf4j.Plugin
import org.pf4j.Extension

class GoogleWorkspacePlugin : Plugin() {
    override fun start() { GoogleNetwork.start() }
    override fun stop() { GoogleNetwork.stop() }
}

/**
 * The only methods the plugin knows. A POST exists for the two JSON write routes and the Drive upload, a PATCH for the
 * Drive content update only (see [GoogleHttpTransport]).
 */
enum class GoogleMethod { GET, POST, PATCH }

/**
 * A `multipart/related` body the plugin built itself ([GoogleDriveWriter.multipart]): its JSON metadata part, then the
 * bytes of the file. Never text given by an agent as such.
 */
class GoogleUpload(val contentType: String, val bytes: ByteArray)

/**
 * A curated request; no caller-controlled origin, headers, method or body: the plugin builds every one of them.
 *
 * [content] marks a request for the content of a file (export, `alt=media`): any content type is accepted and the
 * body may be as large as [maxBytes]. A metadata request accepts JSON only, capped at [METADATA_MAX_BYTES].
 * [jsonBody] is the JSON the plugin serialized for a [GoogleMethod.POST], never text given by an agent as such.
 * [upload] is the multipart body of a Drive upload or update; a request carries one of the two bodies at most.
 */
data class GoogleRequest(
    val path: String,
    val query: Map<String, String> = emptyMap(),
    val content: Boolean = false,
    val maxBytes: Long = METADATA_MAX_BYTES,
    val method: GoogleMethod = GoogleMethod.GET,
    val jsonBody: String? = null,
    val upload: GoogleUpload? = null,
) {
    companion object {
        const val METADATA_MAX_BYTES = 262144L
        const val MAX_REQUEST_BODY_BYTES = 262144
        /** The largest file of an upload ([GooglePolicy.MAX_UPLOAD_BYTES]) and room for its metadata part. */
        const val MAX_UPLOAD_REQUEST_BYTES = 5 * 1024 * 1024 + 262144
    }
}

/**
 * The raw bytes of an answer: a file may be binary, so the body is decoded only once it is known to be text.
 * [refusalDetail] is what Google said about a refused token, reduced to its codes and the scopes it names (see
 * [GoogleMcpHttpTransport]): never its text.
 */
class GoogleResponse(val status: Int, val contentType: String, val body: ByteArray, val refusalDetail: String? = null) {
    constructor(status: Int, contentType: String, body: String) : this(status, contentType, body.toByteArray(Charsets.UTF_8))

    /** The body decoded with the charset of the content type, UTF-8 when it names none. */
    val text: String get() = String(body, GoogleContent.charsetOf(contentType))
}
fun interface GoogleTransport { fun send(request: GoogleRequest, token: String): GoogleResponse }
/**
 * [field] is a schema path built from constant keys and indexes only, [reason] a constant sentence: neither is
 * ever built from a configuration value.
 */
internal class Refusal(val code: String, val field: String? = null, val reason: String? = null) : RuntimeException(code)

/**
 * Raised by [GoogleWorkspaceToolProvider.provideTools]. Its message carries the stable code and the path of the
 * offending field (e.g. `calendar.allowedCalendarIds[0]`), never a configuration value.
 */
class GoogleConfigRefused(val code: String, val field: String? = null, val reason: String? = null) :
    IllegalArgumentException(
        "Google Workspace configuration refused: $code" + (field?.let { " at $it" } ?: "") + (reason?.let { ": $it" } ?: ""),
    ) {
    // No stack trace: nothing about the rejected configuration is worth (or safe) carrying to the host logs.
    override fun fillInStackTrace(): Throwable = this
}
internal fun requireGoverned(condition: Boolean, code: String = "POLICY_DENIED", field: String? = null, reason: String? = null) {
    if (!condition) throw Refusal(code, field, reason)
}

/**
 * The services of Google Workspace this plugin knows how to call, each with the OAuth scope its code needs at
 * minimum ([requiredScopes]). The plugin declares them ([GoogleWorkspaceToolProvider.requiredServiceScopes]) but
 * never grants them: which scopes exist on a platform is server configuration, handed over by the host for each call,
 * and the host checks at startup that its policy and this declaration agree.
 *
 * The write services are services of their own, so that a read-only Auth Setting never receives them: the host
 * offers a service only when the bound setting requests all of its scopes. [section] is the configuration section
 * that enables it.
 *
 * [DRIVE_WRITE] needs `drive.file`: Google lets it create files and then read and change only the files the
 * application created (or a user opened with it), never a file written by a person. The plugin narrows it further to
 * the writable drives of the configuration and to the files uploaded by the same integration (see [GoogleDriveWriter]).
 */
internal enum class GoogleService(val label: String, val section: String, val requiredScopes: Set<String>, val writes: Boolean = false) {
    DRIVE("Drive", "drive", setOf("https://www.googleapis.com/auth/drive.readonly")),
    CALENDAR("Calendar", "calendar", setOf("https://www.googleapis.com/auth/calendar.readonly")),
    GMAIL("Gmail", "gmail", setOf("https://www.googleapis.com/auth/gmail.readonly")),
    // drafts.create and users/me/profile.
    GMAIL_DRAFTS("Gmail drafts", "gmailDrafts", setOf("https://www.googleapis.com/auth/gmail.compose"), writes = true),
    // events.insert, and the event list of the primary calendar for the connected account check.
    CALENDAR_WRITE("Calendar events", "calendarWrite", setOf("https://www.googleapis.com/auth/calendar.events"), writes = true),
    // files.create and files.update (multipart upload) on the files this application created.
    DRIVE_WRITE("Drive uploads", "driveWrite", setOf("https://www.googleapis.com/auth/drive.file"), writes = true),
}

@Extension
class GoogleWorkspaceToolProvider @JvmOverloads constructor(
    /** Builds the transport of the MCP server of one service, at the endpoint the platform policy gives. */
    private val mcpTransport: (String) -> McpTransport = { GoogleNetwork.mcpTransport(it) },
    /** Builds the transport for the one resource origin the platform policy allows. */
    private val transport: (String) -> GoogleTransport = { GoogleNetwork.transport(it) },
) : ToolPlugin {
    override val integrationType = "GOOGLE_WORKSPACE"
    override val configSchema: JsonNode get() = GooglePolicy.schema

    /** A declaration for the host's startup check, never a grant: the scopes a call may use still come from the host. */
    override fun requiredServiceScopes(): Map<String, Set<String>> = GoogleService.entries.associate { it.name to it.requiredScopes }
    /**
     * Fail-closed, but never silent: an invalid configuration exposes no tool AND throws, so the host
     * reports the integration as failed to load (instructions notice + case warning) instead of
     * presenting it as an integration that simply has no tools.
     *
     * A service whose Enabled box is not ticked has no tool at all. For a service that is enabled, the platform
     * connection policy must offer it to the bound Auth Setting and name exactly one resource origin, or the
     * integration fails to load. Without a [ToolContext] (save-time validation: no network, no credential) only
     * the configuration itself is checked.
     *
     * The thrown exception carries only a stable refusal code and the schema path of the offending field,
     * with no cause: neither configuration values nor a parser message can reach the host logs, the model
     * or the case.
     */
    override fun provideTools(config: JsonNode?, configName: String?, context: ToolContext?): List<StandardTool<*>> {
        val policy = try {
            requireGoverned(configName != null && configName.matches(Regex("[A-Za-z0-9_-]{1,36}")) && !configName.contains("__"), "INVALID_CONFIG", "name",
                "the configuration name must be 1 to 36 letters, digits, _ or -, without __")
            GooglePolicy.parse(config)
        } catch (e: Exception) {
            val refusal = e as? Refusal
            throw GoogleConfigRefused(refusal?.code ?: "INVALID_CONFIG", refusal?.field, refusal?.reason)
        }
        // A saved configuration names the download directory by the case exchange token, never by a fixed path: the
        // service resolves the token per run, under its permission rules. Only a run sees the resolved path.
        if (context == null && policy.downloadDirectory != null && !GooglePolicy.isTokenDirectory(policy.downloadDirectory)) {
            throw GoogleConfigRefused("INVALID_CONFIG", "drive.downloadDirectory", GooglePolicy.DOWNLOAD_DIRECTORY_RULE)
        }
        val operations = GoogleOperation.entries.filter { policy.enabled(it.service) }
        if (context != null && operations.isNotEmpty()) requireOffered(policy, context)
        return operations.map { GoogleTool(configName!!, it, policy, context, transport, mcpTransport) }
    }

    private fun requireOffered(policy: GooglePolicy, context: ToolContext) {
        val capability = context.connectionCapability
            ?: throw GoogleConfigRefused("POLICY_MISSING", "authSettingName",
                "bind an Auth Setting governed by a platform connection policy: the scopes and the Google origin come from it")
        val (services, origins, endpoints) = try {
            Triple(capability.allowedServiceScopes(), capability.allowedResourceOrigins(), capability.allowedServiceEndpoints())
        } catch (_: Exception) {
            throw GoogleConfigRefused("POLICY_MISSING", "authSettingName", "the platform connection policy refuses the bound Auth Setting")
        }
        GoogleService.entries.firstOrNull { policy.enabled(it) && it.name !in services }?.let {
            throw GoogleConfigRefused("SERVICE_UNAVAILABLE", "${it.section}.enabled",
                "the platform connection policy does not offer this service to the bound Auth Setting: check the scopes it requests")
        }
        // A service without an MCP endpoint goes through the REST APIs, which need the one Google origin. Drive uploads
        // always do: the Drive MCP server cannot tell which files an integration uploaded.
        val needsRest = GoogleService.entries.any { policy.enabled(it) && (it == GoogleService.DRIVE_WRITE || it.name !in endpoints) }
        if (origins.size > 1 || (needsRest && origins.size != 1)) throw GoogleConfigRefused("POLICY_MISSING", "authSettingName",
            "the platform connection policy must list exactly one resource origin for Google")
    }

    override suspend fun describeNamespace(config: JsonNode?, configName: String?, context: ToolContext?): String? {
        val policy = runCatching { GooglePolicy.parse(config) }.getOrNull() ?: return null
        val services = GoogleService.entries.filter { policy.enabled(it) }.takeIf { it.isNotEmpty() } ?: return null
        val writes = services.filter { it.writes }
        val access = if (writes.isEmpty()) "governed read-only access" else "governed access"
        val writing = if (writes.isEmpty()) {
            "No writes, threads or arbitrary HTTP calls."
        } else {
            "Writes are limited to " + writes.joinToString(" and ") {
                when (it) {
                    GoogleService.GMAIL_DRAFTS -> "creating Gmail drafts (never sent: a person sends them from Gmail)"
                    GoogleService.DRIVE_WRITE -> "uploading files to the writable drives and replacing the content of the files this integration uploaded"
                    else -> "creating Calendar events that invite only people of the allowed domains"
                }
            } + ". Nothing else is written: no delete, move, share, send or arbitrary HTTP call."
        }
        return "Google Workspace (${services.joinToString(", ") { it.label }}): $access. Default deny: only what the " +
            "configuration allows is visible. " +
            (if (policy.driveEnabled) "Drive files of any type can be read; long or binary files are saved to the case exchange when a download folder is configured. " else "") +
            "$writing Other integrations are not governed by this plugin."
    }
}

internal enum class GoogleOperation(val service: GoogleService, val suffix: String, val keys: Set<String>, val required: Set<String>) {
    DRIVE_LIST(GoogleService.DRIVE, "drive_list", setOf("query", "fullText", "mimeType", "folderId"), emptySet()),
    DRIVE_METADATA(GoogleService.DRIVE, "drive_metadata", setOf("fileId"), setOf("fileId")),
    DRIVE_READ(GoogleService.DRIVE, "drive_read", setOf("fileId", "format"), setOf("fileId")),
    CALENDAR_LIST(GoogleService.CALENDAR, "calendar_events", setOf("calendarId", "timeMin", "timeMax"), setOf("calendarId", "timeMin", "timeMax")),
    CALENDAR_GET(GoogleService.CALENDAR, "calendar_event", setOf("calendarId", "eventId"), setOf("calendarId", "eventId")),
    GMAIL_SEARCH(GoogleService.GMAIL, "gmail_search", setOf("query"), emptySet()),
    GMAIL_METADATA(GoogleService.GMAIL, "gmail_metadata", setOf("messageId"), setOf("messageId")),
    GMAIL_READ(GoogleService.GMAIL, "gmail_read", setOf("messageId"), setOf("messageId")),
    GMAIL_DRAFT_LIST(GoogleService.GMAIL, "gmail_draft_list", setOf("query"), emptySet()),
    GMAIL_DRAFT_READ(GoogleService.GMAIL, "gmail_draft_read", setOf("draftId"), setOf("draftId")),
    GMAIL_DRAFT_CREATE(GoogleService.GMAIL_DRAFTS, "gmail_draft_create", setOf("to", "cc", "subject", "body"), setOf("to", "subject", "body")),
    CALENDAR_EVENT_CREATE(GoogleService.CALENDAR_WRITE, "calendar_event_create",
        setOf("calendarId", "summary", "description", "location", "start", "end", "timeZone", "attendees"), setOf("calendarId", "summary", "start", "end")),
    DRIVE_UPLOAD(GoogleService.DRIVE_WRITE, "drive_upload", setOf("name", "source", "content", "mimeType", "folderId", "driveId"), setOf("name")),
    DRIVE_UPDATE(GoogleService.DRIVE_WRITE, "drive_update", setOf("fileId", "source", "content", "name"), setOf("fileId")),
}

internal class GoogleTool(
    /** The name of the integration: the prefix of the tools, and half of the mark of the files it uploads. */
    private val prefix: String,
    private val operation: GoogleOperation,
    private val policy: GooglePolicy,
    private val binding: ToolContext?,
    private val transport: (String) -> GoogleTransport,
    private val mcpTransport: (String) -> McpTransport,
) : StandardTool<JsonNode> {
    override val name = "${prefix}__${operation.suffix}"
    private val editableNote = if (policy.driveWriteEnabled) " editable: true marks the files drive_update may change." else ""

    /** Where drive_upload puts a file, as the tool description tells it. */
    private fun destinations(): String {
        val shared = policy.writableDrives.sorted()
        return "Destination: folderId (a folder of a drive the agent may write to)" +
            (if (shared.isNotEmpty()) " or driveId (a writable shared drive: ${shared.joinToString(", ")})" else "") +
            "; without either: " + when {
                policy.writeMyDrive -> "the My Drive of the connected account"
                shared.size == 1 -> "the shared drive ${shared.single()}"
                else -> "refused, name one"
            } + "."
    }

    override val description = when (operation) {
        GoogleOperation.DRIVE_LIST ->
            "List the Google Drive files this integration allows, by keyword in the name or the content (query), by content only (fullText), by exact MIME type " +
                "(mimeType, e.g. application/pdf or application/vnd.google-apps.spreadsheet) and/or inside one folder (folderId). " +
                "Returns id, name, mimeType, size, modifiedTime and webViewLink. A list that hits a limit fails as a whole: narrow it." + editableNote
        GoogleOperation.DRIVE_METADATA -> "Metadata of one allowed Google Drive file: id, name, mimeType, size, modifiedTime, webViewLink." + editableNote
        GoogleOperation.DRIVE_UPLOAD ->
            "Upload a NEW file to Google Drive, stored as it is (never converted to a Google Doc, Sheet or Slides). name is its name in Drive. " +
                "Give its content either as source, " +
                (if (policy.downloadDirectory != null) "the path of a file of the case exchange (e.g. reports/q3.docx: write it first with the file tools), "
                else "(not available here: no case exchange is configured), ") +
                "or as content, plain text. mimeType is optional, guessed from the name. " + destinations() +
                " At most ${policy.maxUploadBytes / (1024 * 1024)} MB. Returns fileId: drive_update can later replace the content of this file. " +
                "No delete, move or share."
        GoogleOperation.DRIVE_UPDATE ->
            "Replace the content of a Google Drive file uploaded by this integration (drive_list and drive_metadata mark them editable: true), " +
                "from source or content as for drive_upload; name renames it. Any other file is refused, files written by people included. " +
                "Google keeps the earlier revisions in the history of the file. No delete, move or share."
        GoogleOperation.DRIVE_READ ->
            "Read any allowed Google Drive file by fileId, whatever its type. Google Docs come as Markdown, Slides as plain text, " +
                "Drawings as PNG, " +
                (if (policy.downloadDirectory != null) "Sheets as an xlsx file with every tab (open it with readSpreadsheet)" else "Sheets as CSV of the first tab only") +
                "; give format (a MIME type, e.g. application/pdf or text/csv) to export another way. Google Forms cannot be read: Google does not export them. " +
                "Other files are downloaded as they are. Text comes back inline. " +
                if (policy.downloadDirectory != null) {
                    "Long text and binary files (PDF, Office, images...) are saved to the case exchange instead, and the answer gives " +
                        "their savedTo path: open it with the case exchange file tools (readDocument, readAsImage, readSpreadsheet, readFile)."
                } else {
                    "No download folder is configured: long text is truncated, and binary files (PDF, Office, images...) cannot be read."
                }
        GoogleOperation.GMAIL_SEARCH ->
            "Search the Gmail messages of the connected account, received and sent. query uses the Gmail search syntax: " +
                "in:sent for the mails sent, in:inbox, from:, to:, subject:, is:unread, newer_than:7d, after:2026/01/31... " +
                "Without query: every message but spam and trash. Returns id and the subject, from, to and date headers; " +
                "read the text with gmail_read. For drafts, use gmail_draft_list. A list that hits a limit fails as a whole: narrow it."
        GoogleOperation.GMAIL_METADATA -> "The subject, from, to and date headers of one Gmail message, received or sent, by messageId."
        GoogleOperation.GMAIL_READ ->
            "Read one Gmail message, received or sent, by messageId: its headers and its text. Attachments are never returned; " +
                "a message whose text this integration cannot read is refused UNSUPPORTED."
        GoogleOperation.GMAIL_DRAFT_LIST ->
            "List the Gmail drafts of the connected account (mails not sent yet), optionally filtered by query in the Gmail search " +
                "syntax (to:, subject:, newer_than:7d...). Returns the draft id and its subject, from, to and date headers; read its " +
                "text with gmail_draft_read. A list that hits a limit fails as a whole: narrow it."
        GoogleOperation.GMAIL_DRAFT_READ ->
            "Read one Gmail draft by draftId (from gmail_draft_list): its headers and its text. Read-only: the draft is neither " +
                "changed nor sent."
        GoogleOperation.GMAIL_DRAFT_CREATE ->
            "Create a plain-text Gmail DRAFT in the mailbox of the connected account. It is NOT sent and cannot be sent by this tool: " +
                "tell the user the draft is waiting in Gmail for them to review and send. to and cc are comma-separated email addresses " +
                "(at most 50 in all); subject is one line; body is plain text. No Bcc, attachment, HTML or reply to a thread."
        GoogleOperation.CALENDAR_EVENT_CREATE ->
            "Create one Google Calendar event and invite people. calendarId: " +
                (if (policy.writeMyCalendar) "'primary' for the connected user's own calendar" else "") +
                (if (policy.writeMyCalendar && policy.writableCalendars.isNotEmpty()) ", or " else "") +
                (if (policy.writableCalendars.isNotEmpty()) "the ID of an allowed shared calendar" else "") +
                ". start and end: RFC3339 date-times with an offset (2026-05-04T10:00:00+02:00), or two dates (2026-05-04 and the day after) " +
                "for an all-day event; at most 31 days. timeZone: optional IANA name (Europe/Paris). attendees: comma-separated email addresses " +
                "(at most 100), each in one of these domains only: ${policy.attendeeDomains.sorted().joinToString(", ")}. " +
                "Invitations are sent by Google. Guests cannot modify the event nor invite others. No update or delete."
        else -> "Governed read-only ${operation.suffix}. Returns only authorized objects. No pagination tokens or raw responses. Text reads are bounded; unsupported formats and writes are refused." +
            (if (operation.service == GoogleService.CALENDAR && policy.myCalendar) " Use calendarId 'primary' for the connected user's own calendar." else "")
    }
    override val version = "1.0.0"
    override val paramType = JsonNode::class.java
    override val inputSchema: String = mapper.createObjectNode().apply {
        put("type", "object"); put("additionalProperties", false)
        set<JsonNode>("properties", mapper.createObjectNode().apply {
            operation.keys.forEach { key -> set<JsonNode>(key, mapper.createObjectNode().put("type", "string").put("maxLength", maxLength(key))) }
        })
        set<JsonNode>("required", mapper.valueToTree(operation.required))
    }.toString()

    override suspend fun executeWithJson(json: String?, context: ToolContext): ToolExecutionResult =
        try { execute(mapper.readTree(json ?: "{}"), context) }
        catch (_: Exception) { ToolExecutionResult.error("Google Workspace request refused: INVALID_INPUT", "INVALID_INPUT") }

    /** What the host's connection policy offers right now, read on every call so a policy change applies at once. */
    private class Offered(val services: Map<String, Set<String>>, val origin: String?, val endpoints: Map<String, String>)

    private fun offered(bound: ToolContext): Offered {
        val live = try {
            bound.connectionCapability?.let { Triple(it.allowedServiceScopes(), it.allowedResourceOrigins(), it.allowedServiceEndpoints()) }
        } catch (_: Exception) {
            null
        }
        requireGoverned(live != null && live.second.size <= 1)
        return Offered(live!!.first, live.second.singleOrNull(), live.third)
    }

    /** The calendar alias `primary` is accepted as an ID only where the policy allows the user's own calendar. */
    private fun myCalendarAllowed() = if (operation == GoogleOperation.CALENDAR_EVENT_CREATE) policy.writeMyCalendar else policy.myCalendar

    override suspend fun execute(input: JsonNode?, context: ToolContext): ToolExecutionResult = try {
        policy.validate()
        requireGoverned(policy.enabled(operation.service))
        requireGoverned(input != null && input.isObject, "INVALID_INPUT")
        val args = input!!
        requireGoverned(args.fieldNames().asSequence().all { it in operation.keys }, "UNSUPPORTED")
        requireGoverned(operation.required.all { args.has(it) }, "INVALID_INPUT")
        args.properties().forEach { (k, v) ->
            // Only a free-text body may span lines; every other argument is one line, which is what keeps headers safe.
            val allowed = if (k in MULTILINE_KEYS) MULTILINE_CONTROLS else emptySet()
            requireGoverned(v.isTextual && v.textValue().length in 1..maxLength(k) && v.textValue().none { it.isISOControl() && it !in allowed }, "INVALID_INPUT")
        }
        args.properties().forEach { (k, v) ->
            // The one alias accepted as an ID: my calendar, and only when the policy allows it.
            val mine = k == "calendarId" && myCalendarAllowed() && v.textValue() == GooglePolicy.MY_CALENDAR
            if (k.endsWith("Id") && !mine) GooglePolicy.id(v.textValue())
        }
        requireGoverned(binding?.userId != null && context.userId == binding.userId && context.namespaceId == binding.namespaceId, "AUTH_MISSING")
        val offered = offered(binding!!)
        requireGoverned(operation.service.name in offered.services)
        val credential = binding.credentialProvider?.invoke()
        requireGoverned(credential != null && credential.userId == binding.userId && credential.credentialType == CredentialType.OAUTH_TOKENS, "AUTH_MISSING")
        val grant = credential!!.data["scope"]
        val scopes = grant?.split(Regex("\\s+")) ?: emptyList()
        val ceiling = offered.services.values.flatten().toSet()
        // Every granted scope is within what the platform allows, and the grant covers what this service needs.
        requireGoverned(!grant.isNullOrBlank() && scopes.all { it in ceiling } && scopes.containsAll(offered.services.getValue(operation.service.name)), "AUTH_MISSING")
        val token = credential.data["accessToken"]
        requireGoverned(!token.isNullOrBlank() && token.length <= 8192 && token.all { it.code in 33..126 }, "AUTH_MISSING")
        val accessToken = token!!
        // The mark of the files this integration uploads: same namespace and same integration name, so an integration
        // deleted and created again under its name keeps editing them, and a renamed one does not.
        val marker = GoogleDriveWriter.marker(binding.namespaceId, prefix)
        // The policy of each service runs over a gateway: the MCP server of the service when the connection policy gives
        // its endpoint, the REST API at the Google origin otherwise. The protocol stops at the gateway.
        fun upstream(): GoogleTransport = transport(offered.origin ?: throw Refusal("POLICY_DENIED"))
        val rest by lazy { RestClient(upstream(), accessToken) }
        fun mcp(service: String, tools: Set<String>) = offered.endpoints[service]?.let { McpClient(mcpTransport(it), accessToken, tools) }
        val (node, audit) = when (operation.service) {
            GoogleService.DRIVE_WRITE ->
                GoogleDriveWriter(policy, upstream(), accessToken, marker).execute(operation, args).let { it.output to it.audit }
            GoogleService.GMAIL_DRAFTS, GoogleService.CALENDAR_WRITE -> GoogleWriter(policy,
                { mcp(GoogleService.GMAIL_DRAFTS.name, McpTools.GMAIL_DRAFTS)?.let { McpGmailGateway(it) { RestGmailGateway(rest).accountAddress() } } ?: RestGmailGateway(rest) },
                { mcp(GoogleService.CALENDAR_WRITE.name, McpTools.CALENDAR_WRITE)?.let { McpCalendarGateway(it) } ?: RestCalendarGateway(rest) },
            ).execute(operation, args).let { it.output to it.audit }
            GoogleService.DRIVE -> {
                // A read marks the files drive_update may change, only when that tool exists for this run.
                val editMarker = marker.takeIf { policy.driveWriteEnabled && GoogleService.DRIVE_WRITE.name in offered.services }
                val drive = mcp(GoogleService.DRIVE.name, McpTools.DRIVE)?.let { McpDriveGateway(it) } ?: RestDriveGateway(rest)
                DriveReader(policy, drive, editMarker).execute(operation, args) to emptyMap<String, Any?>()
            }
            GoogleService.CALENDAR -> {
                val calendar = mcp(GoogleService.CALENDAR.name, McpTools.CALENDAR)?.let { McpCalendarGateway(it) } ?: RestCalendarGateway(rest)
                CalendarReader(policy, calendar).execute(operation, args) to emptyMap<String, Any?>()
            }
            GoogleService.GMAIL -> {
                val gmail = mcp(GoogleService.GMAIL.name, McpTools.GMAIL)?.let { McpGmailGateway(it) { throw Refusal("UNSUPPORTED") } } ?: RestGmailGateway(rest)
                GmailReader(policy, gmail).execute(operation, args) to emptyMap<String, Any?>()
            }
        }
        val output = node.toString()
        requireGoverned(output.length <= policy.maxOutputChars, "LIMIT_EXCEEDED")
        // Never echo even accidentally returned credential material from a malicious upstream. Only the secrets are
        // compared: the other fields of the credential (tokenType "Bearer", the scopes, the expiry) are ordinary words
        // a document or a mail may contain, and must not make it unreadable.
        requireGoverned(SECRET_KEYS.mapNotNull { credential.data[it] }.filter { it.length >= 4 }.none { output.contains(it) }, "UPSTREAM_ERROR")
        // The audit facts of a write (created ID, invited domains) travel as metadata: the host records the ones it knows.
        ToolExecutionResult.success(output, audit)
    } catch (e: Refusal) {
        ToolExecutionResult.error("Google Workspace request refused: ${e.code}" + (e.reason?.let { " ($it)" } ?: ""), e.code)
    } catch (_: Exception) {
        ToolExecutionResult.error("Google Workspace request refused: UPSTREAM_ERROR", "UPSTREAM_ERROR")
    }

    companion object {
        private val mapper = jacksonObjectMapper()
        /** The fields of an OAuth credential that are secrets: the only ones an answer must never contain. */
        private val SECRET_KEYS = listOf("accessToken", "refreshToken", "dynamicClientSecret")
        private val MULTILINE_KEYS = setOf("body", "description", "content")
        private val MULTILINE_CONTROLS = setOf('\n', '\r', '\t')
        private val LENGTHS = mapOf(
            "query" to 256, "fullText" to 256,
            "body" to GoogleWriter.MAX_BODY_CHARS, "description" to GoogleWriter.MAX_DESCRIPTION_CHARS,
            "to" to 8192, "cc" to 8192, "attendees" to 16384,
            "subject" to 900, "summary" to 1024, "location" to 1024,
            "content" to GoogleDriveWriter.MAX_CONTENT_CHARS, "source" to GoogleDriveWriter.MAX_SOURCE_CHARS,
        )
        private fun maxLength(key: String) = LENGTHS[key] ?: 254
    }
}
