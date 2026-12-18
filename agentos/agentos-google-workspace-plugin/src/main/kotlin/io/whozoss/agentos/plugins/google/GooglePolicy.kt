package io.whozoss.agentos.plugins.google

import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.Collections

/**
 * Copied, validated policy snapshot; no JsonNode or mutable collection crosses into execution.
 *
 * Every configuration refusal names the offending field as a path built only from constant keys of the
 * schema and array indexes (e.g. `calendar.allowedCalendarIds[0]`), plus a constant human reason. Neither is
 * ever built from a configuration value or an unknown key chosen by the author: the refusal tells an
 * administrator where to look and what rule was broken, without carrying content. The same refusal is shown
 * at save time (host-side validation) and at tool resolution (load failure).
 *
 * The OAuth scopes, the Google origin and the scopes each service needs are not part of this policy: they are
 * server configuration, read from the host through the connection capability.
 *
 * The two write services (`gmailDrafts`, `calendarWrite`) have their own sections: reading a calendar never grants
 * writing to it, and the domains that bound a write are set here by the administrator, never compared with the
 * AgentOS user.
 *
 * Drive uploads (`driveWrite`) follow one rule: the agent writes only where it may read. A writable shared drive is
 * one of the allowed shared drives, writing to My Drive needs reading it, and `driveWrite` needs `drive` enabled.
 */
internal class GooglePolicy private constructor(
    val driveEnabled: Boolean, val calendarEnabled: Boolean, val gmailEnabled: Boolean,
    val allowedDrives: Set<String>, val blockedDrives: Set<String>, val myDrive: Boolean,
    val myCalendar: Boolean, val calendars: Set<String>, val labels: Set<String>,
    val maxPages: Int, val maxItems: Int, val maxOutputChars: Int,
    /** The case exchange: `{{CASE_EXCHANGE}}` as saved, its absolute path once the service resolved it for a run. */
    val downloadDirectory: String?, val maxDownloadBytes: Long,
    /** Gmail drafts: created, never sent. Empty [draftAccountDomains]: any connected account. */
    val draftsEnabled: Boolean, val draftAccountDomains: Set<String>,
    /** Calendar events: created on [writableCalendars] (and `primary` when [writeMyCalendar]), inviting only [attendeeDomains]. */
    val calendarWriteEnabled: Boolean, val writeMyCalendar: Boolean, val writableCalendars: Set<String>,
    val attendeeDomains: Set<String>, val calendarAccountDomains: Set<String>,
    /** Drive uploads: new files in [writableDrives] (and My Drive when [writeMyDrive]), at most [maxUploadBytes] each. */
    val driveWriteEnabled: Boolean = false, val writableDrives: Set<String> = emptySet(), val writeMyDrive: Boolean = false,
    val maxUploadBytes: Long = MAX_UPLOAD_BYTES,
) {
    fun enabled(service: GoogleService): Boolean = when (service) {
        GoogleService.DRIVE -> driveEnabled
        GoogleService.CALENDAR -> calendarEnabled
        GoogleService.GMAIL -> gmailEnabled
        GoogleService.GMAIL_DRAFTS -> draftsEnabled
        GoogleService.CALENDAR_WRITE -> calendarWriteEnabled
        GoogleService.DRIVE_WRITE -> driveWriteEnabled
    }

    fun validate() {
        requireGoverned(maxPages in 1..10, "INVALID_CONFIG", "maxPages", "must be an integer between 1 and 10")
        requireGoverned(maxItems in 1..100, "INVALID_CONFIG", "maxItems", "must be an integer between 1 and 100")
        requireGoverned(maxOutputChars in 1024..65536, "INVALID_CONFIG", "maxOutputChars", "must be an integer between 1024 and 65536")
        requireGoverned(maxDownloadBytes in MIN_DOWNLOAD_BYTES..MAX_DOWNLOAD_BYTES, "INVALID_CONFIG", "drive.maxDownloadBytes",
            "must be an integer between 1048576 (1 MB) and 52428800 (50 MB)")
        downloadDirectory?.let { requireGoverned(isDirectory(it), "INVALID_CONFIG", "drive.downloadDirectory", DOWNLOAD_DIRECTORY_RULE) }
        requireGoverned((allowedDrives intersect blockedDrives).isEmpty(), "INVALID_CONFIG", "drive.blockedSharedDriveIds",
            "a shared drive ID cannot be both allowed and blocked")
        (allowedDrives + blockedDrives + calendars + labels + writableCalendars + writableDrives).forEach { id(it) }
        (draftAccountDomains + attendeeDomains + calendarAccountDomains).forEach { domain(it) }
        requireGoverned(!driveEnabled || myDrive || allowedDrives.isNotEmpty(), "INVALID_CONFIG", "drive.allowedSharedDriveIds",
            "is required when Drive is enabled: list at least one shared drive or allow My Drive")
        requireGoverned(!calendarEnabled || myCalendar || calendars.isNotEmpty(), "INVALID_CONFIG", "calendar.allowedCalendarIds",
            "is required when Calendar is enabled: allow My Calendar or list at least one calendar")
        requireGoverned(!calendarWriteEnabled || writeMyCalendar || writableCalendars.isNotEmpty(), "INVALID_CONFIG", "calendarWrite.writableCalendarIds",
            "is required when Calendar events is enabled: allow my calendar or list at least one calendar to write to")
        requireGoverned(!calendarWriteEnabled || attendeeDomains.isNotEmpty(), "INVALID_CONFIG", "calendarWrite.allowedAttendeeDomains",
            "is required when Calendar events is enabled: list the domains whose people may be invited")
        requireGoverned(maxUploadBytes in MIN_UPLOAD_BYTES..MAX_UPLOAD_BYTES, "INVALID_CONFIG", "driveWrite.maxUploadBytes",
            "must be an integer between 1048576 (1 MB) and 5242880 (5 MB)")
        requireGoverned(!driveWriteEnabled || driveEnabled, "INVALID_CONFIG", "driveWrite.enabled",
            "needs Drive enabled: the agent writes only where it may read, and reads back what it wrote")
        requireGoverned(allowedDrives.containsAll(writableDrives), "INVALID_CONFIG", "driveWrite.writableSharedDriveIds",
            "must list only shared drives that are also in drive.allowedSharedDriveIds")
        requireGoverned(!writeMyDrive || myDrive, "INVALID_CONFIG", "driveWrite.allowMyDrive",
            "needs drive.allowMyDrive: the agent writes only where it may read")
        requireGoverned(!driveWriteEnabled || writeMyDrive || writableDrives.isNotEmpty(), "INVALID_CONFIG", "driveWrite.writableSharedDriveIds",
            "is required when Drive uploads is enabled: list at least one writable shared drive or allow My Drive")
    }
    companion object {
        private val mapper = jacksonObjectMapper()
        private const val ROOT = "parameters"
        /** Google's own alias for the main calendar of the connected account: the only way to name my calendar. */
        const val MY_CALENDAR = "primary"
        const val CASE_EXCHANGE_TOKEN = "{{CASE_EXCHANGE}}"
        const val DEFAULT_DOWNLOAD_BYTES = 20L * 1024 * 1024
        private const val MIN_DOWNLOAD_BYTES = 1024L * 1024
        private const val MAX_DOWNLOAD_BYTES = 50L * 1024 * 1024
        /** A multipart upload carries the whole file in one request: Google takes up to 5 MB that way. */
        const val MAX_UPLOAD_BYTES = 5L * 1024 * 1024
        private const val MIN_UPLOAD_BYTES = 1024L * 1024
        private const val MAX_DOMAINS = 50
        const val DOWNLOAD_DIRECTORY_RULE = "must be exactly {{CASE_EXCHANGE}}: files are saved in its google-drive folder, so they stay " +
            "in the case, never in a fixed path or the namespace exchange"

        /** The saved form: the case exchange token itself. Files go to the download folder of the Drive reader under it. */
        fun isTokenDirectory(value: String): Boolean = value == CASE_EXCHANGE_TOKEN

        /**
         * The saved form, or the absolute path the service resolved it to for this run. Any other token (the namespace
         * exchange first of all) is refused: a token the service did not resolve would be written as a literal path.
         */
        private fun isDirectory(value: String): Boolean = isTokenDirectory(value) || (
            "{{" !in value && value.length <= 4096 && value.none { it.isISOControl() } &&
                runCatching { java.nio.file.Path.of(value) }.getOrNull()?.let { path -> path.isAbsolute && path.none { it.toString() == ".." || it.toString() == "." } } == true)
        private const val BARE_ID = "must be a bare ID (letters, digits and _ @ . + - only, 1 to 254 characters, not primary or me), not a URL or a display name"
        fun id(value: String, field: String? = null) =
            requireGoverned(value.length in 1..254 && BARE_ID_CHARS.matches(value) && value !in RESERVED_IDS, "INVALID_INPUT", field, BARE_ID)
        private val BARE_ID_CHARS = Regex("[A-Za-z0-9_@.+-]+")
        private val RESERVED_IDS = setOf(".", "..", "primary", "me")

        /** A bare lower-case DNS name of at least two labels: compared exactly, so no wildcard and no subdomain match. */
        private val DOMAIN = Regex("(?=.{1,253}\$)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+")
        private const val DOMAIN_RULE = "must be a bare lower-case domain such as example.com (no @, no wildcard, no URL); it is compared exactly, " +
            "so list every subdomain you want"
        fun domain(value: String, field: String? = null) = requireGoverned(DOMAIN.matches(value), "INVALID_INPUT", field, DOMAIN_RULE)

        private fun obj(node: JsonNode, keys: Set<String>, path: String) {
            requireGoverned(node.isObject && node.propertyNames().all { it in keys }, "INVALID_CONFIG", path,
                "must be an object with only these keys: ${keys.sorted().joinToString(", ")}")
        }
        /**
         * The settings form sends `null` for every field the administrator left untouched (a list never filled, a
         * cleared number, a section never opened). That is "not set", the same as a missing key, never a wrong type.
         */
        private fun set(node: JsonNode?): JsonNode? = node?.takeUnless { it.isNull || it.isMissingNode }
        private fun flag(section: JsonNode, key: String, path: String): Boolean {
            val value = set(section.get(key))
            requireGoverned(value == null || value.isBoolean, "INVALID_CONFIG", path, "must be true or false")
            return value?.booleanValue() ?: false
        }
        private fun ids(raw: JsonNode?, path: String): Set<String> {
            val node = set(raw)
            // values(): in Jackson 3, .all/.map called on the JsonNode itself apply to the node, not to its items.
            requireGoverned(node == null || (node.isArray && node.size() <= 100 && node.values().all { it.isString }), "INVALID_CONFIG", path,
                "must be a list of at most 100 text IDs")
            val values = node?.values()?.mapIndexed { index, item -> item.stringValue().also { value -> id(value, "$path[$index]") } } ?: emptyList()
            requireGoverned(values.distinct().size == values.size, "INVALID_CONFIG", path, "must not contain the same ID twice")
            return Collections.unmodifiableSet(values.toSet())
        }
        private fun domains(raw: JsonNode?, path: String): Set<String> {
            val node = set(raw)
            requireGoverned(node == null || (node.isArray && node.size() <= MAX_DOMAINS && node.values().all { it.isString }), "INVALID_CONFIG", path,
                "must be a list of at most $MAX_DOMAINS domains")
            val values = node?.values()?.mapIndexed { index, item -> item.stringValue().also { value -> domain(value, "$path[$index]") } } ?: emptyList()
            requireGoverned(values.distinct().size == values.size, "INVALID_CONFIG", path, "must not contain the same domain twice")
            return Collections.unmodifiableSet(values.toSet())
        }
        fun parse(node: JsonNode?): GooglePolicy {
            requireGoverned(node != null, "INVALID_CONFIG", ROOT, "are missing; save at least an empty object")
            obj(node!!, setOf("drive", "calendar", "gmail", "gmailDrafts", "calendarWrite", "driveWrite", "maxPages", "maxItems", "maxOutputChars"), ROOT)
            val d = set(node.get("drive")) ?: mapper.createObjectNode()
            val c = set(node.get("calendar")) ?: mapper.createObjectNode()
            val g = set(node.get("gmail")) ?: mapper.createObjectNode()
            val gd = set(node.get("gmailDrafts")) ?: mapper.createObjectNode()
            val cw = set(node.get("calendarWrite")) ?: mapper.createObjectNode()
            val dw = set(node.get("driveWrite")) ?: mapper.createObjectNode()
            obj(d, setOf("enabled", "allowedSharedDriveIds", "blockedSharedDriveIds", "allowMyDrive", "downloadDirectory", "maxDownloadBytes"), "drive")
            obj(c, setOf("enabled", "allowMyCalendar", "allowedCalendarIds"), "calendar")
            obj(g, setOf("enabled", "requiredLabelIds"), "gmail")
            obj(gd, setOf("enabled", "connectedAccountDomains"), "gmailDrafts")
            obj(cw, setOf("enabled", "allowMyCalendar", "writableCalendarIds", "allowedAttendeeDomains", "connectedAccountDomains"), "calendarWrite")
            obj(dw, setOf("enabled", "writableSharedDriveIds", "allowMyDrive", "maxUploadBytes"), "driveWrite")
            fun limit(key: String, default: Int): Int {
                val value = set(node.get(key))
                requireGoverned(value == null || value.isInt, "INVALID_CONFIG", key, "must be an integer")
                return value?.intValue() ?: default
            }
            val directory = set(d.get("downloadDirectory"))
            requireGoverned(directory == null || directory.isString, "INVALID_CONFIG", "drive.downloadDirectory", DOWNLOAD_DIRECTORY_RULE)
            val download = set(d.get("maxDownloadBytes"))
            requireGoverned(download == null || download.isIntegralNumber, "INVALID_CONFIG", "drive.maxDownloadBytes", "must be an integer")
            val upload = set(dw.get("maxUploadBytes"))
            requireGoverned(upload == null || upload.isIntegralNumber, "INVALID_CONFIG", "driveWrite.maxUploadBytes", "must be an integer")
            return GooglePolicy(flag(d, "enabled", "drive.enabled"), flag(c, "enabled", "calendar.enabled"), flag(g, "enabled", "gmail.enabled"),
                ids(d.get("allowedSharedDriveIds"), "drive.allowedSharedDriveIds"), ids(d.get("blockedSharedDriveIds"), "drive.blockedSharedDriveIds"),
                flag(d, "allowMyDrive", "drive.allowMyDrive"), flag(c, "allowMyCalendar", "calendar.allowMyCalendar"), ids(c.get("allowedCalendarIds"), "calendar.allowedCalendarIds"),
                ids(g.get("requiredLabelIds"), "gmail.requiredLabelIds"),
                limit("maxPages", 3), limit("maxItems", 100), limit("maxOutputChars", 16384),
                // A form leaves an untouched text field as "": that is "no download folder", not an invalid one.
                directory?.stringValue()?.trim()?.takeIf { it.isNotEmpty() }, download?.longValue() ?: DEFAULT_DOWNLOAD_BYTES,
                flag(gd, "enabled", "gmailDrafts.enabled"), domains(gd.get("connectedAccountDomains"), "gmailDrafts.connectedAccountDomains"),
                flag(cw, "enabled", "calendarWrite.enabled"), flag(cw, "allowMyCalendar", "calendarWrite.allowMyCalendar"),
                ids(cw.get("writableCalendarIds"), "calendarWrite.writableCalendarIds"),
                domains(cw.get("allowedAttendeeDomains"), "calendarWrite.allowedAttendeeDomains"),
                domains(cw.get("connectedAccountDomains"), "calendarWrite.connectedAccountDomains"),
                flag(dw, "enabled", "driveWrite.enabled"), ids(dw.get("writableSharedDriveIds"), "driveWrite.writableSharedDriveIds"),
                flag(dw, "allowMyDrive", "driveWrite.allowMyDrive"), upload?.longValue() ?: MAX_UPLOAD_BYTES,
            ).also { it.validate() }
        }
        val schema: JsonNode = mapper.readTree("""{
          "type":"object","additionalProperties":false,
          "description":"Every service (Drive, Calendar, Gmail, Gmail drafts, Calendar events, Drive uploads) is off until you tick its Enabled box, and then denies everything until you list what the agent may read or write. A service that is off exposes no tool at all. Which OAuth scopes each service needs, and which are allowed on this platform, is set in the server connection policy, not here.",
          "properties":{
            "drive":{"type":"object","title":"Drive","additionalProperties":false,
              "description":"Disabled unless Enabled is ticked. Then at least one shared drive must be allowed, or allowMyDrive set.",
              "properties":{
              "enabled":{"type":"boolean","title":"Enable Drive","description":"Gives the agent the Drive tools. Off by default.","default":false},
              "allowedSharedDriveIds":{"type":"array","title":"Allowed shared drive IDs","description":"Bare IDs (the last segment of the shared drive URL). Only files of these shared drives are visible. Each one is queried explicitly.","maxItems":100,"uniqueItems":true,"items":{"type":"string"}},
              "blockedSharedDriveIds":{"type":"array","title":"Blocked shared drive IDs","description":"Explicitly denied shared drives. An ID cannot appear in both lists.","maxItems":100,"uniqueItems":true,"items":{"type":"string"}},
              "allowMyDrive":{"type":"boolean","title":"Allow My Drive","description":"When true, files you own in your own My Drive are visible (not files shared with you).","default":false},
              "downloadDirectory":{"type":"string","title":"Case exchange (for long and binary files)","description":"Write {{CASE_EXCHANGE}} to let the agent read long text and binary files (PDF, Office, images...): they are saved in the google-drive folder of the case files, where the agent opens them with its file tools. Leave empty and the agent reads text only (long text truncated)."},
              "maxDownloadBytes":{"type":"integer","title":"Max download size (bytes)","description":"Largest file read or saved. Between 1 MB and 50 MB. Google exports at most 10 MB.","minimum":1048576,"maximum":52428800,"default":20971520}}},
            "calendar":{"type":"object","title":"Calendar","additionalProperties":false,
              "description":"Disabled unless Enabled is ticked. Then allow your own calendar and/or list at least one other calendar.",
              "properties":{
              "enabled":{"type":"boolean","title":"Enable Calendar","description":"Gives the agent the Calendar tools. Off by default.","default":false},
              "allowMyCalendar":{"type":"boolean","title":"Allow my calendar","description":"When true, the agent can read the main calendar of the Google account that connects, so each user's own. The agent names it primary. No other calendar comes with it.","default":false},
              "allowedCalendarIds":{"type":"array","title":"Allowed other calendar IDs","description":"Exact IDs of other calendars (an email-like address such as team@group.calendar.google.com). The aliases primary and me are refused here: use Allow my calendar for your own.","maxItems":100,"uniqueItems":true,"items":{"type":"string"}}}},
            "gmail":{"type":"object","title":"Gmail","additionalProperties":false,
              "description":"Disabled unless Enabled is ticked. Then the whole mailbox of the Google account that connects is readable, unless required labels are listed to narrow it. Labels are not a confidentiality boundary: anyone (or any Gmail filter) who adds them to a message makes it readable.",
              "properties":{
              "enabled":{"type":"boolean","title":"Enable Gmail","description":"Gives the agent the Gmail tools. Off by default.","default":false},
              "requiredLabelIds":{"type":"array","title":"Required label IDs","description":"Optional. When listed, a message is readable only if it carries all these labels (label IDs, such as Label_123, not their display names). Empty: every message of the mailbox is readable.","maxItems":100,"uniqueItems":true,"items":{"type":"string"}}}},
            "gmailDrafts":{"type":"object","title":"Gmail drafts (write)","additionalProperties":false,
              "description":"Disabled unless Enabled is ticked. Then the agent can create plain-text drafts in the mailbox of the Google account that connects. It can never send: a person opens Gmail and sends. The Gmail compose scope this needs also lets an application send at Google's side, so give this integration only to agents without any other network access (HTTP, MCP, shell).",
              "properties":{
              "enabled":{"type":"boolean","title":"Enable Gmail drafts","description":"Gives the agent the draft creation tool. Off by default.","default":false},
              "connectedAccountDomains":{"type":"array","title":"Allowed connected account domains","description":"Optional. When listed, drafts are created only if the address of the connected Google account is in one of these domains (exact match, such as example.com). Empty: any connected account, a personal one included.","maxItems":50,"uniqueItems":true,"items":{"type":"string"}}}},
            "calendarWrite":{"type":"object","title":"Calendar events (write)","additionalProperties":false,
              "description":"Disabled unless Enabled is ticked. Then the agent can create events on the calendars listed here (reading a calendar never grants writing to it), inviting only people of the allowed domains. No update or delete.",
              "properties":{
              "enabled":{"type":"boolean","title":"Enable Calendar events","description":"Gives the agent the event creation tool. Off by default.","default":false},
              "allowMyCalendar":{"type":"boolean","title":"Allow writing to my calendar","description":"When true, the agent can create events on the main calendar of the Google account that connects (named primary).","default":false},
              "writableCalendarIds":{"type":"array","title":"Writable other calendar IDs","description":"Exact IDs of other calendars the agent may create events on. The aliases primary and me are refused here.","maxItems":100,"uniqueItems":true,"items":{"type":"string"}},
              "allowedAttendeeDomains":{"type":"array","title":"Allowed attendee domains","description":"Required. Only addresses of these domains can be invited (exact match, such as example.com: a subdomain does not pass). An address of a group of these domains is accepted, and Google invites every member of the group.","maxItems":50,"uniqueItems":true,"items":{"type":"string"}},
              "connectedAccountDomains":{"type":"array","title":"Allowed connected account domains","description":"Optional. When listed, events are created only if the address of the connected Google account is in one of these domains. Empty: any connected account, a personal one included.","maxItems":50,"uniqueItems":true,"items":{"type":"string"}}}},
            "driveWrite":{"type":"object","title":"Drive uploads (write)","additionalProperties":false,
              "description":"Disabled unless Enabled is ticked. Then the agent can upload new files to the drives listed here, and replace the content of the files this integration uploaded, nothing else: no file written by a person, no delete, move or share. Needs Drive enabled, and writes only where Drive reads. Bind an Auth Setting that requests drive.file as well as drive.readonly.",
              "properties":{
              "enabled":{"type":"boolean","title":"Enable Drive uploads","description":"Gives the agent the upload and update tools. Off by default.","default":false},
              "writableSharedDriveIds":{"type":"array","title":"Writable shared drive IDs","description":"Shared drives the agent may upload to. Each one must also be in the allowed shared drives of Drive: the others stay read-only.","maxItems":100,"uniqueItems":true,"items":{"type":"string"}},
              "allowMyDrive":{"type":"boolean","title":"Allow uploads to My Drive","description":"When true, the agent can upload to the My Drive of the Google account that connects. Needs Allow My Drive in Drive.","default":false},
              "maxUploadBytes":{"type":"integer","title":"Max upload size (bytes)","description":"Largest file uploaded or written. Between 1 MB and 5 MB.","minimum":1048576,"maximum":5242880,"default":5242880}}},
            "maxPages":{"type":"integer","title":"Max pages per list","minimum":1,"maximum":10,"default":3},
            "maxItems":{"type":"integer","title":"Max items per list","minimum":1,"maximum":100,"default":100},
            "maxOutputChars":{"type":"integer","title":"Max output characters","minimum":1024,"maximum":65536,"default":16384}
          }}""")
    }
}
