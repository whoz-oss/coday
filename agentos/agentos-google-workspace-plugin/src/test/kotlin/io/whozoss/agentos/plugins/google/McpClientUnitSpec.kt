package io.whozoss.agentos.plugins.google

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.plugins.google.mcp.McpClient
import io.whozoss.agentos.plugins.google.mcp.McpTools
import io.whozoss.agentos.plugins.google.mcp.McpTransport

/** The JSON-RPC client of the MCP servers of Google: what it sends, and every outcome as a stable code. */
class McpClientUnitSpec : StringSpec({
    val mapper = jacksonObjectMapper()
    val args = JsonNodeFactory.instance.objectNode().put("fileId", "f1")
    val sent = mutableListOf<String>()
    fun client(tools: Set<String> = McpTools.DRIVE, answer: (Int) -> GoogleResponse) =
        McpClient(McpTransport { body, _, _, _ -> sent.add(body); answer(mapper.readTree(body).path("id").asInt()) }, "synthetic-token", tools)
    fun json(body: String) = GoogleResponse(200, "application/json", body)
    fun ok(id: Int, content: String = """{"id":"f1"}""") = json("""{"jsonrpc":"2.0","id":$id,"result":{"structuredContent":$content}}""")
    beforeTest { sent.clear() }

    "a call is one tools/call with the arguments the plugin built" {
        client { ok(it) }.call("get_file_metadata", args).get("id").textValue() shouldBe "f1"
        val message = mapper.readTree(sent.single())
        message.get("jsonrpc").textValue() shouldBe "2.0"
        message.get("method").textValue() shouldBe "tools/call"
        message.get("params").get("name").textValue() shouldBe "get_file_metadata"
        message.get("params").get("arguments") shouldBe args
    }
    "no tool that writes, sends, shares or trashes can be called, whatever the list given" {
        McpTools.FORBIDDEN.forEach { tool ->
            shouldThrow<Refusal> { client(tools = McpTools.FORBIDDEN) { ok(it) }.call(tool, args) }.code shouldBe "UNSUPPORTED"
        }
        listOf("send_message", "share_file", "create_event", "get_message").forEach { tool ->
            shouldThrow<Refusal> { client { ok(it) }.call(tool, args) }.code shouldBe "UNSUPPORTED"
        }
        sent shouldBe emptyList()
    }
    "the closed lists hold no forbidden tool" {
        listOf(McpTools.DRIVE, McpTools.CALENDAR, McpTools.CALENDAR_WRITE, McpTools.GMAIL, McpTools.GMAIL_DRAFTS)
            .forEach { (it intersect McpTools.FORBIDDEN) shouldBe emptySet() }
    }
    "an answer as an event stream is read, other events and other requests ignored" {
        val stream = { id: Int ->
            GoogleResponse(200, "text/event-stream; charset=utf-8", "event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\n\n" +
                "data: {\"jsonrpc\":\"2.0\",\"id\":${id + 100},\"result\":{\"structuredContent\":{\"id\":\"other\"}}}\n\n" +
                "data: {\"jsonrpc\":\"2.0\",\"id\":$id,\n" + "data: \"result\":{\"structuredContent\":{\"id\":\"f1\"}}}\n\n")
        }
        client(answer = stream).call("get_file_metadata", args).get("id").textValue() shouldBe "f1"
    }
    "a result given as text content is parsed, and must be an object" {
        client { json("""{"jsonrpc":"2.0","id":$it,"result":{"content":[{"type":"text","text":"{\"id\":\"f1\"}"}]}}""") }
            .call("get_file_metadata", args).get("id").textValue() shouldBe "f1"
        shouldThrow<Refusal> {
            client { json("""{"jsonrpc":"2.0","id":$it,"result":{"content":[{"type":"text","text":"[1]"}]}}""") }.call("get_file_metadata", args)
        }.code shouldBe "UPSTREAM_ERROR"
    }
    "every failure is a stable code, never the text of Google" {
        val cases = listOf(
            { _: Int -> GoogleResponse(403, "", ByteArray(0)) } to ("UPSTREAM_ERROR" to "get_file_metadata: HTTP 403"),
            { id: Int -> json("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32602,"message":"SECRET detail"}}""") } to ("UPSTREAM_ERROR" to "get_file_metadata: MCP -32602"),
            { id: Int -> json("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32600,"message":"MissingRequiredClientCapability: SECRET"}}""") } to
                ("APPROVAL_REQUIRED" to McpClient.APPROVAL),
            { id: Int -> json("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32021,"message":"SECRET"}}""") } to
                ("APPROVAL_REQUIRED" to McpClient.APPROVAL),
            { _: Int -> GoogleResponse(400, "", ByteArray(0), "MCP -32021") } to ("APPROVAL_REQUIRED" to McpClient.APPROVAL),
            { _: Int -> GoogleResponse(400, "", ByteArray(0), "MCP -32602") } to ("UPSTREAM_ERROR" to "get_file_metadata: HTTP 400, MCP -32602"),
            { id: Int -> json("""{"jsonrpc":"2.0","id":$id,"result":{"resultType":"input_required","requestState":"SECRET"}}""") } to
                ("APPROVAL_REQUIRED" to McpClient.APPROVAL),
            { id: Int -> json("""{"jsonrpc":"2.0","id":$id,"result":{"isError":true,"content":[{"type":"text","text":"File not found: SECRET"}]}}""") } to
                ("NOT_FOUND" to "get_file_metadata: MCP"),
            { id: Int -> json("""{"jsonrpc":"2.0","id":$id,"result":{"isError":true,"content":[{"type":"text","text":"quota SECRET"}]}}""") } to
                ("UPSTREAM_ERROR" to "get_file_metadata: MCP tool error"),
            { id: Int -> json("""{"jsonrpc":"2.0","id":${id + 1},"result":{"structuredContent":{}}}""") } to ("UPSTREAM_ERROR" to "get_file_metadata"),
            { _: Int -> GoogleResponse(200, "text/html", "<html>SECRET</html>") } to ("UPSTREAM_ERROR" to "get_file_metadata"),
            { id: Int -> json("""{"jsonrpc":"2.0","id":$id}""") } to ("UPSTREAM_ERROR" to "get_file_metadata"),
        )
        cases.forEach { (answer, expected) ->
            val refusal = shouldThrow<Refusal> { client(answer = answer).call("get_file_metadata", args) }
            refusal.code shouldBe expected.first
            refusal.reason shouldBe expected.second
            (refusal.reason ?: "") shouldNotContain "SECRET"
        }
    }
    "a refused token says which codes and scopes Google gave" {
        val refusal = shouldThrow<Refusal> {
            client { GoogleResponse(403, "", ByteArray(0), "insufficient_scope, needs https://www.googleapis.com/auth/calendar.events") }
                .call("get_file_metadata", args)
        }
        refusal.code shouldBe "UPSTREAM_ERROR"
        refusal.reason shouldBe "get_file_metadata: HTTP 403, insufficient_scope, needs https://www.googleapis.com/auth/calendar.events"
    }
    "a message larger than a request may be is never sent" {
        val big = JsonNodeFactory.instance.objectNode().put("fileId", "x".repeat(GoogleRequest.MAX_REQUEST_BODY_BYTES))
        shouldThrow<Refusal> { client { ok(it) }.call("get_file_metadata", big) }.code shouldBe "LIMIT_EXCEEDED"
        sent shouldBe emptyList()
    }
    "the limit of a content answer leaves room for base64" {
        (McpClient.contentLimit(3_000_000) >= 4_000_000) shouldBe true
    }
})
