package io.whozoss.agentos.plugins.http.web

import io.whozoss.agentos.plugins.http.HttpApiErrors
import io.whozoss.agentos.plugins.http.HttpApiJson
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import mu.KLogging
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode

/**
 * The `fetch` tool of a `WEB_FETCH` integration, with the contract of the `fetch` tool of the `mcp-server-fetch`
 * server it replaces: `url`, `max_length` (default 5000), `start_index` (default 0) and `raw`. An HTML page comes back
 * as markdown, anything else as text, and a page longer than `max_length` ends with a hint naming the `start_index`
 * to read on from.
 *
 * A read only tool: it performs a GET and changes nothing. Its result is text written by a third party; the SDK has no
 * way yet to flag a tool result as external content, so this tool declares nothing about it.
 *
 * Nothing is logged but the host, the status, the size and the duration of a call: never a URL, a query string, a
 * header nor a body.
 */
class WebFetchTool(
    private val configName: String,
    private val fetcher: WebFetcher,
    private val maxRedirects: Int,
) : StandardTool<WebFetchTool.Input> {

    /** Raw JSON arguments of the LLM, read in [execute]. */
    data class Input(val args: String?)

    private sealed interface Arguments {
        class Valid(val url: String, val maxLength: Int, val startIndex: Int, val raw: Boolean) : Arguments
        class Invalid(val message: String) : Arguments
    }

    override val name: String = "${configName}__$TOOL_NAME"

    override val description: String =
        "Fetches a URL from the internet and extracts its contents as markdown. Set raw to true to get the response " +
            "body as is, and use start_index to read a long page in chunks. Only public web pages are reachable: " +
            "private and internal addresses are refused, and up to $maxRedirects redirects are followed with the same " +
            "checks. Fetch does not run page JavaScript."

    override val inputSchema: String = INPUT_SCHEMA

    override val version: String = VERSION

    override val paramType: Class<Input> = Input::class.java

    override suspend fun executeWithJson(json: String?, context: ToolContext): ToolExecutionResult =
        execute(Input(args = json), context)

    override suspend fun execute(input: Input?, context: ToolContext): ToolExecutionResult =
        when (val arguments = parse(input?.args)) {
            is Arguments.Invalid -> failure(arguments.message, HttpApiErrors.INVALID_INPUT)
            is Arguments.Valid -> fetch(arguments)
        }

    private suspend fun fetch(arguments: Arguments.Valid): ToolExecutionResult {
        val started = System.nanoTime()
        val host = arguments.url.toHttpUrlOrNull()?.host ?: "-"
        return when (val result = fetcher.fetch(arguments.url)) {
            is WebFetchResult.Refused -> {
                logger.warn { "WEB_FETCH '$configName': GET $host -> ${result.errorType} in ${millis(started)}ms" }
                failure(result.message, result.errorType)
            }
            is WebFetchResult.Page -> {
                val output = render(arguments, result)
                logger.info {
                    "WEB_FETCH '$configName': GET ${result.host} -> ${result.status} in ${millis(started)}ms " +
                        "(${result.bytes.size} bytes)"
                }
                ToolExecutionResult.success(
                    output = output,
                    metadata = mapOf(
                        "status" to result.status,
                        "contentType" to result.contentType?.toString(),
                        "bytes" to result.bytes.size,
                        "truncated" to result.truncated,
                        "host" to result.host,
                        "redirects" to result.redirects,
                    ),
                )
            }
        }
    }

    private fun render(arguments: Arguments.Valid, page: WebFetchResult.Page): String {
        val text = String(page.bytes, page.charset)
        val mediaType = page.contentType?.let { "${it.type}/${it.subtype}" }
        val isHtml = page.contentType?.subtype in HTML_SUBTYPES || text.take(HTML_SNIFF).trimStart().startsWith("<html", ignoreCase = true)
        val prefix: String
        val content: String
        when {
            arguments.raw -> {
                prefix = ""
                content = text
            }
            isHtml -> {
                prefix = ""
                content = HtmlToMarkdown.convert(text)
            }
            else -> {
                prefix = "Content type ${mediaType ?: "unknown"} cannot be simplified to markdown, but here is the raw content:\n"
                content = text
            }
        }
        return "Contents of ${label(arguments.url)}:\n$prefix${slice(content, arguments, page)}"
    }

    /** The `max_length` characters from `start_index`, with the hint to read on, or a note that the page is done. */
    private fun slice(content: String, arguments: Arguments.Valid, page: WebFetchResult.Page): String {
        val start = arguments.startIndex
        if (start >= content.length) return NO_MORE_CONTENT + sizeNote(page)
        val end = minOf(content.length, start + arguments.maxLength)
        val piece = content.substring(start, end)
        val hint = if (end < content.length) {
            "\n\n<error>Content truncated. Call the fetch tool with a start_index of $end to get more content.</error>"
        } else {
            sizeNote(page)
        }
        return piece + hint
    }

    /** Said once the whole of what was read has been handed out, when the server sent more than the byte cap. */
    private fun sizeNote(page: WebFetchResult.Page): String =
        if (page.truncated) "\n\n<error>The response is larger than the size the integration reads: the end of the page is not available.</error>" else ""

    /** The URL without its query string and fragment: what the model asked for, minus what can carry a credential. */
    private fun label(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return "the page"
        return parsed.newBuilder().query(null).fragment(null).build().toString()
    }

    private fun parse(json: String?): Arguments {
        if (json.isNullOrBlank()) return Arguments.Invalid("the 'url' argument is required")
        val node = try {
            HttpApiJson.mapper.readTree(json)
        } catch (e: JacksonException) {
            return Arguments.Invalid("arguments must be a JSON object matching the tool schema")
        }
        if (!node.isObject) return Arguments.Invalid("arguments must be a JSON object matching the tool schema")
        node.propertyNames().firstOrNull { it !in KNOWN_ARGUMENTS }?.let {
            return Arguments.Invalid("unknown argument '${it.take(MAX_NAME_ECHO)}': the arguments are url, max_length, start_index and raw")
        }
        val url = node.get("url")?.takeIf { it.isString }?.asString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Arguments.Invalid("the 'url' argument is required and must be a string")
        val maxLength = integer(node.get("max_length"), default = DEFAULT_MAX_LENGTH, range = 1..MAX_LENGTH_UPPER_BOUND)
            ?: return Arguments.Invalid("'max_length' must be an integer between 1 and $MAX_LENGTH_UPPER_BOUND")
        val startIndex = integer(node.get("start_index"), default = 0, range = 0..Int.MAX_VALUE)
            ?: return Arguments.Invalid("'start_index' must be a non-negative integer")
        val rawNode = node.get("raw")
        val raw = when {
            rawNode == null || rawNode.isNull -> false
            rawNode.isBoolean -> rawNode.booleanValue()
            else -> return Arguments.Invalid("'raw' must be a boolean")
        }
        return Arguments.Valid(url = url, maxLength = maxLength, startIndex = startIndex, raw = raw)
    }

    private fun integer(node: JsonNode?, default: Int, range: IntRange): Int? =
        when {
            node == null || node.isNull -> default
            node.isIntegralNumber && node.canConvertToInt() -> node.intValue().takeIf { it in range }
            else -> null
        }

    private fun failure(message: String, errorType: String): ToolExecutionResult =
        ToolExecutionResult(
            output = message,
            success = false,
            metadata = mapOf("status" to null, "contentType" to null, "bytes" to 0, "truncated" to false),
            errorType = errorType,
            errorMessage = message,
        )

    private fun millis(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / NANOS_PER_MILLI

    companion object : KLogging() {
        const val TOOL_NAME = "fetch"
        const val VERSION = "1"
        const val DEFAULT_MAX_LENGTH = 5000
        const val MAX_LENGTH_UPPER_BOUND = 999_999
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val HTML_SNIFF = 100
        private const val MAX_NAME_ECHO = 40
        private const val NO_MORE_CONTENT = "<error>No more content available.</error>"
        private val HTML_SUBTYPES = setOf("html", "xhtml+xml")
        private val KNOWN_ARGUMENTS = setOf("url", "max_length", "start_index", "raw")

        val INPUT_SCHEMA: String = """
            {
              "type": "object",
              "properties": {
                "url": { "type": "string", "description": "URL to fetch" },
                "max_length": {
                  "type": "integer",
                  "description": "Maximum number of characters to return",
                  "default": $DEFAULT_MAX_LENGTH,
                  "minimum": 1,
                  "maximum": $MAX_LENGTH_UPPER_BOUND
                },
                "start_index": {
                  "type": "integer",
                  "description": "On return output starting at this character index, useful if a previous fetch was truncated and more context is required",
                  "default": 0,
                  "minimum": 0
                },
                "raw": {
                  "type": "boolean",
                  "description": "Get the actual HTML content of the requested page, without simplification",
                  "default": false
                }
              },
              "required": ["url"],
              "additionalProperties": false
            }
        """.trimIndent()
    }
}
