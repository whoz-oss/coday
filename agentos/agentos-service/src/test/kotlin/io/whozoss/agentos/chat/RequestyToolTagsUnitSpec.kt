package io.whozoss.agentos.chat

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/** Tool tags of [RequestyToolTags], alone and chained with the cache markers by [RequestyRequestRewriter]. */
class RequestyToolTagsUnitSpec :
    StringSpec({
        val mapper = ObjectMapper()

        fun body(json: String): ObjectNode = mapper.readTree(json) as ObjectNode

        fun json(json: String): JsonNode = mapper.readTree(json)

        // JsonNode is Iterable: kotest's shouldBe would compare the values only, not the keys.
        infix fun JsonNode?.shouldBeJson(expected: JsonNode) {
            withClue("expected $expected but was $this") { (this == expected) shouldBe true }
        }

        fun assistantCalling(vararg toolNames: String): String =
            toolNames
                .mapIndexed { index, name ->
                    """{"id":"call-$index","type":"function","function":{"name":"$name","arguments":"{}"}}"""
                }.joinToString(prefix = """{"role":"assistant","content":null,"tool_calls":[""", postfix = "]}")

        fun toolResult(index: Int): String = """{"role":"tool","tool_call_id":"call-$index","content":"result $index"}"""

        /** A request made right after [toolNames] were called: one tool message per call. */
        fun afterToolRound(
            vararg toolNames: String,
            requesty: String? = null,
        ): String {
            val results = toolNames.indices.joinToString(",") { toolResult(it) }
            val extra = requesty?.let { ""","requesty":$it""" }.orEmpty()
            return """{"messages":[{"role":"system","content":"System"},{"role":"user","content":"Question"},
                ${assistantCalling(*toolNames)},$results]$extra}"""
        }

        fun tagged(json: String): ObjectNode {
            val body = body(json)
            withClue("expected tags to be added to $json") { RequestyToolTags.addToolTags(body) shouldBe true }
            return body
        }

        fun assertUntouched(json: String) {
            val body = body(json)
            val snapshot = body.deepCopy()
            withClue("expected $json to be left as is") { RequestyToolTags.addToolTags(body) shouldBe false }
            body shouldBeJson snapshot
        }

        // ---------------------------------------------------------------------------------------------
        // addToolTags: when tags are added
        // ---------------------------------------------------------------------------------------------

        "a request following one tool call gets that tool as a tag, and the requesty object is created" {
            val result = tagged(afterToolRound("get_weather"))

            result.get("requesty") shouldBeJson json("""{"tags":["tool:get_weather"]}""")
        }

        "every tool of the round gets a tag, in the order of the calls" {
            val result = tagged(afterToolRound("zeta", "alpha", "mid"))

            result.get("requesty") shouldBeJson json("""{"tags":["tool:zeta","tool:alpha","tool:mid"]}""")
        }

        "a tool called several times in the round gets one tag, at its first position" {
            val result = tagged(afterToolRound("read", "write", "read"))

            result.get("requesty") shouldBeJson json("""{"tags":["tool:read","tool:write"]}""")
        }

        "only the latest round counts, not the tools called in earlier rounds" {
            val result =
                tagged(
                    """{"messages":[{"role":"user","content":"Question"},
                    ${assistantCalling("old_tool")},${toolResult(0)},
                    ${assistantCalling("new_tool")},${toolResult(0)}]}""",
                )

            result.get("requesty") shouldBeJson json("""{"tags":["tool:new_tool"]}""")
        }

        // ---------------------------------------------------------------------------------------------
        // addToolTags: bodies left as they are
        // ---------------------------------------------------------------------------------------------

        "the first request of a run, with no tool call yet, is left as is" {
            assertUntouched("""{"messages":[{"role":"system","content":"S"},{"role":"user","content":"Hello"}]}""")
        }

        "a request whose last message is not a tool message is left as is, even after a tool round" {
            assertUntouched(
                """{"messages":[{"role":"user","content":"Question"},
                ${assistantCalling("get_weather")},${toolResult(0)},
                {"role":"assistant","content":"It is sunny"},{"role":"user","content":"And tomorrow?"}]}""",
            )
        }

        "tool messages not preceded by an assistant message with tool calls are left as is" {
            assertUntouched(
                """{"messages":[{"role":"user","content":"Question"},
                {"role":"assistant","content":"No call here"},${toolResult(0)}]}""",
            )
            assertUntouched("""{"messages":[${toolResult(0)}]}""")
        }

        "an assistant message with an empty tool_calls list adds no tag and creates no requesty object" {
            assertUntouched(
                """{"messages":[{"role":"user","content":"Q"},
                {"role":"assistant","content":null,"tool_calls":[]},${toolResult(0)}]}""",
            )
        }

        "a body without a messages array is left as is" {
            assertUntouched("""{"model":"text-embedding-3","input":["hello"]}""")
            assertUntouched("""{"messages":"nope"}""")
        }

        // ---------------------------------------------------------------------------------------------
        // addToolTags: merge, never overwrite
        // ---------------------------------------------------------------------------------------------

        "existing requesty fields and tags are kept, the tool tags come after them" {
            val result =
                tagged(
                    afterToolRound(
                        "get_weather",
                        requesty = """{"auto_cache":false,"tags":["agentos"],"trace_id":"t-1"}""",
                    ),
                )

            result.get("requesty") shouldBeJson
                json("""{"auto_cache":false,"tags":["agentos","tool:get_weather"],"trace_id":"t-1"}""")
        }

        "a tag already present is not duplicated" {
            val result =
                tagged(
                    afterToolRound("read", "write", requesty = """{"tags":["tool:read","agentos"]}"""),
                )

            result.get("requesty") shouldBeJson json("""{"tags":["tool:read","agentos","tool:write"]}""")
        }

        "when every tool tag is already present the body is left as is" {
            assertUntouched(afterToolRound("read", requesty = """{"tags":["tool:read"]}"""))
        }

        "a requesty object without tags gets a tags array, its other fields kept" {
            val result = tagged(afterToolRound("read", requesty = """{"user_id":"u-1"}"""))

            result.get("requesty") shouldBeJson json("""{"user_id":"u-1","tags":["tool:read"]}""")
        }

        "null requesty and null tags are replaced" {
            tagged(afterToolRound("read", requesty = "null")).get("requesty") shouldBeJson
                json("""{"tags":["tool:read"]}""")
            tagged(afterToolRound("read", requesty = """{"tags":null}""")).get("requesty") shouldBeJson
                json("""{"tags":["tool:read"]}""")
        }

        "a requesty field that is not an object is left as is" {
            assertUntouched(afterToolRound("read", requesty = "\"yes\""))
            assertUntouched(afterToolRound("read", requesty = "[\"tool:x\"]"))
        }

        "a requesty tags field that is not an array is left as is" {
            assertUntouched(afterToolRound("read", requesty = """{"tags":"agentos","user_id":"u-1"}"""))
            assertUntouched(afterToolRound("read", requesty = """{"tags":{"a":1}}"""))
        }

        // ---------------------------------------------------------------------------------------------
        // RequestyRequestRewriter: one parse, several steps
        // ---------------------------------------------------------------------------------------------

        val path = "/v1/chat/completions"
        val cacheAndTags =
            listOf(RequestyPromptCache.step(PromptCacheTtl.EXTENDED), RequestyToolTags)

        "the cache markers and the tool tags are applied to the same requesty object, from one body" {
            val rewritten =
                RequestyRequestRewriter.rewriteChatCompletionsBody(
                    path = path,
                    body = afterToolRound("get_weather", requesty = """{"auto_cache":true,"trace_id":"t-1"}""").toByteArray(),
                    steps = cacheAndTags,
                )

            val result = mapper.readTree(rewritten)
            result.get("requesty") shouldBeJson
                json("""{"auto_cache":false,"trace_id":"t-1","tags":["tool:get_weather"]}""")
            result
                .get("messages")
                .get(0)
                .get("content")
                .get(0)
                .get("cache_control") shouldBeJson json("""{"type":"ephemeral","ttl":"1h"}""")
        }

        "the tags alone are added when there is no cache step, with no cache marker nor auto_cache" {
            val rewritten =
                RequestyRequestRewriter.rewriteChatCompletionsBody(
                    path = path,
                    body = afterToolRound("get_weather").toByteArray(),
                    steps = listOf(RequestyToolTags),
                )

            val text = String(rewritten)
            mapper.readTree(text).get("requesty") shouldBeJson json("""{"tags":["tool:get_weather"]}""")
            text.contains("cache_control") shouldBe false
            text.contains("auto_cache") shouldBe false
        }

        "a first request gets the cache markers but no tag" {
            val rewritten =
                RequestyRequestRewriter.rewriteChatCompletionsBody(
                    path = path,
                    body = """{"messages":[{"role":"system","content":"S"},{"role":"user","content":"Hello"}]}""".toByteArray(),
                    steps = cacheAndTags,
                )

            mapper.readTree(rewritten).get("requesty") shouldBeJson json("""{"auto_cache":false}""")
        }

        "a body no step changes is returned as the very same array" {
            val first = """{"messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":"x"}}]}]}""".toByteArray()

            RequestyRequestRewriter.rewriteChatCompletionsBody(path = path, body = first, steps = cacheAndTags) shouldBeSameInstanceAs
                first
        }

        "a body whose requesty field is not an object is returned as the very same array, by both steps" {
            val bytes = afterToolRound("read", requesty = "\"yes\"").toByteArray()

            RequestyRequestRewriter.rewriteChatCompletionsBody(path = path, body = bytes, steps = cacheAndTags) shouldBeSameInstanceAs
                bytes
        }

        "another endpoint, garbage and an oversized body are returned as the very same array" {
            val tooled = afterToolRound("read").toByteArray()
            val garbage = "not json {".toByteArray()
            val huge = RequestyPromptCacheTestBodies.chatBody(RequestyRequestRewriter.MAX_REWRITE_BYTES.toInt() + 1)

            RequestyRequestRewriter.rewriteChatCompletionsBody(
                path = "/v1/embeddings",
                body = tooled,
                steps = cacheAndTags,
            ) shouldBeSameInstanceAs
                tooled
            RequestyRequestRewriter.rewriteChatCompletionsBody(path = null, body = tooled, steps = cacheAndTags) shouldBeSameInstanceAs
                tooled
            RequestyRequestRewriter.rewriteChatCompletionsBody(path = path, body = garbage, steps = cacheAndTags) shouldBeSameInstanceAs
                garbage
            RequestyRequestRewriter.rewriteChatCompletionsBody(path = path, body = huge, steps = cacheAndTags) shouldBeSameInstanceAs
                huge
        }

        "a failing step leaves the body as it was, the other steps' edits included" {
            val bytes = afterToolRound("read").toByteArray()
            val failing = RequestyBodyStep { error("boom") }

            RequestyRequestRewriter.rewriteChatCompletionsBody(
                path = path,
                body = bytes,
                steps = listOf(RequestyToolTags, failing),
            ) shouldBeSameInstanceAs bytes
        }
    })
