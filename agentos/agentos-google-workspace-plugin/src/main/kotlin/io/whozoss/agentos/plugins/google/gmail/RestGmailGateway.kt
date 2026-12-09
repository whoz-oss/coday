package io.whozoss.agentos.plugins.google.gmail

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.plugins.google.GoogleMethod
import io.whozoss.agentos.plugins.google.GoogleRequest
import io.whozoss.agentos.plugins.google.GoogleWriter
import io.whozoss.agentos.plugins.google.Page
import io.whozoss.agentos.plugins.google.RestClient
import io.whozoss.agentos.plugins.google.requireGoverned
import java.nio.ByteBuffer
import java.util.Base64

/**
 * [GmailGateway] over the Gmail REST API v1 (`users/me` only). A body is text only when the message is a single
 * inline `text/plain` part without attachment; anything else is [GmailBody.Unreadable].
 */
internal class RestGmailGateway(private val rest: RestClient) : GmailGateway {
    private val mapper = jacksonObjectMapper()

    override fun search(query: String?, label: String?, cursor: String?): Page<String> {
        val parameters = mapOf("maxResults" to "100", "fields" to "nextPageToken,messages(id)") +
            (label?.let { mapOf("labelIds" to it) } ?: emptyMap()) +
            (query?.let { mapOf("q" to it) } ?: emptyMap()) +
            (cursor?.let { mapOf("pageToken" to it) } ?: emptyMap())
        val page = rest.get("/gmail/v1/users/me/messages", parameters)
        return Page(RestClient.objects(page, "messages").map { RestClient.text(it, "id") }, RestClient.cursor(page))
    }

    override fun message(id: String, withBody: Boolean): GmailMessage {
        val node = rest.get("/gmail/v1/users/me/messages/$id", mapOf(
            "format" to if (withBody) "full" else "metadata",
            "fields" to if (withBody) "id,labelIds,payload" else "id,labelIds,payload(headers)",
        ))
        val labels = node.get("labelIds")
        requireGoverned(labels != null && labels.isArray && labels.all { it.isTextual }, "UPSTREAM_ERROR")
        val payload = node.get("payload")
        requireGoverned(payload != null && payload.isObject, "UPSTREAM_ERROR")
        val headers = linkedMapOf<String, String>()
        RestClient.objects(payload!!, "headers").forEach { header ->
            val name = RestClient.text(header, "name").lowercase()
            if (name in GMAIL_HEADERS) headers[name] = RestClient.text(header, "value")
        }
        val body = if (!withBody) {
            null
        } else if (RestClient.text(payload, "mimeType") == "text/plain" && !payload.has("parts") && !payload.path("body").has("attachmentId")) {
            GmailBody.Text(decode(RestClient.text(payload.path("body"), "data")))
        } else {
            GmailBody.Unreadable
        }
        return GmailMessage(RestClient.text(node, "id"), labels!!.map { it.textValue() }, headers, body)
    }

    override fun createDraft(to: List<String>, cc: List<String>, subject: String, body: String): String {
        val raw = Base64.getUrlEncoder().withoutPadding().encodeToString(GoogleWriter.mimeMessage(to, cc, subject, body))
        val payload = mapper.createObjectNode().apply { putObject("message").put("raw", raw) }.toString()
        requireGoverned(payload.length <= GoogleRequest.MAX_REQUEST_BODY_BYTES, "LIMIT_EXCEEDED")
        val created = rest.send(GoogleRequest("/gmail/v1/users/me/drafts", mapOf("fields" to "id"), method = GoogleMethod.POST, jsonBody = payload))
        return RestClient.text(created, "id")
    }

    /** The Gmail profile, which the compose scope can read. */
    override fun accountAddress(): String =
        RestClient.text(rest.get("/gmail/v1/users/me/profile", mapOf("fields" to "emailAddress")), "emailAddress")

    /** Strict UTF-8: a body that is not valid UTF-8 fails the read rather than being repaired. */
    private fun decode(encoded: String): String =
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Base64.getUrlDecoder().decode(encoded))).toString()
}
