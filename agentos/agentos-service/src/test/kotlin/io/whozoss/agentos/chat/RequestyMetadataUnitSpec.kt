package io.whozoss.agentos.chat

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/**
 * Request metadata of [RequestyMetadata] (case id, tools just called), alone and chained with the cache markers by
 * [RequestyRequestRewriter].
 */
class RequestyMetadataUnitSpec :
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

        /** The first request of a run: no tool call yet. */
        fun firstRequest(requesty: String? = null): String {
            val extra = requesty?.let { ""","requesty":$it""" }.orEmpty()
            return """{"messages":[{"role":"system","content":"S"},{"role":"user","content":"Hello"}]$extra}"""
        }

        fun withMetadata(
            json: String,
            caseId: String? = null,
        ): ObjectNode {
            val body = body(json)
            withClue("expected metadata to be added to $json") {
                RequestyMetadata.addMetadata(body = body, caseId = caseId) shouldBe true
            }
            return body
        }

        fun assertUntouched(
            json: String,
            caseId: String? = null,
        ) {
            val body = body(json)
            val snapshot = body.deepCopy()
            withClue("expected $json to be left as is") {
                RequestyMetadata.addMetadata(body = body, caseId = caseId) shouldBe false
            }
            body shouldBeJson snapshot
        }

        // ---------------------------------------------------------------------------------------------
        // extra.tool
        // ---------------------------------------------------------------------------------------------

        "a request following one tool call gets that tool in extra.tool, and the requesty object is created" {
            val result = withMetadata(afterToolRound("get_weather"))

            result.get("requesty") shouldBeJson json("""{"extra":{"tool":"get_weather"}}""")
        }

        "several tools of the round are distinct, sorted alphabetically and joined by a comma" {
            val result = withMetadata(afterToolRound("zeta", "alpha", "mid"))

            result.get("requesty") shouldBeJson json("""{"extra":{"tool":"alpha,mid,zeta"}}""")
        }

        "a tool called several times in the round is named once" {
            val result = withMetadata(afterToolRound("read", "write", "read"))

            result.get("requesty") shouldBeJson json("""{"extra":{"tool":"read,write"}}""")
        }

        "the same combination of tools gives the same value whatever the order of the calls" {
            val first = withMetadata(afterToolRound("readFile", "searchFiles"))
            val second = withMetadata(afterToolRound("searchFiles", "readFile"))

            first.get("requesty") shouldBeJson json("""{"extra":{"tool":"readFile,searchFiles"}}""")
            second.get("requesty") shouldBeJson first.get("requesty")
        }

        "only the latest round counts, not the tools called in earlier rounds" {
            val result =
                withMetadata(
                    """{"messages":[{"role":"user","content":"Question"},
                    ${assistantCalling("old_tool")},${toolResult(0)},
                    ${assistantCalling("new_tool")},${toolResult(0)}]}""",
                )

            result.get("requesty") shouldBeJson json("""{"extra":{"tool":"new_tool"}}""")
        }

        "the first request of a run, with no tool call yet, gets no extra.tool" {
            assertUntouched(firstRequest())
            withMetadata(firstRequest(), caseId = "case-1").get("requesty").get("extra").has("tool") shouldBe false
        }

        "a request whose last message is not a tool message gets no extra.tool, even after a tool round" {
            assertUntouched(
                """{"messages":[{"role":"user","content":"Question"},
                ${assistantCalling("get_weather")},${toolResult(0)},
                {"role":"assistant","content":"It is sunny"},{"role":"user","content":"And tomorrow?"}]}""",
            )
        }

        "tool messages not preceded by an assistant message with tool calls get no extra.tool" {
            assertUntouched(
                """{"messages":[{"role":"user","content":"Question"},
                {"role":"assistant","content":"No call here"},${toolResult(0)}]}""",
            )
            assertUntouched("""{"messages":[${toolResult(0)}]}""")
        }

        "an assistant message with an empty tool_calls list adds nothing and creates no requesty object" {
            assertUntouched(
                """{"messages":[{"role":"user","content":"Q"},
                {"role":"assistant","content":null,"tool_calls":[]},${toolResult(0)}]}""",
            )
        }

        "a body without a messages array is left as is when there is no case id" {
            assertUntouched("""{"model":"text-embedding-3","input":["hello"]}""")
            assertUntouched("""{"messages":"nope"}""")
        }

        // ---------------------------------------------------------------------------------------------
        // trace_id and extra.case_id
        // ---------------------------------------------------------------------------------------------

        "the first request of a run gets the case id as trace_id and extra.case_id" {
            val result = withMetadata(firstRequest(), caseId = "case-1")

            result.get("requesty") shouldBeJson json("""{"trace_id":"case-1","extra":{"case_id":"case-1"}}""")
        }

        "a request after a tool round gets the case id and the tool together" {
            val result = withMetadata(afterToolRound("get_weather"), caseId = "case-1")

            result.get("requesty") shouldBeJson
                json("""{"trace_id":"case-1","extra":{"case_id":"case-1","tool":"get_weather"}}""")
        }

        "a null, empty or blank case id adds no case metadata" {
            listOf(null, "", "   ").forEach { caseId ->
                assertUntouched(firstRequest(), caseId = caseId)
            }
            withMetadata(afterToolRound("read"), caseId = " ").get("requesty") shouldBeJson
                json("""{"extra":{"tool":"read"}}""")
        }

        // ---------------------------------------------------------------------------------------------
        // merge, never overwrite
        // ---------------------------------------------------------------------------------------------

        "other requesty fields and other extra fields are kept" {
            val result =
                withMetadata(
                    afterToolRound(
                        "get_weather",
                        requesty = """{"auto_cache":false,"user_id":"u-1","extra":{"team":"blue"}}""",
                    ),
                    caseId = "case-1",
                )

            result.get("requesty") shouldBeJson
                json(
                    """{"auto_cache":false,"user_id":"u-1","trace_id":"case-1",
                    "extra":{"team":"blue","case_id":"case-1","tool":"get_weather"}}""",
                )
        }

        "values already present win, the missing ones are still added" {
            val result =
                withMetadata(
                    afterToolRound(
                        "get_weather",
                        requesty = """{"trace_id":"mine","extra":{"tool":"mine-tool"}}""",
                    ),
                    caseId = "case-1",
                )

            result.get("requesty") shouldBeJson
                json("""{"trace_id":"mine","extra":{"tool":"mine-tool","case_id":"case-1"}}""")
            withMetadata(firstRequest(requesty = """{"extra":{"case_id":"mine-case"}}"""), caseId = "case-1")
                .get("requesty") shouldBeJson json("""{"trace_id":"case-1","extra":{"case_id":"mine-case"}}""")
        }

        "when every value is already present the body is left as is" {
            assertUntouched(
                afterToolRound(
                    "read",
                    requesty = """{"trace_id":"t","extra":{"case_id":"c","tool":"x"}}""",
                ),
                caseId = "case-1",
            )
        }

        "null requesty and null extra are treated as absent" {
            withMetadata(afterToolRound("read", requesty = "null"), caseId = "c").get("requesty") shouldBeJson
                json("""{"trace_id":"c","extra":{"case_id":"c","tool":"read"}}""")
            withMetadata(afterToolRound("read", requesty = """{"extra":null}""")).get("requesty") shouldBeJson
                json("""{"extra":{"tool":"read"}}""")
        }

        "a requesty or extra field that is not an object leaves the body unchanged" {
            assertUntouched(afterToolRound("read", requesty = "\"yes\""), caseId = "case-1")
            assertUntouched(afterToolRound("read", requesty = "[\"x\"]"), caseId = "case-1")
            assertUntouched(afterToolRound("read", requesty = """{"extra":"nope","user_id":"u"}"""), caseId = "case-1")
            assertUntouched(afterToolRound("read", requesty = """{"extra":[1]}"""))
        }

        "no tags are produced and the tags of a caller are not touched" {
            val result =
                withMetadata(afterToolRound("read", requesty = """{"tags":["agentos"]}"""), caseId = "case-1")

            result.get("requesty") shouldBeJson
                json("""{"tags":["agentos"],"trace_id":"case-1","extra":{"case_id":"case-1","tool":"read"}}""")
            withMetadata(afterToolRound("read"), caseId = "case-1").get("requesty").has("tags") shouldBe false
        }

        // ---------------------------------------------------------------------------------------------
        // RequestyRequestRewriter: one parse, several steps
        // ---------------------------------------------------------------------------------------------

        val path = "/v1/chat/completions"
        val cacheAndMetadata =
            listOf(RequestyPromptCache.step(PromptCacheTtl.EXTENDED), RequestyMetadata.step(caseId = "case-1"))
        val cacheAndAnonymousMetadata =
            listOf(RequestyPromptCache.step(PromptCacheTtl.EXTENDED), RequestyMetadata.step(caseId = null))

        "the cache markers and the metadata are applied to the same requesty object, from one body" {
            val rewritten =
                RequestyRequestRewriter.rewriteChatCompletionsBody(
                    path = path,
                    body = afterToolRound("get_weather", requesty = """{"auto_cache":true,"user_id":"u-1"}""").toByteArray(),
                    steps = cacheAndMetadata,
                )

            val result = mapper.readTree(rewritten)
            result.get("requesty") shouldBeJson
                json(
                    """{"auto_cache":false,"user_id":"u-1","trace_id":"case-1",
                    "extra":{"case_id":"case-1","tool":"get_weather"}}""",
                )
            result
                .get("messages")
                .get(0)
                .get("content")
                .get(0)
                .get("cache_control") shouldBeJson json("""{"type":"ephemeral","ttl":"1h"}""")
        }

        "the metadata alone is added when there is no cache step, with no cache marker nor auto_cache" {
            val rewritten =
                RequestyRequestRewriter.rewriteChatCompletionsBody(
                    path = path,
                    body = afterToolRound("get_weather").toByteArray(),
                    steps = listOf(RequestyMetadata.step(caseId = "case-1")),
                )

            val text = String(rewritten)
            mapper.readTree(text).get("requesty") shouldBeJson
                json("""{"trace_id":"case-1","extra":{"case_id":"case-1","tool":"get_weather"}}""")
            text.contains("cache_control") shouldBe false
            text.contains("auto_cache") shouldBe false
        }

        "a first request gets the cache markers and the case metadata, but no tool" {
            val rewritten =
                RequestyRequestRewriter.rewriteChatCompletionsBody(
                    path = path,
                    body = firstRequest().toByteArray(),
                    steps = cacheAndMetadata,
                )

            mapper.readTree(rewritten).get("requesty") shouldBeJson
                json("""{"auto_cache":false,"trace_id":"case-1","extra":{"case_id":"case-1"}}""")
        }

        "a first request without case id gets the cache markers only" {
            val rewritten =
                RequestyRequestRewriter.rewriteChatCompletionsBody(
                    path = path,
                    body = firstRequest().toByteArray(),
                    steps = cacheAndAnonymousMetadata,
                )

            mapper.readTree(rewritten).get("requesty") shouldBeJson json("""{"auto_cache":false}""")
        }

        "a body no step changes is returned as the very same array" {
            val first = """{"messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":"x"}}]}]}""".toByteArray()

            RequestyRequestRewriter.rewriteChatCompletionsBody(
                path = path,
                body = first,
                steps = cacheAndAnonymousMetadata,
            ) shouldBeSameInstanceAs first
        }

        "a body whose requesty field is not an object is returned as the very same array, by both steps" {
            val bytes = afterToolRound("read", requesty = "\"yes\"").toByteArray()

            RequestyRequestRewriter.rewriteChatCompletionsBody(
                path = path,
                body = bytes,
                steps = cacheAndMetadata,
            ) shouldBeSameInstanceAs bytes
        }

        "another endpoint, garbage and an oversized body are returned as the very same array" {
            val tooled = afterToolRound("read").toByteArray()
            val garbage = "not json {".toByteArray()
            val huge = RequestyPromptCacheTestBodies.chatBody(RequestyRequestRewriter.MAX_REWRITE_BYTES.toInt() + 1)

            RequestyRequestRewriter.rewriteChatCompletionsBody(
                path = "/v1/embeddings",
                body = tooled,
                steps = cacheAndMetadata,
            ) shouldBeSameInstanceAs tooled
            RequestyRequestRewriter.rewriteChatCompletionsBody(
                path = null,
                body = tooled,
                steps = cacheAndMetadata,
            ) shouldBeSameInstanceAs tooled
            RequestyRequestRewriter.rewriteChatCompletionsBody(
                path = path,
                body = garbage,
                steps = cacheAndMetadata,
            ) shouldBeSameInstanceAs garbage
            RequestyRequestRewriter.rewriteChatCompletionsBody(
                path = path,
                body = huge,
                steps = cacheAndMetadata,
            ) shouldBeSameInstanceAs huge
        }

        "a failing step leaves the body as it was, the other steps' edits included" {
            val bytes = afterToolRound("read").toByteArray()
            val failing = RequestyBodyStep { error("boom") }

            RequestyRequestRewriter.rewriteChatCompletionsBody(
                path = path,
                body = bytes,
                steps = listOf(RequestyMetadata.step(caseId = "case-1"), failing),
            ) shouldBeSameInstanceAs bytes
        }
    })
