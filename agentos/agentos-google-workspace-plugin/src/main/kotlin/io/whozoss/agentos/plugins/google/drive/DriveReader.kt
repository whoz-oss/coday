package io.whozoss.agentos.plugins.google.drive

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.plugins.google.GoogleContent
import io.whozoss.agentos.plugins.google.GoogleDriveWriter
import io.whozoss.agentos.plugins.google.GoogleOperation
import io.whozoss.agentos.plugins.google.GooglePolicy
import io.whozoss.agentos.plugins.google.ItemBudget
import io.whozoss.agentos.plugins.google.ListBudget
import io.whozoss.agentos.plugins.google.Paging
import io.whozoss.agentos.plugins.google.Refusal
import io.whozoss.agentos.plugins.google.requireGoverned
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * The read policy of Drive, whatever the protocol of its [drive] gateway.
 *
 * - A file passes when it is not trashed and is in an allowed, not blocked, shared drive, or in My Drive and owned by
 *   the connected account when My Drive is allowed.
 * - A shortcut needs its target to pass too, fetched again; a shortcut to a shortcut is not followed.
 * - A list asks each allowed shared drive, and My Drive when allowed; a folder is browsed only once it passes. Each
 *   of these queries has its own page budget; the item budget is shared by all of them, and only the files that pass
 *   use it. Over a budget, the whole list fails.
 * - A read fetches the policy facts again after the content, and drops the content if they changed or no longer pass.
 *
 * [editMarker], when set, is the mark of the files the integration uploaded ([GoogleDriveWriter.marker]): metadata
 * then says which files `drive_update` may change (`editable: true`). It is null when that tool does not exist.
 */
internal class DriveReader(
    private val policy: GooglePolicy,
    private val drive: DriveGateway,
    private val editMarker: String? = null,
) {
    companion object {
        /** The folder of the case exchange that downloaded Drive files go to: what `savedTo` paths start with. */
        const val DOWNLOAD_FOLDER = "google-drive"
        /** Room kept in the output budget for the metadata around an inline text and its truncation marker. */
        private const val INLINE_HEADROOM = 512
    }

    private val mapper = jacksonObjectMapper()

    /** Whether [file] passes the read policy. [GoogleDriveWriter] writes only where it may read. */
    fun allowed(file: DriveFile): Boolean = !file.trashed && when (val shared = file.sharedDriveId) {
        null -> policy.myDrive && file.ownedByMe
        else -> shared in policy.allowedDrives && shared !in policy.blockedDrives
    }

    /** The live metadata of one file, refused unless it passes the read policy. */
    fun driveFile(id: String): DriveFile {
        GooglePolicy.id(id)
        val file = drive.file(id)
        requireGoverned(file.id == id, "UPSTREAM_ERROR")
        requireGoverned(allowed(file))
        return file
    }

    /** The file a read is about: the file itself, or the target of a shortcut once the target passes the policy too. */
    private fun readable(file: DriveFile): DriveFile {
        if (file.mimeType != GoogleContent.SHORTCUT) return file
        val target = driveFile(file.shortcutTarget ?: throw Refusal("UPSTREAM_ERROR"))
        requireGoverned(target.mimeType != GoogleContent.SHORTCUT, "UNSUPPORTED", reason = "a shortcut to a shortcut is not followed")
        return target
    }

    private fun metadata(file: DriveFile): JsonNode = mapper.createObjectNode().apply {
        put("id", file.id)
        file.name?.let { put("name", it) }
        put("mimeType", file.mimeType)
        file.size?.let { put("size", it) }
        file.modifiedTime?.let { put("modifiedTime", it) }
        file.webViewLink?.let { put("webViewLink", it) }
        if (editMarker != null && GoogleDriveWriter.editable(policy, file, editMarker)) put("editable", true)
    }

    private fun list(args: JsonNode): JsonNode {
        requireGoverned(policy.myDrive || policy.allowedDrives.isNotEmpty())
        val mimeType = args.get("mimeType")?.textValue()?.also {
            requireGoverned(GoogleContent.MIME_TYPE.matches(it), "INVALID_INPUT", reason = "mimeType must be a bare MIME type such as application/pdf")
        }
        // A folder is browsed only once it passes the policy itself, and then only its own drive is asked.
        val folder = args.get("folderId")?.textValue()?.let { id ->
            driveFile(id).also { requireGoverned(it.mimeType == GoogleContent.FOLDER, "INVALID_INPUT", reason = "folderId must be the ID of a folder") }
        }
        val filter = DriveFilter(args.get("query")?.textValue(), args.get("fullText")?.textValue(), mimeType, folder?.id)
        val scopes = mutableListOf<DriveScope>()
        if (folder == null) {
            policy.allowedDrives.forEach { scopes.add(DriveScope.SharedDrive(it)) }
            if (policy.myDrive) scopes.add(DriveScope.MyDrive)
        } else {
            val shared = folder.sharedDriveId
            if (shared != null) scopes.add(DriveScope.SharedDrive(shared)) else if (policy.myDrive) scopes.add(DriveScope.MyDrive)
        }
        // maxPages per drive asked, maxItems for the whole list: three allowed drives and My Drive must not exhaust
        // the default page budget before the last one is asked.
        val items = ItemBudget(policy.maxItems)
        val files = scopes.flatMap { scope ->
            Paging.collect<DriveFile>(ListBudget(policy.maxPages, items), { allowed(it) }) { cursor -> drive.search(filter, scope, cursor) }
        }
        val result = files.filter { file ->
            allowed(file) && try {
                readable(file)
                true
            } catch (e: Refusal) {
                // A shortcut whose target is missing or not readable is left out; any other failure fails the list.
                when (e.code) {
                    "POLICY_DENIED", "UNSUPPORTED", "NOT_FOUND" -> false
                    else -> throw e
                }
            }
        }.distinctBy { it.id }.map { metadata(it) }
        return mapper.createObjectNode().set<JsonNode>("files", mapper.valueToTree(result))
    }

    /**
     * Reads any allowed file. A Google type is exported (its default format, or the one asked for among those Google
     * offers for it); any other file is downloaded as it is. Text is returned inline when it fits the output budget.
     * Otherwise, and for every binary file, it is saved to the case exchange when a download directory is configured;
     * without one, text is truncated with a marker and a binary file is refused before its content is fetched.
     */
    private fun read(args: JsonNode): JsonNode {
        val id = args.get("fileId").textValue()
        val requested = args.get("format")?.textValue()
        val file = readable(driveFile(id))
        val mime = file.mimeType
        requireGoverned(mime != GoogleContent.FOLDER, "UNSUPPORTED", reason = "a folder has no content: list it with drive_list and folderId")
        val (format, expected) = if (mime.startsWith(GoogleContent.GOOGLE_TYPE_PREFIX)) {
            val formats = GoogleContent.EXPORTS[mime]
                ?: throw Refusal("UNSUPPORTED", reason = "Google cannot export this type of file (forms, sites, maps...)")
            // A Sheet exported as CSV loses every tab but the first: with somewhere to save it, xlsx keeps them all.
            val chosen = requested ?: if (mime == GoogleContent.SPREADSHEET && policy.downloadDirectory != null) GoogleContent.XLSX else formats.first()
            requireGoverned(chosen in formats, "INVALID_INPUT", reason = "format must be one of: ${formats.joinToString(", ")}")
            chosen to chosen
        } else {
            requireGoverned(requested == null || requested == mime, "UNSUPPORTED",
                reason = "format only applies to Google Docs, Sheets, Slides and Drawings; other files are read as they are")
            null to mime
        }
        // Known before the download: a binary file with nowhere to save it is refused without fetching its content.
        requireGoverned(GoogleContent.isTextual(expected) || policy.downloadDirectory != null, "UNSUPPORTED",
            reason = "this file is binary ($expected): set drive.downloadDirectory to {{CASE_EXCHANGE}} to read it")
        val content = drive.content(file, format, policy.maxDownloadBytes)
        val after = readable(driveFile(id))
        requireGoverned(after == file, "UPSTREAM_ERROR", reason = "the file changed while it was read; read it again")
        val type = content.mediaType.ifEmpty { expected }
        val result = mapper.createObjectNode().put("id", file.id).put("name", file.name ?: "").put("mimeType", mime)
        if (type != mime) result.put("format", type)
        return when {
            GoogleContent.isTextual(type) -> inlineOrSaved(result, content, file, type)
            policy.downloadDirectory != null -> saved(result, content, file, type)
            else -> throw Refusal("UNSUPPORTED", reason = "this file is binary ($type): set drive.downloadDirectory to {{CASE_EXCHANGE}} to read it")
        }
    }

    private fun inlineOrSaved(result: ObjectNode, content: DriveContent, file: DriveFile, type: String): JsonNode {
        val text = content.text
        val budget = policy.maxOutputChars - INLINE_HEADROOM
        val inline = result.deepCopy().put("text", text)
        return when {
            inline.toString().length <= budget -> inline
            policy.downloadDirectory != null -> saved(result, content, file, type)
            else -> {
                // The longest prefix whose JSON fits: escaping can make the JSON longer than the text.
                var shown = minOf(text.length, budget)
                var node: ObjectNode
                do {
                    node = result.deepCopy().put("truncated", true).put("text", text.take(shown) +
                        "... [truncated: showing $shown of ${text.length} chars; set drive.downloadDirectory to {{CASE_EXCHANGE}} to read the whole file]")
                    shown = shown * 3 / 4
                } while (node.toString().length > policy.maxOutputChars && shown > 0)
                node
            }
        }
    }

    /** Writes the file under the download folder of the case exchange, atomically, and answers its relative path. */
    private fun saved(result: ObjectNode, content: DriveContent, file: DriveFile, type: String): JsonNode {
        val root = policy.downloadDirectory?.let { runCatching { Path.of(it) }.getOrNull() }
        // The saved token is resolved by the service for each run; an unresolved one is never used as a path.
        requireGoverned(root != null && root.isAbsolute, "UNSUPPORTED", reason = "the case exchange is not available to this run")
        val folder = root!!.resolve(DOWNLOAD_FOLDER).normalize()
        val name = GoogleContent.fileName(file.id, file.name ?: "", GoogleContent.extension(type))
        val target = folder.resolve(name).normalize()
        requireGoverned(target.parent == folder, "UNSUPPORTED")
        Files.createDirectories(folder)
        val temporary = Files.createTempFile(folder, ".download-", ".part")
        try {
            Files.write(temporary, content.bytes)
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temporary)
        }
        return result.put("savedTo", "$DOWNLOAD_FOLDER/$name").put("bytes", content.bytes.size)
            .put("hint", "Open it with the case exchange file tools: readDocument (docx), readAsImage (pdf, pptx, images), readSpreadsheet (xlsx), readFile (text).")
    }

    fun execute(operation: GoogleOperation, args: JsonNode): JsonNode = when (operation) {
        GoogleOperation.DRIVE_LIST -> list(args)
        GoogleOperation.DRIVE_METADATA -> driveFile(args.get("fileId").textValue()).also { readable(it) }.let { metadata(it) }
        GoogleOperation.DRIVE_READ -> read(args)
        else -> throw Refusal("UNSUPPORTED")
    }
}
