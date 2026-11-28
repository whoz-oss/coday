package io.whozoss.agentos.plugins.google

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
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
 */
internal class GooglePolicy private constructor(
    val driveEnabled: Boolean, val calendarEnabled: Boolean, val gmailEnabled: Boolean,
    val allowedDrives: Set<String>, val blockedDrives: Set<String>, val myDrive: Boolean,
    val myCalendar: Boolean, val calendars: Set<String>, val labels: Set<String>,
    val maxPages: Int, val maxItems: Int, val maxOutputChars: Int,
) {
    fun enabled(service: GoogleService): Boolean = when (service) {
        GoogleService.DRIVE -> driveEnabled
        GoogleService.CALENDAR -> calendarEnabled
        GoogleService.GMAIL -> gmailEnabled
    }

    fun validate() {
        requireGoverned(maxPages in 1..10, "INVALID_CONFIG", "maxPages", "must be an integer between 1 and 10")
        requireGoverned(maxItems in 1..100, "INVALID_CONFIG", "maxItems", "must be an integer between 1 and 100")
        requireGoverned(maxOutputChars in 1024..65536, "INVALID_CONFIG", "maxOutputChars", "must be an integer between 1024 and 65536")
        requireGoverned((allowedDrives intersect blockedDrives).isEmpty(), "INVALID_CONFIG", "drive.blockedSharedDriveIds",
            "a shared drive ID cannot be both allowed and blocked")
        (allowedDrives + blockedDrives + calendars + labels).forEach { id(it) }
        requireGoverned(!driveEnabled || myDrive || allowedDrives.isNotEmpty(), "INVALID_CONFIG", "drive.allowedSharedDriveIds",
            "is required when Drive is enabled: list at least one shared drive or allow My Drive")
        requireGoverned(!calendarEnabled || myCalendar || calendars.isNotEmpty(), "INVALID_CONFIG", "calendar.allowedCalendarIds",
            "is required when Calendar is enabled: allow My Calendar or list at least one calendar")
        requireGoverned(!gmailEnabled || labels.isNotEmpty(), "INVALID_CONFIG", "gmail.requiredLabelIds",
            "is required when Gmail is enabled: list at least one label, it is the only thing that grants access to a message")
    }
    companion object {
        private val mapper = jacksonObjectMapper()
        private const val ROOT = "parameters"
        /** Google's own alias for the main calendar of the connected account: the only way to name my calendar. */
        const val MY_CALENDAR = "primary"
        private const val BARE_ID = "must be a bare ID (letters, digits and _ @ . + - only, 1 to 254 characters, not primary or me), not a URL or a display name"
        fun id(value: String, field: String? = null) =
            requireGoverned(value.length in 1..254 && value.matches(Regex("[A-Za-z0-9_@.+-]+")) && value !in setOf(".", "..", "primary", "me"), "INVALID_INPUT", field, BARE_ID)
        private fun obj(node: JsonNode, keys: Set<String>, path: String) {
            requireGoverned(node.isObject && node.fieldNames().asSequence().all { it in keys }, "INVALID_CONFIG", path,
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
            requireGoverned(node == null || (node.isArray && node.size() <= 100 && node.all { it.isTextual }), "INVALID_CONFIG", path,
                "must be a list of at most 100 text IDs")
            val values = node?.mapIndexed { index, item -> item.textValue().also { value -> id(value, "$path[$index]") } } ?: emptyList()
            requireGoverned(values.distinct().size == values.size, "INVALID_CONFIG", path, "must not contain the same ID twice")
            return Collections.unmodifiableSet(values.toSet())
        }
        fun parse(node: JsonNode?): GooglePolicy {
            requireGoverned(node != null, "INVALID_CONFIG", ROOT, "are missing; save at least an empty object")
            obj(node!!, setOf("drive", "calendar", "gmail", "maxPages", "maxItems", "maxOutputChars"), ROOT)
            val d = set(node.get("drive")) ?: mapper.createObjectNode()
            val c = set(node.get("calendar")) ?: mapper.createObjectNode()
            val g = set(node.get("gmail")) ?: mapper.createObjectNode()
            obj(d, setOf("enabled", "allowedSharedDriveIds", "blockedSharedDriveIds", "allowMyDrive"), "drive")
            obj(c, setOf("enabled", "allowMyCalendar", "allowedCalendarIds"), "calendar")
            obj(g, setOf("enabled", "requiredLabelIds"), "gmail")
            fun limit(key: String, default: Int): Int {
                val value = set(node.get(key))
                requireGoverned(value == null || value.isInt, "INVALID_CONFIG", key, "must be an integer")
                return value?.intValue() ?: default
            }
            return GooglePolicy(flag(d, "enabled", "drive.enabled"), flag(c, "enabled", "calendar.enabled"), flag(g, "enabled", "gmail.enabled"),
                ids(d.get("allowedSharedDriveIds"), "drive.allowedSharedDriveIds"), ids(d.get("blockedSharedDriveIds"), "drive.blockedSharedDriveIds"),
                flag(d, "allowMyDrive", "drive.allowMyDrive"), flag(c, "allowMyCalendar", "calendar.allowMyCalendar"), ids(c.get("allowedCalendarIds"), "calendar.allowedCalendarIds"),
                ids(g.get("requiredLabelIds"), "gmail.requiredLabelIds"),
                limit("maxPages", 3), limit("maxItems", 100), limit("maxOutputChars", 16384)).also { it.validate() }
        }
        val schema: JsonNode = mapper.readTree("""{
          "type":"object","additionalProperties":false,
          "description":"Every service (Drive, Calendar, Gmail) is off until you tick its Enabled box, and then denies everything until you list what the agent may read. A service that is off exposes no tool at all. Which OAuth scopes each service needs, and which are allowed on this platform, is set in the server connection policy, not here.",
          "properties":{
            "drive":{"type":"object","title":"Drive","additionalProperties":false,
              "description":"Disabled unless Enabled is ticked. Then at least one shared drive must be allowed, or allowMyDrive set.",
              "properties":{
              "enabled":{"type":"boolean","title":"Enable Drive","description":"Gives the agent the Drive tools. Off by default.","default":false},
              "allowedSharedDriveIds":{"type":"array","title":"Allowed shared drive IDs","description":"Bare IDs (the last segment of the shared drive URL). Only files of these shared drives are visible. Each one is queried explicitly.","maxItems":100,"uniqueItems":true,"items":{"type":"string"}},
              "blockedSharedDriveIds":{"type":"array","title":"Blocked shared drive IDs","description":"Explicitly denied shared drives. An ID cannot appear in both lists.","maxItems":100,"uniqueItems":true,"items":{"type":"string"}},
              "allowMyDrive":{"type":"boolean","title":"Allow My Drive","description":"When true, files you own in your own My Drive are visible (not files shared with you).","default":false}}},
            "calendar":{"type":"object","title":"Calendar","additionalProperties":false,
              "description":"Disabled unless Enabled is ticked. Then allow your own calendar and/or list at least one other calendar.",
              "properties":{
              "enabled":{"type":"boolean","title":"Enable Calendar","description":"Gives the agent the Calendar tools. Off by default.","default":false},
              "allowMyCalendar":{"type":"boolean","title":"Allow my calendar","description":"When true, the agent can read the main calendar of the Google account that connects, so each user's own. The agent names it primary. No other calendar comes with it.","default":false},
              "allowedCalendarIds":{"type":"array","title":"Allowed other calendar IDs","description":"Exact IDs of other calendars (an email-like address such as team@group.calendar.google.com). The aliases primary and me are refused here: use Allow my calendar for your own.","maxItems":100,"uniqueItems":true,"items":{"type":"string"}}}},
            "gmail":{"type":"object","title":"Gmail","additionalProperties":false,
              "description":"Disabled unless Enabled is ticked. Then at least one label must be listed. Stopgap: a label is the only grant, and anyone (or any Gmail filter) who adds it to a message makes that message readable by the agent. Labels are not a confidentiality boundary.",
              "properties":{
              "enabled":{"type":"boolean","title":"Enable Gmail","description":"Gives the agent the Gmail tools. Off by default.","default":false},
              "requiredLabelIds":{"type":"array","title":"Required label IDs","description":"A message is readable only if it carries all these labels (label IDs, such as Label_123, not their display names).","maxItems":100,"uniqueItems":true,"items":{"type":"string"}}}},
            "maxPages":{"type":"integer","title":"Max pages per list","minimum":1,"maximum":10,"default":3},
            "maxItems":{"type":"integer","title":"Max items per list","minimum":1,"maximum":100,"default":100},
            "maxOutputChars":{"type":"integer","title":"Max output characters","minimum":1024,"maximum":65536,"default":16384}
          }}""")
    }
}
