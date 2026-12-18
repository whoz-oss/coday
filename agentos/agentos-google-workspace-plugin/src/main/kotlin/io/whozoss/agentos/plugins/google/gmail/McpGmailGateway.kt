package io.whozoss.agentos.plugins.google.gmail

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import io.whozoss.agentos.plugins.google.Page
import io.whozoss.agentos.plugins.google.Refusal
import io.whozoss.agentos.plugins.google.RestClient
import io.whozoss.agentos.plugins.google.mcp.McpClient

/**
 * [GmailGateway] over the Gmail MCP server (`search_threads`, `get_thread`, `get_message`, `list_drafts`, `get_draft`,
 * `create_draft`). The address
 * of the connected account comes from [account]: the Gmail REST profile, which `gmail.compose` reads, as the MCP
 * servers give it only through the People server and its extra scopes.
 *
 * A search lists threads; each thread gives up to 5 of its messages, so a longer thread is read with `get_thread` for
 * the IDs of the others. There is no label filter at Google's side: the policy checks the labels of every candidate.
 * The body is the text Google gives (`PLAIN_TEXT`: the plain-text part, or the HTML converted to text); attachments
 * are never read nor returned.
 */
internal class McpGmailGateway(private val gmail: McpClient, private val account: () -> String) : GmailGateway {
    private val nodes = JsonNodeFactory.instance

    override fun search(query: String?, label: String?, cursor: String?): Page<String> {
        val args = nodes.objectNode().put("pageSize", 50).put("view", "THREAD_VIEW_MINIMAL")
        query?.let { args.put("query", it) }
        cursor?.let { args.put("pageToken", it) }
        val page = gmail.call("search_threads", args)
        val ids = RestClient.objects(page, "threads").flatMap { thread ->
            val listed = RestClient.objects(thread, "messages").map { RestClient.text(it, "id") }
            val count = thread.get("messageCount")?.takeIf { it.isIntegralNumber }?.asInt() ?: listed.size
            if (count <= listed.size) {
                listed
            } else {
                val whole = gmail.call("get_thread", nodes.objectNode().put("threadId", RestClient.text(thread, "id")).put("messageFormat", "METADATA_ONLY"))
                RestClient.objects(whole, "messages").map { RestClient.text(it, "id") }
            }
        }
        return Page(ids, RestClient.cursor(page))
    }

    override fun message(id: String, withBody: Boolean): GmailMessage =
        parse(gmail.call("get_message", nodes.objectNode().put("messageId", id).put("messageFormat", if (withBody) "PLAIN_TEXT" else "MINIMAL")), withBody)

    override fun drafts(query: String?, cursor: String?): Page<String> {
        val args = nodes.objectNode().put("pageSize", 50).put("view", "DRAFT_VIEW_METADATA_ONLY")
        query?.let { args.put("query", it) }
        cursor?.let { args.put("pageToken", it) }
        val page = gmail.call("list_drafts", args)
        return Page(RestClient.objects(page, "drafts").map { RestClient.text(it, "id") }, RestClient.cursor(page))
    }

    /** `get_draft` answers the fields of `get_message`, its `id` being the draft ID. */
    override fun draft(id: String, withBody: Boolean): GmailMessage =
        parse(gmail.call("get_draft", nodes.objectNode().put("draftId", id).put("messageFormat", if (withBody) "PLAIN_TEXT" else "MINIMAL")), withBody)

    private fun parse(node: JsonNode, withBody: Boolean): GmailMessage {
        val headers = linkedMapOf<String, String>()
        RestClient.optionalText(node, "subject")?.takeIf { it.isNotBlank() }?.let { headers["subject"] = it }
        RestClient.optionalText(node, "sender")?.takeIf { it.isNotBlank() }?.let { headers["from"] = it }
        RestClient.texts(node, "toRecipients").takeIf { it.isNotEmpty() }?.let { headers["to"] = it.joinToString(", ") }
        RestClient.optionalText(node, "date")?.takeIf { it.isNotBlank() }?.let { headers["date"] = it }
        val body = if (!withBody) null else RestClient.optionalText(node, "plaintextBody")?.let { GmailBody.Text(it) } ?: GmailBody.Unreadable
        return GmailMessage(RestClient.text(node, "id"), RestClient.texts(node, "labelIds"), headers, body)
    }

    override fun createDraft(to: List<String>, cc: List<String>, subject: String, body: String): String {
        val args = nodes.objectNode().put("subject", subject).put("body", body)
        args.putArray("to").apply { to.forEach { add(it) } }
        if (cc.isNotEmpty()) args.putArray("cc").apply { cc.forEach { add(it) } }
        val created = gmail.call("create_draft", args)
        // The draft may exist even when its answer is unexpected: say so, rather than a bare error.
        return created.get("id")?.takeIf { it.isString && it.stringValue().isNotBlank() }?.stringValue()
            ?: created.path("draft").get("id")?.takeIf { it.isString && it.stringValue().isNotBlank() }?.stringValue()
            ?: throw Refusal("UPSTREAM_ERROR", reason = "create_draft: unexpected answer, check the drafts in Gmail")
    }

    override fun accountAddress(): String = account()
}
