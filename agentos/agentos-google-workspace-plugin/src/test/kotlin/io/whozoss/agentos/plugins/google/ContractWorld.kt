package io.whozoss.agentos.plugins.google

/**
 * A small Google Workspace held in memory: the files, mails and events a contract scenario is about, described by what
 * they are (in which drive, owned by whom, carrying which labels), never by how an API returns them.
 *
 * Each backend emulator ([RestEmulator], later the MCP one) answers from the same world in its own protocol, so a
 * scenario written once runs against every backend. [calls] records the semantic operations asked of Google
 * (`drive.get:<id>`, `drive.content:<id>`, `gmail.search`...), so a scenario can say "nothing was fetched" without
 * knowing a URL or a tool name.
 */
internal class GoogleWorld {
    /** The address of the Google account that connected. */
    var account = "connected@example.test"
    val sharedDrives = linkedSetOf<String>()
    val files = linkedMapOf<String, WorldFile>()
    val messages = linkedMapOf<String, WorldMessage>()
    /** Drafts already in the mailbox, written by a person: what gmail_draft_list and gmail_draft_read see. */
    val savedDrafts = linkedMapOf<String, WorldMessage>()
    val events = mutableListOf<WorldEvent>()

    /** What the plugin wrote: drafts and events it created. Drive uploads land in [files]. */
    val drafts = mutableListOf<WorldDraft>()
    val createdEvents = mutableListOf<WorldCreatedEvent>()

    /** Items per page of every list Google answers. */
    var pageSize = 100

    /** Google says a Drive search is incomplete. */
    var incompleteSearch = false

    /** Runs once, right after the content of a file was served: the file changes while it is read. */
    var afterContent: ((WorldFile) -> Unit)? = null

    val calls = mutableListOf<String>()
    private val failures = mutableMapOf<String, Int>()
    private val sequences = mutableMapOf<String, Int>()

    /** Google answers [operation] (e.g. `drive.get:f1`) with this HTTP status. */
    fun fail(operation: String, status: Int) {
        failures[operation] = status
    }

    fun failure(operation: String): Int? = failures[operation]

    fun nextId(prefix: String): String {
        val next = (sequences[prefix] ?: 0) + 1
        sequences[prefix] = next
        return "$prefix$next"
    }

    fun sharedDrive(id: String) {
        sharedDrives.add(id)
    }

    /** A file; without [drive] it is in My Drive, owned by the connected account unless [ownedByMe] is false. */
    fun file(
        id: String,
        name: String = "File $id",
        mime: String = "text/plain",
        drive: String? = null,
        ownedByMe: Boolean = true,
        text: String? = null,
        bytes: ByteArray? = null,
        parent: String? = null,
        trashed: Boolean = false,
        uploadedBy: String? = null,
    ): WorldFile {
        drive?.let { sharedDrives.add(it) }
        val file = WorldFile(
            id, name, mime, drive, ownedByMe, trashed, parent,
            content = bytes ?: (text ?: "").toByteArray(Charsets.UTF_8),
            appMarker = uploadedBy, appAuthorized = uploadedBy != null,
        )
        files[id] = file
        return file
    }

    fun folder(id: String, drive: String? = null, name: String = "Folder $id") = file(id, name, GoogleContent.FOLDER, drive)

    fun shortcut(id: String, target: String, drive: String? = null, name: String = "Link $id") =
        file(id, name, GoogleContent.SHORTCUT, drive).also { it.shortcutTarget = target }

    fun googleDoc(id: String, exports: Map<String, String>, drive: String? = null, name: String = "Doc $id") =
        file(id, name, "application/vnd.google-apps.document", drive).also { file ->
            exports.forEach { (format, text) -> file.exports[format] = text.toByteArray(Charsets.UTF_8) }
        }

    fun message(
        id: String,
        subject: String = "Subject $id",
        labels: List<String> = listOf("INBOX"),
        from: String = "sender@example.test",
        to: String = account,
        body: String = "Body of $id",
        html: Boolean = false,
        attachment: Boolean = false,
    ): WorldMessage = WorldMessage(id, subject, labels, from, to, body, html, attachment).also { messages[id] = it }

    /** A draft of the connected account, not sent: Gmail gives its message the DRAFT label. */
    fun savedDraft(
        id: String,
        subject: String = "Draft $id",
        to: String = "someone@example.test",
        body: String = "Body of $id",
        labels: List<String> = listOf("DRAFT"),
    ): WorldMessage = WorldMessage(id, subject, labels, account, to, body, html = false, attachment = false).also { savedDrafts[id] = it }

    /** An event; `primary` as [calendarId] is the main calendar of the connected account. */
    fun event(
        calendarId: String,
        id: String,
        summary: String,
        start: String,
        end: String,
        attendees: List<String> = emptyList(),
        description: String? = null,
    ): WorldEvent = WorldEvent(calendarId, id, summary, start, end, attendees, description).also { events.add(it) }
}

internal class WorldFile(
    val id: String,
    var name: String,
    var mimeType: String,
    /** Null for My Drive. */
    var sharedDrive: String?,
    var ownedByMe: Boolean,
    var trashed: Boolean,
    var parent: String?,
    var content: ByteArray,
    /** The mark of the integration that uploaded it, null for a file written by a person. */
    var appMarker: String? = null,
    var appAuthorized: Boolean = false,
) {
    var shortcutTarget: String? = null
    val exports = mutableMapOf<String, ByteArray>()
    var modifiedTime = "2026-11-27T10:00:00Z"
    val text: String get() = String(content, Charsets.UTF_8)
}

internal data class WorldMessage(
    val id: String,
    val subject: String,
    val labels: List<String>,
    val from: String,
    val to: String,
    val body: String,
    /** Sent as HTML with a plain-text alternative. */
    val html: Boolean,
    val attachment: Boolean,
) {
    val threadId: String get() = "t-$id"
}

internal data class WorldEvent(
    val calendarId: String,
    val id: String,
    val summary: String,
    val start: String,
    val end: String,
    val attendees: List<String>,
    val description: String?,
)

internal data class WorldDraft(val to: List<String>, val cc: List<String>, val subject: String, val body: String)

internal data class WorldCreatedEvent(
    val calendarId: String,
    val summary: String,
    val attendees: List<String>,
    val guestsCanModify: Boolean,
    val guestsCanInviteOthers: Boolean,
    val invitationsSent: Boolean,
)
