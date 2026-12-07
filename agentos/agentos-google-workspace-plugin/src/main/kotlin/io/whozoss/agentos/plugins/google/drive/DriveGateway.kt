package io.whozoss.agentos.plugins.google.drive

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.agentos.plugins.google.GoogleContent
import io.whozoss.agentos.plugins.google.Page
import io.whozoss.agentos.plugins.google.requireGoverned

/**
 * What the plugin knows of a Drive file: the facts the policy decides on (shared drive, ownership, trash, shortcut
 * target, the integration that uploaded it) and what an agent may see. Never the raw answer of Google.
 *
 * [ownedByMe] is true only for a file of My Drive owned by the connected account. [uploadedBy] is the mark of the
 * integration that uploaded the file, set only when Google says the application may use it (REST only: the Drive MCP
 * server gives no application properties).
 */
internal data class DriveFile(
    val id: String,
    val name: String?,
    val mimeType: String,
    val sharedDriveId: String?,
    val ownedByMe: Boolean,
    val trashed: Boolean,
    val size: String?,
    val modifiedTime: String?,
    val webViewLink: String?,
    val shortcutTarget: String?,
    val uploadedBy: String? = null,
)

/** What a list looks for. Values are given as the agent typed them: each gateway quotes them for its query language. */
internal data class DriveFilter(
    val query: String? = null,
    val fullText: String? = null,
    val mimeType: String? = null,
    val folderId: String? = null,
)

/** Where a list looks: one shared drive, or the files of My Drive the connected account owns. */
internal sealed interface DriveScope {
    data class SharedDrive(val id: String) : DriveScope

    data object MyDrive : DriveScope
}

/** The content of a file as Google gave it. [contentType] may carry a charset. */
internal class DriveContent(val bytes: ByteArray, val contentType: String) {
    val mediaType: String get() = contentType.substringBefore(';').trim()
    val text: String get() = String(bytes, GoogleContent.charsetOf(contentType))
}

/**
 * Google Drive as the policy needs it. A gateway translates and fails closed on a malformed answer
 * (`UPSTREAM_ERROR`); it takes no authorization decision: which drives are asked and which files pass is decided by
 * [DriveReader], which checks again every file a gateway returns.
 */
internal interface DriveGateway {
    fun file(id: String): DriveFile

    /** One page of the files of [scope] matching [filter], trashed files excluded. */
    fun search(filter: DriveFilter, scope: DriveScope, cursor: String?): Page<DriveFile>

    /**
     * The content of [file]: exported to [format] for a Google type, as it is otherwise ([format] null). Larger than
     * [maxBytes]: `LIMIT_EXCEEDED`, never cut.
     */
    fun content(file: DriveFile, format: String?, maxBytes: Long): DriveContent
}

/** A value of a Drive query, quoted and escaped: no quote of the agent can close it. */
internal fun driveQuoted(value: String) = "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"

/** A size or another scalar Google may write as a number or as text. */
internal fun driveScalar(node: JsonNode, key: String): String? {
    val value = node.get(key)?.takeUnless { it.isNull } ?: return null
    requireGoverned(value.isTextual || value.isNumber, "UPSTREAM_ERROR")
    return value.asText()
}
