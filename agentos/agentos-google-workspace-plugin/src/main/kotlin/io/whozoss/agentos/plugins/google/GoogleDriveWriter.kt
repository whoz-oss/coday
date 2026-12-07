package io.whozoss.agentos.plugins.google

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.UUID

/**
 * The Drive writes of the plugin: upload a new file, and replace the content of a file this integration uploaded.
 *
 * Two independent barriers keep "edit only what the agent created":
 * - Google: with the `drive.file` scope, the application can change only the files it created (or a user opened with
 *   it), never a file written by a person;
 * - the plugin: a file is updated only when it passes the read policy, sits in a writable drive, Google says the
 *   application may use it (`isAppAuthorized`) and it carries the mark of this integration in its `appProperties`,
 *   which only the application can read or write. The mark is the namespace and the name of the integration
 *   ([marker]): an integration deleted and created again under its name keeps editing its files, a renamed one does not.
 *
 * Every byte sent is built here: the JSON metadata (name, MIME type, parents, appProperties, nothing else) and the
 * multipart body. A file is never converted to a Google type, never moved (no `addParents`/`removeParents`), never
 * deleted or shared. All checks run before the request: a refused write sends nothing.
 */
internal class GoogleDriveWriter(
    private val policy: GooglePolicy,
    private val transport: GoogleTransport,
    private val token: String,
    private val marker: String,
) {
    companion object {
        const val CREATED_KEY = "agentosCreated"
        const val INTEGRATION_KEY = "agentosIntegration"
        const val MAX_CONTENT_CHARS = 262144
        const val MAX_SOURCE_CHARS = 1024
        private const val OCTET_STREAM = "application/octet-stream"
        private const val FILE_FIELDS = "id,name,mimeType,driveId,webViewLink"
        /** Key files are never uploaded, even from the case exchange, as the file plugin refuses to read them. */
        private val SENSITIVE = listOf(".key", ".pem")
        private const val EDIT_RULE = "only files uploaded by this integration, in a drive it may write to, can be updated"

        /** The mark of the files an integration uploads: its namespace and its name (unique within a namespace). */
        fun marker(namespaceId: UUID, integrationName: String): String = "$namespaceId/$integrationName"

        /**
         * Whether `drive_update` may change [file], whose metadata already passed the read policy: a plain file (no
         * folder, shortcut or Google type), in a writable drive, that the application may use and that carries [marker].
         */
        fun editable(policy: GooglePolicy, file: JsonNode, marker: String): Boolean {
            val mime = file.path("mimeType").asText("")
            val properties = file.get("appProperties")
            return policy.driveWriteEnabled && !mime.startsWith(GoogleContent.GOOGLE_TYPE_PREFIX) && writable(policy, file) &&
                file.path("isAppAuthorized").let { it.isBoolean && it.booleanValue() } &&
                properties != null && properties.isObject &&
                properties.path(CREATED_KEY).asText("") == "true" && properties.path(INTEGRATION_KEY).asText("") == marker
        }

        /** Whether [file] (or folder) is in a drive the agent may write to: a writable shared drive, or my own My Drive. */
        fun writable(policy: GooglePolicy, file: JsonNode): Boolean = when (val drive = file.get("driveId")?.takeIf { it.isTextual }?.textValue()) {
            null -> policy.writeMyDrive && file.path("ownedByMe").let { it.isBoolean && it.booleanValue() }
            else -> drive in policy.writableDrives && drive !in policy.blockedDrives
        }
    }

    private val mapper = jacksonObjectMapper()
    private val reader = GoogleReader(policy, transport, token)

    private fun requireOk(response: GoogleResponse) = when (response.status) {
        200 -> Unit
        404 -> throw Refusal("NOT_FOUND", reason = "HTTP 404")
        else -> throw Refusal("UPSTREAM_ERROR", reason = "HTTP ${response.status}")
    }

    private fun text(node: JsonNode, key: String): String {
        requireGoverned(node.has(key) && node.get(key).isTextual && node.get(key).textValue().isNotBlank(), "UPSTREAM_ERROR")
        return node.get(key).textValue()
    }

    private fun send(request: GoogleRequest): JsonNode {
        val response = transport.send(request, token)
        requireOk(response)
        requireGoverned(response.contentType.substringBefore(';').trim() == "application/json" && response.body.size <= GoogleRequest.METADATA_MAX_BYTES, "UPSTREAM_ERROR")
        return mapper.readTree(response.text).also { requireGoverned(it.isObject, "UPSTREAM_ERROR") }
    }

    /** What is written: a file of the case exchange ([source]) or the text given ([content]), exactly one of the two. */
    private class Payload(val bytes: ByteArray, val name: String?)

    private fun payload(args: JsonNode): Payload {
        val source = args.get("source")?.textValue()
        val content = args.get("content")?.textValue()
        requireGoverned((source == null) != (content == null), "INVALID_INPUT", reason = "give either source (a file of the case exchange) or content (text), not both")
        val payload = if (content != null) Payload(content.toByteArray(Charsets.UTF_8), null) else sourceFile(source!!)
        requireGoverned(payload.bytes.size <= policy.maxUploadBytes, "LIMIT_EXCEEDED",
            reason = "the file is larger than driveWrite.maxUploadBytes (${policy.maxUploadBytes} bytes)")
        return payload
    }

    /**
     * A file of the case exchange, by its relative path. The path stays under the exchange root once normalized and
     * once links are resolved; no segment may be hidden (`.env`, `.git`...), and key files are refused.
     */
    private fun sourceFile(source: String): Payload {
        val root = policy.downloadDirectory?.let { runCatching { Path.of(it) }.getOrNull() }
        requireGoverned(root != null && root.isAbsolute, "UNSUPPORTED",
            reason = "source needs the case exchange: set drive.downloadDirectory to {{CASE_EXCHANGE}}, or give content")
        val segments = source.split('/')
        requireGoverned(!source.startsWith("/") && '\\' !in source && ':' !in source && segments.none { it.isEmpty() || it.startsWith(".") } &&
            SENSITIVE.none { source.lowercase().endsWith(it) }, "INVALID_INPUT",
            reason = "source must be a relative path of the case exchange, such as reports/q3.docx, without hidden files")
        val base = root!!.normalize()
        val target = base.resolve(source).normalize()
        requireGoverned(target.startsWith(base) && target != base, "INVALID_INPUT", reason = "source must stay in the case exchange")
        val real = try {
            target.toRealPath()
        } catch (_: NoSuchFileException) {
            throw Refusal("NOT_FOUND", reason = "no such file in the case exchange")
        }
        requireGoverned(real.startsWith(base.toRealPath()) && Files.isRegularFile(real), "INVALID_INPUT", reason = "source must be a file of the case exchange")
        requireGoverned(Files.size(real) <= policy.maxUploadBytes, "LIMIT_EXCEEDED",
            reason = "the file is larger than driveWrite.maxUploadBytes (${policy.maxUploadBytes} bytes)")
        return Payload(Files.readAllBytes(real), real.fileName.toString())
    }

    /** A bare MIME type that is not a Google type: an upload is stored as it is, never converted. */
    private fun uploadType(requested: String?, name: String, sourceName: String?, fromText: Boolean): String {
        requested?.let {
            requireGoverned(GoogleContent.MIME_TYPE.matches(it) && !it.startsWith(GoogleContent.GOOGLE_TYPE_PREFIX), "INVALID_INPUT",
                reason = "mimeType must be a bare MIME type such as application/pdf, not a Google type: files are stored as they are")
            return it
        }
        return GoogleContent.mimeTypeOf(name) ?: sourceName?.let { GoogleContent.mimeTypeOf(it) } ?: if (fromText) "text/plain" else OCTET_STREAM
    }

    /** The name of a file in Drive: one line, not blank (control characters were refused with the arguments). */
    private fun driveName(raw: String): String = raw.trim().also {
        requireGoverned(it.isNotEmpty() && it != "." && it != "..", "INVALID_INPUT", reason = "name must not be blank")
    }

    /**
     * Where a new file goes: a folder that passes the read policy and sits in a writable drive, a writable shared
     * drive (its root), My Drive (its root) when allowed, or the only writable shared drive. Returns the parent IDs
     * (none for the root of My Drive) and the drive for the audit.
     */
    private fun destination(args: JsonNode): Pair<List<String>, String> {
        val folderId = args.get("folderId")?.textValue()
        val driveId = args.get("driveId")?.textValue()
        requireGoverned(folderId == null || driveId == null, "INVALID_INPUT", reason = "give folderId or driveId, not both")
        return when {
            folderId != null -> {
                val folder = reader.driveFile(folderId)
                requireGoverned(text(folder, "mimeType") == GoogleContent.FOLDER, "INVALID_INPUT", reason = "folderId must be the ID of a folder")
                requireGoverned(writable(policy, folder), reason = "this folder is in a drive the agent may only read")
                listOf(folderId) to (folder.get("driveId")?.textValue() ?: GoogleWriter.AUDIT_MY_DRIVE)
            }
            driveId != null -> {
                requireGoverned(driveId in policy.writableDrives, reason = "this shared drive is not one the agent may write to")
                listOf(driveId) to driveId
            }
            policy.writeMyDrive -> emptyList<String>() to GoogleWriter.AUDIT_MY_DRIVE
            policy.writableDrives.size == 1 -> policy.writableDrives.single().let { listOf(it) to it }
            else -> throw Refusal("INVALID_INPUT", reason = "name the destination: folderId, or driveId among the writable shared drives")
        }
    }

    /**
     * The `multipart/related` body of an upload: the metadata as JSON, then the bytes as they are. The boundary is
     * random and checked against the content, so no part of the file can close the metadata or open another part.
     */
    fun multipart(metadata: String, mimeType: String, bytes: ByteArray): GoogleUpload {
        var boundary: String
        do {
            boundary = "agentos-" + UUID.randomUUID().toString().replace("-", "")
        } while (String(bytes, Charsets.ISO_8859_1).contains(boundary))
        val out = ByteArrayOutputStream(bytes.size + metadata.length + 256)
        fun write(value: String) = out.write(value.toByteArray(Charsets.UTF_8))
        write("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n")
        write("--$boundary\r\nContent-Type: $mimeType\r\n\r\n")
        out.write(bytes)
        write("\r\n--$boundary--\r\n")
        return GoogleUpload("multipart/related; boundary=$boundary", out.toByteArray())
    }

    private fun answer(file: JsonNode, id: String) = mapper.createObjectNode().apply {
        put("fileId", id)
        listOf("name", "mimeType", "webViewLink").forEach { key -> file.get(key)?.takeIf { it.isTextual }?.let { put(key, it.textValue()) } }
    }

    private fun upload(args: JsonNode): GoogleWriter.Result {
        val name = driveName(args.get("name").textValue())
        val (parents, drive) = destination(args)
        val payload = payload(args)
        val mimeType = uploadType(args.get("mimeType")?.textValue(), name, payload.name, args.has("content"))
        val metadata = mapper.createObjectNode().apply {
            put("name", name)
            put("mimeType", mimeType)
            if (parents.isNotEmpty()) putArray("parents").apply { parents.forEach { add(it) } }
            putObject("appProperties").put(CREATED_KEY, "true").put(INTEGRATION_KEY, marker)
        }.toString()
        val created = send(GoogleRequest("/upload/drive/v3/files",
            mapOf("uploadType" to "multipart", "supportsAllDrives" to "true", "fields" to FILE_FIELDS),
            method = GoogleMethod.POST, upload = multipart(metadata, mimeType, payload.bytes)))
        val fileId = text(created, "id").also { GooglePolicy.id(it) }
        val output = answer(created, fileId).put("bytes", payload.bytes.size)
            .put("note", "Uploaded. drive_update can replace the content of this file later.")
        return GoogleWriter.Result(output, mapOf(GoogleWriter.AUDIT_CREATED_ID to fileId, GoogleWriter.AUDIT_DRIVE_ID to drive))
    }

    private fun update(args: JsonNode): GoogleWriter.Result {
        val fileId = args.get("fileId").textValue()
        // Live metadata, through the read policy: a shortcut is not followed, it is not a file this integration uploaded.
        val file = reader.driveFile(fileId)
        requireGoverned(editable(policy, file, marker), reason = EDIT_RULE)
        val payload = payload(args)
        val mimeType = text(file, "mimeType")
        // The type stays the one of the file: only the name may change with the content, nothing else.
        val metadata = mapper.createObjectNode().apply {
            args.get("name")?.textValue()?.let { put("name", driveName(it)) }
        }.toString()
        val updated = send(GoogleRequest("/upload/drive/v3/files/$fileId",
            mapOf("uploadType" to "multipart", "supportsAllDrives" to "true", "fields" to FILE_FIELDS),
            method = GoogleMethod.PATCH, upload = multipart(metadata, mimeType, payload.bytes)))
        requireGoverned(text(updated, "id") == fileId, "UPSTREAM_ERROR")
        val drive = file.get("driveId")?.textValue() ?: GoogleWriter.AUDIT_MY_DRIVE
        val output = answer(updated, fileId).put("bytes", payload.bytes.size).put("updated", true)
        return GoogleWriter.Result(output, mapOf(GoogleWriter.AUDIT_UPDATED_ID to fileId, GoogleWriter.AUDIT_DRIVE_ID to drive))
    }

    fun execute(operation: GoogleOperation, args: JsonNode): GoogleWriter.Result = when (operation) {
        GoogleOperation.DRIVE_UPLOAD -> upload(args)
        GoogleOperation.DRIVE_UPDATE -> update(args)
        else -> throw Refusal("UNSUPPORTED")
    }
}
