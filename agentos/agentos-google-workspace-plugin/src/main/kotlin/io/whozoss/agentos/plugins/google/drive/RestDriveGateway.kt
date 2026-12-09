package io.whozoss.agentos.plugins.google.drive

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.agentos.plugins.google.GoogleDriveWriter
import io.whozoss.agentos.plugins.google.GoogleRequest
import io.whozoss.agentos.plugins.google.Page
import io.whozoss.agentos.plugins.google.RestClient
import io.whozoss.agentos.plugins.google.requireGoverned

/**
 * [DriveGateway] over the Drive REST API v3. A shared drive is asked with `corpora=drive`, My Drive with
 * `corpora=user` and `'me' in owners`; an `incompleteSearch` fails the page.
 */
internal class RestDriveGateway(private val rest: RestClient) : DriveGateway {
    override fun file(id: String): DriveFile =
        fileOf(rest.get("/drive/v3/files/$id", mapOf("fields" to FIELDS, "supportsAllDrives" to "true")))

    override fun search(filter: DriveFilter, scope: DriveScope, cursor: String?): Page<DriveFile> {
        val filters = mutableListOf("trashed = false")
        // A keyword is looked for in the name and in the content: what a user means by "search my Drive".
        filter.query?.let { filters.add("(name contains ${driveQuoted(it)} or fullText contains ${driveQuoted(it)})") }
        filter.fullText?.let { filters.add("fullText contains ${driveQuoted(it)}") }
        filter.mimeType?.let { filters.add("mimeType = '$it'") }
        filter.folderId?.let { filters.add("${driveQuoted(it)} in parents") }
        val q = filters.joinToString(" and ")
        val common = mapOf("pageSize" to "100", "spaces" to "drive", "supportsAllDrives" to "true", "fields" to "nextPageToken,incompleteSearch,files($FIELDS)")
        val where = when (scope) {
            is DriveScope.SharedDrive -> mapOf("q" to q, "corpora" to "drive", "driveId" to scope.id, "includeItemsFromAllDrives" to "true")
            // What others shared into My Drive is denied anyway: only the files I own are asked for.
            DriveScope.MyDrive -> mapOf("q" to "$q and 'me' in owners", "corpora" to "user", "includeItemsFromAllDrives" to "false")
        }
        val page = rest.get("/drive/v3/files", common + where + (cursor?.let { mapOf("pageToken" to it) } ?: emptyMap()))
        val incomplete = page.get("incompleteSearch")
        requireGoverned(incomplete == null || (incomplete.isBoolean && !incomplete.booleanValue()), "UPSTREAM_ERROR")
        return Page(RestClient.objects(page, "files").map { fileOf(it) }, RestClient.cursor(page))
    }

    override fun content(file: DriveFile, format: String?, maxBytes: Long): DriveContent {
        val request = if (format != null) {
            GoogleRequest("/drive/v3/files/${file.id}/export", mapOf("mimeType" to format), content = true, maxBytes = maxBytes)
        } else {
            GoogleRequest("/drive/v3/files/${file.id}", mapOf("alt" to "media", "supportsAllDrives" to "true"), content = true, maxBytes = maxBytes)
        }
        val response = rest.raw(request)
        return DriveContent(response.body, response.contentType)
    }

    private fun fileOf(node: JsonNode): DriveFile {
        requireGoverned(node.isObject, "UPSTREAM_ERROR")
        val drive = RestClient.optionalText(node, "driveId")
        requireGoverned(drive == null || drive.isNotBlank(), "UPSTREAM_ERROR")
        // The mark of the integration that uploaded the file, kept only when Google says the application may use it.
        val properties = node.get("appProperties")?.takeIf { it.isObject }
        val uploadedBy = if (RestClient.flag(node, "isAppAuthorized") && properties != null &&
            properties.path(GoogleDriveWriter.CREATED_KEY).asText("") == "true") {
            properties.get(GoogleDriveWriter.INTEGRATION_KEY)?.takeIf { it.isTextual }?.textValue()
        } else {
            null
        }
        return DriveFile(
            id = RestClient.text(node, "id"),
            name = RestClient.optionalText(node, "name"),
            mimeType = RestClient.text(node, "mimeType"),
            sharedDriveId = drive,
            ownedByMe = drive == null && RestClient.flag(node, "ownedByMe"),
            trashed = RestClient.flag(node, "trashed"),
            size = driveScalar(node, "size"),
            modifiedTime = RestClient.optionalText(node, "modifiedTime"),
            webViewLink = RestClient.optionalText(node, "webViewLink"),
            shortcutTarget = node.get("shortcutDetails")?.takeUnless { it.isNull }?.let { RestClient.text(it, "targetId") },
            uploadedBy = uploadedBy,
        )
    }

    private companion object {
        // isAppAuthorized and appProperties tell whether this integration uploaded the file (see GoogleDriveWriter.editable).
        const val FIELDS = "id,name,mimeType,driveId,ownedByMe,trashed,size,modifiedTime,webViewLink,isAppAuthorized,appProperties,shortcutDetails(targetId,targetMimeType)"
    }
}
