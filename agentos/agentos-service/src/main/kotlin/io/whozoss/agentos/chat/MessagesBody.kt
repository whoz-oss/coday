package io.whozoss.agentos.chat

import okhttp3.Interceptor
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.springframework.ai.model.tool.ToolCallingChatOptions
import org.springframework.ai.model.tool.ToolCallingManager
import org.springframework.ai.tool.definition.ToolDefinition
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Corrects the Messages API requests of one chat model, which serves one run:
 * - a blank text is left out: Claude can write one between two blocks, but the API refuses to have it back;
 * - the tools get their whole schema back: Spring AI only sends its properties and required fields. The schemas come
 *   from the manager that gives Spring AI the tools of a request;
 * - Requesty ([requesty]) is asked to add no cache marker to the ones the request carries.
 */
internal class MessagesBody(
    private val requesty: Boolean,
    private val delegate: ToolCallingManager = ToolCallingManager.builder().build(),
) : ToolCallingManager by delegate,
    Interceptor {
    private val mapper = JsonMapper()

    @Volatile
    private var schemas: Map<String, String> = emptyMap()

    override fun resolveToolDefinitions(chatOptions: ToolCallingChatOptions): List<ToolDefinition> =
        delegate.resolveToolDefinitions(chatOptions).also { tools -> schemas = tools.associate { it.name() to it.inputSchema() } }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val sent = checkNotNull(request.body) { "A Messages request has a body" }
        val body = mapper.readTree(Buffer().also { sent.writeTo(it) }.readByteArray()) as ObjectNode
        (body.path("messages") as ArrayNode).removeIf(::leftBlank)
        body.path("tools").forEach(::restoreSchema)
        if (requesty) body.putObject("requesty").put("auto_cache", false)
        return chain.proceed(
            request.newBuilder().method(request.method, mapper.writeValueAsBytes(body).toRequestBody(sent.contentType())).build(),
        )
    }

    /** Whether nothing is left of [message] without its blank texts, which it loses. */
    private fun leftBlank(message: JsonNode): Boolean {
        val content = message.path("content")
        if (content.isString) return content.asString().isBlank()
        (content as ArrayNode).removeIf { it.path("type").asString() == "text" && it.path("text").asString().isBlank() }
        return content.isEmpty
    }

    private fun restoreSchema(tool: JsonNode) {
        val schema = schemas[tool.path("name").asString()]?.let(mapper::readTree) ?: return
        val sent = tool.path("input_schema") as ObjectNode
        schema.properties().filterNot { (key) -> sent.has(key) || key in REFUSED_AT_ROOT }.forEach { (key, value) -> sent.set(key, value) }
    }

    private companion object {
        /** The API refuses a tool whose schema has one of them at its root. */
        val REFUSED_AT_ROOT = setOf("anyOf", "oneOf", "allOf")
    }
}
