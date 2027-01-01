package io.whozoss.agentos.plugins.http.web

import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.whozoss.agentos.plugins.http.HttpApiErrors
import io.whozoss.agentos.plugins.http.testing.CapturedLogs
import io.whozoss.agentos.plugins.http.testing.ExecutionFixture
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import okhttp3.mockwebserver.MockResponse
import java.net.InetAddress
import java.net.UnknownHostException

class WebFetchToolUnitSpec : StringSpec({
    isolationMode = IsolationMode.InstancePerLeaf

    val site = loopbackServer()
    val opened = mutableListOf<AutoCloseable>()
    afterSpec {
        site.shutdown()
        opened.forEach { it.close() }
    }
    val context = ExecutionFixture.context()
    val private = InetAddress.getByName("10.0.0.5")

    fun tool(config: WebFetchConfig = WebFetchConfig(), dns: StubDns? = null): WebFetchTool {
        val stub = dns ?: StubDns { host, _ ->
            if (host == "public.test") listOf(site.address()) else throw UnknownHostException("unknown test host")
        }
        val harness = WebFetchHarness(stub, config).also(opened::add)
        return WebFetchTool(configName = "FETCH", fetcher = harness.fetcher, maxRedirects = config.maxRedirects)
    }

    fun url(path: String = "/") = "http://public.test:${site.port}$path"

    suspend fun WebFetchTool.call(json: String): ToolExecutionResult = executeWithJson(json, context)

    // --- contract of the tool it replaces ---

    "is named FETCH__fetch and declares url, max_length, start_index and raw" {
        val tool = tool()
        tool.name shouldBe "FETCH__fetch"
        tool.inputSchema shouldContain "\"url\""
        tool.inputSchema shouldContain "\"max_length\""
        tool.inputSchema shouldContain "\"start_index\""
        tool.inputSchema shouldContain "\"raw\""
        tool.inputSchema shouldContain "\"required\": [\"url\"]"
    }

    "returns an HTML page as markdown" {
        site.enqueue(page("<html><body><h1>Title</h1><p>Hello <b>bold</b> <a href=\"https://x.test/a\">link</a></p>" +
            "<script>alert(1)</script><style>p{}</style></body></html>"))
        val result = tool().call("""{"url": "${url()}"}""")
        result.success shouldBe true
        result.output shouldStartWith "Contents of http://public.test:${site.port}/:"
        result.output shouldContain "Title"
        result.output shouldContain "**bold**"
        result.output shouldContain "[link](https://x.test/a)"
        result.output shouldNotContain "alert(1)"
        result.output shouldNotContain "<h1>"
        result.metadata["status"] shouldBe 200
    }

    "returns the body as is with raw" {
        site.enqueue(page("<html><body><h1>Title</h1></body></html>"))
        val result = tool().call("""{"url": "${url()}", "raw": true}""")
        result.output shouldContain "<h1>Title</h1>"
    }

    "returns a non HTML body as text and says it was not simplified" {
        site.enqueue(page("""{"a": 1}""", "application/json"))
        val result = tool().call("""{"url": "${url()}"}""")
        result.output shouldContain "application/json cannot be simplified to markdown"
        result.output shouldContain """{"a": 1}"""
    }

    "cuts at max_length and names the start_index to read on from, then pages" {
        val text = (0 until 30).joinToString("") { (it % 10).toString() }
        site.enqueue(page(text, "text/plain"))
        site.enqueue(page(text, "text/plain"))
        site.enqueue(page(text, "text/plain"))
        val tool = tool()
        val first = tool.call("""{"url": "${url()}", "max_length": 10}""")
        first.output shouldContain "0123456789\n\n<error>Content truncated. Call the fetch tool with a start_index of 10"
        val second = tool.call("""{"url": "${url()}", "max_length": 10, "start_index": 10}""")
        second.output shouldContain "0123456789\n\n<error>Content truncated. Call the fetch tool with a start_index of 20"
        val last = tool.call("""{"url": "${url()}", "max_length": 10, "start_index": 20}""")
        last.output shouldNotContain "Content truncated"
        last.output shouldContain "0123456789"
    }

    "says there is no more content past the end" {
        site.enqueue(page("short", "text/plain"))
        val result = tool().call("""{"url": "${url()}", "start_index": 500}""")
        result.output shouldContain "No more content available"
        result.success shouldBe true
    }

    "says so when the server sent more than the integration reads" {
        site.enqueue(page("y".repeat(5000), "text/plain"))
        val result = tool(WebFetchConfig(maxResponseBytes = 1024)).call("""{"url": "${url()}", "max_length": 5000}""")
        result.output shouldContain "larger than the size the integration reads"
        result.metadata["truncated"] shouldBe true
        result.metadata["bytes"] shouldBe 1024
    }

    // --- arguments ---

    listOf(
        """{}""",
        """{"url": ""}""",
        """{"url": 5}""",
        """["x"]""",
        """not json""",
        """{"url": "http://public.test/", "max_length": 0}""",
        """{"url": "http://public.test/", "max_length": "10"}""",
        """{"url": "http://public.test/", "max_length": 1000000}""",
        """{"url": "http://public.test/", "start_index": -1}""",
        """{"url": "http://public.test/", "raw": "yes"}""",
        """{"url": "http://public.test/", "timeout_ms": 100}""",
    ).forEach { json ->
        "refuses the arguments $json without a request" {
            val result = tool().call(json)
            result.success shouldBe false
            result.errorType shouldBe HttpApiErrors.INVALID_INPUT
            site.requestCount shouldBe 0
        }
    }

    "a missing argument string is refused" {
        val result = tool().executeWithJson(null, context)
        result.errorType shouldBe HttpApiErrors.INVALID_INPUT
    }

    // --- refusals reach the model as text, with the same error types ---

    "a redirect to a private address is refused and reported" {
        site.enqueue(redirectTo("http://127.0.0.1:${site.port}/admin"))
        val result = tool().call("""{"url": "${url()}"}""")
        result.success shouldBe false
        result.errorType shouldBe HttpApiErrors.URL_POLICY_REJECTED
        site.requestCount shouldBe 1
    }

    "a host that resolves to a private address is refused" {
        val dns = StubDns { _, _ -> listOf(private) }
        val result = tool(dns = dns).call("""{"url": "${url()}"}""")
        result.errorType shouldBe HttpApiErrors.URL_POLICY_REJECTED
    }

    "an image is refused by content type" {
        site.enqueue(page("png", "image/png"))
        tool().call("""{"url": "${url()}"}""").errorType shouldBe WebFetchErrors.CONTENT_TYPE_REFUSED
    }

    // --- nothing sensitive in results or logs ---

    "no query string, credential or body reaches a result or a log line" {
        CapturedLogs.clear()
        val secret = "qs-SECRET-123"
        val bodySecret = "body-SECRET-456"
        val unresolvable = "http://nowhere.test/path?token=$secret"
        val results = mutableListOf<ToolExecutionResult>()
        val tool = tool()

        site.enqueue(page("<p>$bodySecret</p>"))
        results += tool.call("""{"url": "${url("/ok?api_key=$secret")}"}""")
        site.enqueue(MockResponse().setResponseCode(500).setBody(bodySecret))
        results += tool.call("""{"url": "${url("/err?api_key=$secret")}"}""")
        site.enqueue(redirectTo("http://127.0.0.1/x?token=$secret"))
        results += tool.call("""{"url": "${url("/redir?api_key=$secret")}"}""")
        site.enqueue(page(bodySecret, "image/png"))
        results += tool.call("""{"url": "${url("/img?api_key=$secret")}"}""")
        results += tool.call("""{"url": "$unresolvable"}""")
        results += tool.call("""{"url": "http://user:$secret@public.test/x"}""")
        results += tool.call("""{"url": "https://metadata.google.internal/x?token=$secret"}""")

        val visible = results.joinToString("\n") { listOf(it.errorMessage.orEmpty(), it.metadata.toString()).joinToString("\n") }
        visible shouldNotContain secret
        // The successful page legitimately returns its own body; everything refused must not have echoed one.
        results.drop(1).forEach { it.output shouldNotContain secret }
        results.drop(1).forEach { it.output shouldNotContain bodySecret }
        results[0].output shouldNotContain secret
        CapturedLogs.lines.joinToString("\n") shouldNotContain secret
        CapturedLogs.lines.joinToString("\n") shouldNotContain bodySecret
        CapturedLogs.lines.joinToString("\n") shouldNotContain "api_key"
    }

    "logs the host, the status and the size of a call, at info" {
        CapturedLogs.clear()
        site.enqueue(page("hello", "text/plain"))
        tool().call("""{"url": "${url("/p?q=1")}"}""")
        CapturedLogs.lines.any { it.startsWith("INFO") && it.contains("WEB_FETCH 'FETCH': GET public.test -> 200") } shouldBe true
        CapturedLogs.lines.joinToString("\n") shouldNotContain "q=1"
    }

    "the label of the page drops the query string and the fragment" {
        site.enqueue(page("x", "text/plain"))
        val result = tool().call("""{"url": "${url("/p?token=abc#frag")}"}""")
        result.output shouldStartWith "Contents of http://public.test:${site.port}/p:"
        result.output shouldNotContain "abc"
    }
})
