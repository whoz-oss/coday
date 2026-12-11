package io.whozoss.agentos.plugins.google.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.plugins.google.GoogleRequest
import io.whozoss.agentos.plugins.google.GoogleResponse
import io.whozoss.agentos.plugins.google.Refusal
import io.whozoss.agentos.plugins.google.requireGoverned

/**
 * Sends one JSON-RPC message, as a POST, to the MCP endpoint it was built for (see `GoogleMcpHttpTransport`), and
 * answers what came back: the status, the content type and at most [maxBytes] of body. [long] asks for the timeout of
 * a file content rather than the one of a metadata call.
 */
fun interface McpTransport {
    fun post(body: String, token: String, maxBytes: Long, long: Boolean): GoogleResponse
}

/**
 * The MCP tools each Google service may call: a closed list, written here and nowhere else. The MCP servers of Google
 * expose many more (send, forward, share, trash, update...); none of them can be reached, whatever an agent asks,
 * because [McpClient] refuses any tool outside the list it was built with, before anything is sent.
 */
internal object McpTools {
    val DRIVE = setOf("search_files", "get_file_metadata", "download_file_content")
    val CALENDAR = setOf("list_events", "get_event")
    /** `list_events` reads the owner of the primary calendar for the connected account check. */
    val CALENDAR_WRITE = setOf("create_event", "list_events")
    val GMAIL = setOf("search_threads", "get_thread", "get_message", "list_drafts", "get_draft")
    val GMAIL_DRAFTS = setOf("create_draft")
    /** Tools that write, send or share. Never in a list above; checked again on every call as a second barrier. */
    val FORBIDDEN = setOf(
        "send_message", "forward", "reply", "update_draft", "create_filter", "create_label", "update_label",
        "label_message", "label_thread", "unlabel_message", "unlabel_thread", "update_message_labels",
        "trash_message", "trash_thread", "untrash_message", "untrash_thread", "mark_message_spam", "mark_thread_spam",
        "unmark_message_spam", "unmark_thread_spam", "apply_sensitive_message_label", "apply_sensitive_thread_label",
        "share_file", "trash_file", "update_file", "copy_file", "create_file", "upload_file_revision", "request_access",
        "add_comment_reply", "resolve_comment_thread", "get_file_permissions",
        "update_event", "delete_event", "respond_to_event", "update_doc",
    )
}

/**
 * A JSON-RPC client of one Google MCP server, for one service: `tools/call` only, stateless (Google's servers need no
 * `initialize` nor session), without elicitation (the `/mcp/v1self` endpoints).
 *
 * Every outcome becomes a stable code, never the text of Google:
 * - a status other than 200: `UPSTREAM_ERROR (HTTP n)`;
 * - a JSON-RPC error: `UPSTREAM_ERROR (MCP code)`;
 * - a tool error (`isError`): `NOT_FOUND` when Google says the object does not exist, `UPSTREAM_ERROR` otherwise;
 * - an approval Google asks for (`input_required`, `MissingRequiredClientCapability`): `APPROVAL_REQUIRED`;
 * - an answer that is neither JSON nor an event stream, for another request, or without an object: `UPSTREAM_ERROR`.
 */
internal class McpClient(private val transport: McpTransport, private val token: String, private val tools: Set<String>) {
    private val mapper = jacksonObjectMapper()
    private var lastId = 0

    /**
     * The object a tool answered: its `structuredContent`, or the JSON of its first text content. A refusal of Google
     * names the tool that was refused (`get_user_profile: HTTP 403, insufficient_scope`): one tool call can make
     * several, and the name of a tool carries no data.
     */
    fun call(tool: String, arguments: ObjectNode, maxBytes: Long = GoogleRequest.METADATA_MAX_BYTES): JsonNode {
        requireGoverned(tool in tools && tool !in McpTools.FORBIDDEN, "UNSUPPORTED")
        return try {
            send(tool, arguments, maxBytes)
        } catch (e: Refusal) {
            if (e.code != "UPSTREAM_ERROR" && e.code != "NOT_FOUND") throw e
            throw Refusal(e.code, e.field, tool + (e.reason?.let { ": $it" } ?: ""))
        }
    }

    private fun send(tool: String, arguments: ObjectNode, maxBytes: Long): JsonNode {
        val id = ++lastId
        val message = mapper.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", "tools/call")
        val params = message.putObject("params").put("name", tool)
        params.set<JsonNode>("arguments", arguments)
        val body = message.toString()
        requireGoverned(body.toByteArray(Charsets.UTF_8).size <= GoogleRequest.MAX_REQUEST_BODY_BYTES, "LIMIT_EXCEEDED")
        val response = transport.post(body, token, maxBytes, maxBytes > GoogleRequest.METADATA_MAX_BYTES)
        // MCP answers a missing client capability (elicitation, for an approval) with HTTP 400 and code -32021.
        if (response.status == 400 && response.refusalDetail?.contains("MCP $MISSING_CAPABILITY_CODE") == true) {
            throw Refusal("APPROVAL_REQUIRED", reason = APPROVAL)
        }
        if (response.status != 200) throw Refusal("UPSTREAM_ERROR", reason = "HTTP ${response.status}" + (response.refusalDetail?.let { ", $it" } ?: ""))
        val answer = answer(response, id)
        answer.get("error")?.takeUnless { it.isNull }?.let { throw refusal(it) }
        val result = answer.get("result")?.takeIf { it.isObject } ?: throw Refusal("UPSTREAM_ERROR")
        if (result.path("resultType").asText("") == "input_required") throw Refusal("APPROVAL_REQUIRED", reason = APPROVAL)
        if (result.path("isError").asBoolean(false)) throw toolError(result)
        return payload(result)
    }

    /** The JSON-RPC answer to request [id], from a JSON body or from the events of a stream. */
    private fun answer(response: GoogleResponse, id: Int): JsonNode {
        val candidates = when (response.contentType.substringBefore(';').trim().lowercase()) {
            "application/json" -> listOf(mapper.readTree(response.text))
            "text/event-stream" -> events(response.text).map { mapper.readTree(it) }
            else -> throw Refusal("UPSTREAM_ERROR")
        }
        return candidates.firstOrNull { node ->
            node.isObject && node.path("id").isIntegralNumber && node.path("id").asInt() == id && (node.has("result") || node.has("error"))
        } ?: throw Refusal("UPSTREAM_ERROR")
    }

    /** The data of each event of a `text/event-stream` body, multi-line data joined as the specification says. */
    private fun events(stream: String): List<String> {
        val events = mutableListOf<String>()
        val data = mutableListOf<String>()
        (stream.replace("\r\n", "\n").replace('\r', '\n') + "\n\n").split("\n").forEach { line ->
            when {
                line.isEmpty() -> {
                    if (data.isNotEmpty()) events.add(data.joinToString("\n"))
                    data.clear()
                }
                line.startsWith("data:") -> data.add(line.removePrefix("data:").removePrefix(" "))
            }
        }
        return events
    }

    private fun refusal(error: JsonNode): Refusal {
        val code = error.path("code").takeIf { it.isIntegralNumber }?.asInt()
        if (code == MISSING_CAPABILITY_CODE || error.toString().contains(MISSING_CAPABILITY)) return Refusal("APPROVAL_REQUIRED", reason = APPROVAL)
        return Refusal("UPSTREAM_ERROR", reason = "MCP" + (code?.let { " $it" } ?: ""))
    }

    private fun toolError(result: JsonNode): Refusal {
        val text = result.toString()
        return when {
            text.contains(MISSING_CAPABILITY) -> Refusal("APPROVAL_REQUIRED", reason = APPROVAL)
            NOT_FOUND.containsMatchIn(text) -> Refusal("NOT_FOUND", reason = "MCP")
            else -> Refusal("UPSTREAM_ERROR", reason = "MCP tool error")
        }
    }

    private fun payload(result: JsonNode): JsonNode {
        result.get("structuredContent")?.takeIf { it.isObject }?.let { return it }
        val text = result.path("content").firstOrNull { it.path("type").asText("") == "text" }?.get("text")?.takeIf { it.isTextual }?.textValue()
            ?: throw Refusal("UPSTREAM_ERROR")
        return mapper.readTree(text).also { requireGoverned(it.isObject, "UPSTREAM_ERROR") }
    }

    companion object {
        private const val MISSING_CAPABILITY = "MissingRequiredClientCapability"
        /** The MCP error code of a request needing a client capability the client did not declare. */
        private const val MISSING_CAPABILITY_CODE = -32021
        private val NOT_FOUND = Regex("NOT_FOUND|not found", RegexOption.IGNORE_CASE)
        const val APPROVAL = "Google asks a person to approve this call, which this integration cannot do; " +
            "an administrator can allow it in the Google Admin console (Agents > User review for external agents)"

        /** The largest answer carrying [maxBytes] of file content: base64 (4/3) and room for the JSON around it. */
        fun contentLimit(maxBytes: Long): Long = maxBytes / 3 * 4 + 8 + 65536
    }
}
