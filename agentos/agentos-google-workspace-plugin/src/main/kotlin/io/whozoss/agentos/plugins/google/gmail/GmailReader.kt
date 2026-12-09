package io.whozoss.agentos.plugins.google.gmail

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.plugins.google.GoogleOperation
import io.whozoss.agentos.plugins.google.GooglePolicy
import io.whozoss.agentos.plugins.google.ListBudget
import io.whozoss.agentos.plugins.google.Paging
import io.whozoss.agentos.plugins.google.Refusal
import io.whozoss.agentos.plugins.google.requireGoverned

/**
 * The read policy of Gmail. The required labels, when listed, narrow the mailbox: a message is readable only if it
 * carries all of them, checked on the live message at every access. None listed: every message of the connected
 * mailbox is readable. Labels are user-mutable, so they are a filter and not a confidentiality boundary.
 *
 * A search keeps the messages whose live labels pass; a lookup that fails otherwise fails the whole search. A read
 * fetches the message twice and refuses it if it changed in between.
 */
internal class GmailReader(private val policy: GooglePolicy, private val gmail: GmailGateway) {
    private val mapper = jacksonObjectMapper()

    private fun message(id: String, withBody: Boolean): GmailMessage {
        GooglePolicy.id(id)
        val message = gmail.message(id, withBody)
        requireGoverned(message.id == id, "UPSTREAM_ERROR")
        requireGoverned(message.labels.containsAll(policy.labels))
        return message
    }

    /** Label IDs are selection facts only: never returned. */
    private fun metadata(message: GmailMessage): ObjectNode = mapper.createObjectNode().put("id", message.id).also { node ->
        node.set<JsonNode>("headers", mapper.createObjectNode().apply { message.headers.forEach { (name, value) -> put(name, value) } })
    }

    fun execute(operation: GoogleOperation, args: JsonNode): JsonNode = when (operation) {
        GoogleOperation.GMAIL_SEARCH -> {
            val query = args.get("query")?.textValue()
            val candidates = Paging.collect<String>(ListBudget(policy.maxPages, policy.maxItems)) { cursor ->
                gmail.search(query, policy.labels.firstOrNull(), cursor)
            }
            val selected = candidates.distinct().mapNotNull { id ->
                try {
                    metadata(message(id, false))
                } catch (e: Refusal) {
                    if (e.code == "POLICY_DENIED") null else throw e
                }
            }
            mapper.createObjectNode().set<JsonNode>("messages", mapper.valueToTree(selected))
        }
        GoogleOperation.GMAIL_METADATA -> metadata(message(args.get("messageId").textValue(), false))
        GoogleOperation.GMAIL_READ -> {
            val id = args.get("messageId").textValue()
            val before = message(id, true)
            val text = (before.body as? GmailBody.Text)?.text
                ?: throw Refusal("UNSUPPORTED", reason = "this message has no plain-text body this integration may read")
            requireGoverned(text.length <= policy.maxOutputChars / 2, "LIMIT_EXCEEDED")
            val after = message(id, true)
            requireGoverned(before == after, "UPSTREAM_ERROR")
            metadata(before).put("text", text)
        }
        else -> throw Refusal("UNSUPPORTED")
    }
}
