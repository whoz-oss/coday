package io.whozoss.agentos.plugins.google.gmail

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.plugins.google.GoogleOperation
import io.whozoss.agentos.plugins.google.GooglePolicy
import io.whozoss.agentos.plugins.google.ListBudget
import io.whozoss.agentos.plugins.google.Page
import io.whozoss.agentos.plugins.google.Paging
import io.whozoss.agentos.plugins.google.Refusal
import io.whozoss.agentos.plugins.google.requireGoverned

/**
 * The read policy of Gmail. The required labels, when listed, narrow the mailbox: a message is readable only if it
 * carries all of them, checked on the live message at every access. None listed: every message of the connected
 * mailbox is readable. Labels are user-mutable, so they are a filter and not a confidentiality boundary.
 *
 * Drafts follow the same policy: a draft is readable only if its message carries every required label.
 *
 * A list keeps the messages (or drafts) whose live labels pass; a lookup that fails otherwise fails the whole list.
 * A read fetches the message twice and refuses it if it changed in between.
 */
internal class GmailReader(private val policy: GooglePolicy, private val gmail: GmailGateway) {
    private val mapper = jacksonObjectMapper()

    /** A message or a draft, fetched by [fetch] under [id], readable only with every required label. */
    private fun governed(id: String, fetch: (String) -> GmailMessage): GmailMessage {
        GooglePolicy.id(id)
        val message = fetch(id)
        requireGoverned(message.id == id, "UPSTREAM_ERROR")
        requireGoverned(message.labels.containsAll(policy.labels))
        return message
    }

    /** Label IDs are selection facts only: never returned. */
    private fun metadata(message: GmailMessage): ObjectNode = mapper.createObjectNode().put("id", message.id).also { node ->
        node.set<JsonNode>("headers", mapper.createObjectNode().apply { message.headers.forEach { (name, value) -> put(name, value) } })
    }

    /** Every page of [page], then the metadata of each candidate that passes the policy, under [key]. */
    private fun list(key: String, page: (String?) -> Page<String>, fetch: (String) -> GmailMessage): JsonNode {
        val candidates = Paging.collect(ListBudget(policy.maxPages, policy.maxItems), fetch = page)
        val selected = candidates.distinct().mapNotNull { id ->
            try {
                metadata(governed(id, fetch))
            } catch (e: Refusal) {
                if (e.code == "POLICY_DENIED") null else throw e
            }
        }
        return mapper.createObjectNode().set<JsonNode>(key, mapper.valueToTree(selected))
    }

    private fun read(id: String, fetch: (String) -> GmailMessage): JsonNode {
        val before = governed(id, fetch)
        val text = (before.body as? GmailBody.Text)?.text
            ?: throw Refusal("UNSUPPORTED", reason = "this message has no plain-text body this integration may read")
        requireGoverned(text.length <= policy.maxOutputChars / 2, "LIMIT_EXCEEDED")
        val after = governed(id, fetch)
        requireGoverned(before == after, "UPSTREAM_ERROR")
        return metadata(before).put("text", text)
    }

    fun execute(operation: GoogleOperation, args: JsonNode): JsonNode = when (operation) {
        GoogleOperation.GMAIL_SEARCH -> {
            val query = args.get("query")?.textValue()
            list("messages", { cursor -> gmail.search(query, policy.labels.firstOrNull(), cursor) }) { gmail.message(it, false) }
        }
        GoogleOperation.GMAIL_METADATA -> metadata(governed(args.get("messageId").textValue()) { gmail.message(it, false) })
        GoogleOperation.GMAIL_READ -> read(args.get("messageId").textValue()) { gmail.message(it, true) }
        GoogleOperation.GMAIL_DRAFT_LIST -> {
            val query = args.get("query")?.textValue()
            list("drafts", { cursor -> gmail.drafts(query, cursor) }) { gmail.draft(it, false) }
        }
        GoogleOperation.GMAIL_DRAFT_READ -> read(args.get("draftId").textValue()) { gmail.draft(it, true) }
        else -> throw Refusal("UNSUPPORTED")
    }
}
