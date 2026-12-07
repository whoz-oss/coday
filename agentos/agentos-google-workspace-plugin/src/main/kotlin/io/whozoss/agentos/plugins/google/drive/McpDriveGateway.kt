package io.whozoss.agentos.plugins.google.drive

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.whozoss.agentos.plugins.google.Page
import io.whozoss.agentos.plugins.google.Refusal
import io.whozoss.agentos.plugins.google.RestClient
import io.whozoss.agentos.plugins.google.mcp.McpClient
import io.whozoss.agentos.plugins.google.requireGoverned
import java.util.Base64

/**
 * [DriveGateway] over the Drive MCP server (`search_files`, `get_file_metadata`, `download_file_content`).
 *
 * - A shared drive is asked with `'<id>' in ancestors`, My Drive with `owner = 'me'`; the policy then checks the
 *   `sharedDriveId` of every file, as with the REST API.
 * - The server gives the owner's address, not `ownedByMe`: a file of My Drive is mine when its owner is the owner of
 *   the root of My Drive (read once, with the Drive scope only).
 * - Content snippets are never asked for. The content comes as base64: [maxBytes] applies to the decoded bytes.
 * - No application properties: [DriveFile.uploadedBy] is always null, so reads never mark a file editable.
 */
internal class McpDriveGateway(private val mcp: McpClient) : DriveGateway {
    private val nodes = JsonNodeFactory.instance
    private var account: String? = null

    /** The address of the connected account: the owner of the root of its My Drive. */
    private fun account(): String = account ?: RestClient.text(
        mcp.call("get_file_metadata", nodes.objectNode().put("fileId", ROOT).put("excludeContentSnippets", true)), "owner",
    ).lowercase().also { account = it }

    override fun file(id: String): DriveFile =
        fileOf(mcp.call("get_file_metadata", nodes.objectNode().put("fileId", id).put("excludeContentSnippets", true)))

    override fun search(filter: DriveFilter, scope: DriveScope, cursor: String?): Page<DriveFile> {
        val terms = mutableListOf("trashed = false")
        filter.query?.let { terms.add("(title contains ${driveQuoted(it)} or fullText contains ${driveQuoted(it)})") }
        filter.fullText?.let { terms.add("fullText contains ${driveQuoted(it)}") }
        filter.mimeType?.let { terms.add("mimeType = '$it'") }
        filter.folderId?.let { terms.add("parentId = ${driveQuoted(it)}") }
        terms.add(when (scope) {
            is DriveScope.SharedDrive -> "${driveQuoted(scope.id)} in ancestors"
            DriveScope.MyDrive -> "owner = 'me'"
        })
        val args = nodes.objectNode().put("query", terms.joinToString(" and ")).put("pageSize", 100).put("excludeContentSnippets", true)
        cursor?.let { args.put("pageToken", it) }
        val page = mcp.call("search_files", args)
        return Page(RestClient.objects(page, "files").map { fileOf(it) }, RestClient.cursor(page))
    }

    override fun content(file: DriveFile, format: String?, maxBytes: Long): DriveContent {
        val args = nodes.objectNode().put("fileId", file.id)
        format?.let { args.put("exportMimeType", it) }
        val answer = mcp.call("download_file_content", args, McpClient.contentLimit(maxBytes))
        val encoded = RestClient.optionalText(answer, "content") ?: ""
        val tooLarge = "the file is larger than drive.maxDownloadBytes"
        requireGoverned(encoded.length <= maxBytes / 3 * 4 + 8, "LIMIT_EXCEEDED", reason = tooLarge)
        val bytes = runCatching { Base64.getDecoder().decode(encoded) }
            .recoverCatching { Base64.getUrlDecoder().decode(encoded) }
            .getOrElse { throw Refusal("UPSTREAM_ERROR") }
        requireGoverned(bytes.size <= maxBytes, "LIMIT_EXCEEDED", reason = tooLarge)
        return DriveContent(bytes, format ?: RestClient.optionalText(answer, "mimeType") ?: file.mimeType)
    }

    private fun fileOf(node: JsonNode): DriveFile {
        requireGoverned(node.isObject, "UPSTREAM_ERROR")
        val drive = RestClient.optionalText(node, "sharedDriveId")
        requireGoverned(drive == null || drive.isNotBlank(), "UPSTREAM_ERROR")
        val owner = RestClient.optionalText(node, "owner")
        return DriveFile(
            id = RestClient.text(node, "id"),
            name = RestClient.optionalText(node, "title"),
            mimeType = RestClient.text(node, "mimeType"),
            sharedDriveId = drive,
            ownedByMe = drive == null && owner != null && owner.lowercase() == account(),
            trashed = RestClient.flag(node, "trashed"),
            size = driveScalar(node, "fileSize"),
            modifiedTime = RestClient.optionalText(node, "modifiedTime"),
            webViewLink = RestClient.optionalText(node, "viewUrl"),
            shortcutTarget = node.get("shortcutDetails")?.takeUnless { it.isNull }?.let { RestClient.text(it, "targetId") },
        )
    }

    private companion object {
        /** Drive's alias of the root folder of My Drive. */
        const val ROOT = "root"
    }
}
