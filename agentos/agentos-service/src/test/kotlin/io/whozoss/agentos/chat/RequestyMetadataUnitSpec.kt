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
 * Request metadata of [RequestyMetadata] (case id, tools just called as `extra.TOOL` and as `tool:<name>` tags), alone
 * and chained with the cache markers by [RequestyRequestRewriter].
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
        // extra.TOOL and tool:<name> tags
        // ---------------------------------------------------------------------------------------------

        "a request following one tool call gets that tool in extra.TOOL and as a tag, and the requesty object is created" {
            val result = withMetadata(afterToolRound("get_weather"))

            result.get("requesty") shouldBeJson
                json("""{"tags":["tool:get_weather"],"extra":{"TOOL":"get_weather"}}""")
        }

        "several tools of the round: extra.TOOL is distinct, sorted and comma-joined, the tags follow the order of the calls" {
            val result = withMetadata(afterToolRound("zeta", "alpha", "mid"))

            result.get("requesty") shouldBeJson
                json("""{"tags":["tool:zeta","tool:alpha","tool:mid"],"extra":{"TOOL":"alpha,mid,zeta"}}""")
        }

        "a tool called several times in the round is named once, in extra.TOOL and in the tags" {
            val result = withMetadata(afterToolRound("read", "write", "read"))

            result.get("requesty") shouldBeJson
                json("""{"tags":["tool:read","tool:write"],"extra":{"TOOL":"read,write"}}""")
        }

        "the same combination of tools gives the same extra.TOOL whatever the order of the calls" {
            val first = withMetadata(afterToolRound("readFile", "searchFiles"))
            val second = withMetadata(afterToolRound("searchFiles", "readFile"))

            first.get("requesty").get("extra") shouldBeJson json("""{"TOOL":"readFile,searchFiles"}""")
            second.get("requesty").get("extra") shouldBeJson first.get("requesty").get("extra")
            second.get("requesty").get("tags") shouldBeJson json("""["tool:searchFiles","tool:readFile"]""")
        }

        "the key is TOOL in upper case: a lowercase extra.tool is another key, kept as it is" {
            val result = withMetadata(afterToolRound("read", requesty = """{"extra":{"tool":"mine"}}"""))

            result.get("requesty") shouldBeJson
                json("""{"tags":["tool:read"],"extra":{"tool":"mine","TOOL":"read"}}""")
        }

        "only the latest round counts, not the tools called in earlier rounds" {
            val result =
                withMetadata(
                    """{"messages":[{"role":"user","content":"Question"},
                    ${assistantCalling("old_tool")},${toolResult(0)},
                    ${assistantCalling("new_tool")},${toolResult(0)}]}""",
                )

            result.get("requesty") shouldBeJson
                json("""{"tags":["tool:new_tool"],"extra":{"TOOL":"new_tool"}}""")
        }

        "Responses API: the calls answered by the last function_call_output items are the tools, matched by call_id" {
            val body =
                withMetadata(
                    """{"input":[{"role":"user","content":"Question"},
                        {"type":"function_call","call_id":"c-1","name":"searchFiles","arguments":"{}"},
                        {"type":"function_call_output","call_id":"c-1","output":"found"},
                        {"type":"reasoning","encrypted_content":"x"},{"type":"message","role":"assistant","content":[]},
                        {"type":"function_call","call_id":"c-2","name":"readFile","arguments":"{}"},
                        {"type":"function_call","call_id":"c-3","name":"editFiles","arguments":"{}"},
                        {"type":"function_call_output","call_id":"c-2","output":"a"},
                        {"type":"function_call_output","call_id":"c-3","output":"b"}]}""",
                    caseId = "case-7",
                )
            body.get("requesty") shouldBeJson
                json("""{"trace_id":"case-7","extra":{"case_id":"case-7","TOOL":"editFiles,readFile"},"tags":["tool:readFile","tool:editFiles"]}""")
        }

        "Messages API: the tool_use blocks answered by the tool_result blocks of the last message are the tools" {
            val body =
                withMetadata(
                    """{"messages":[{"role":"user","content":"Question"},
                        {"role":"assistant","content":[{"type":"tool_use","id":"t-1","name":"searchFiles","input":{}}]},
                        {"role":"user","content":[{"type":"tool_result","tool_use_id":"t-1","content":"found"}]},
                        {"role":"assistant","content":[{"type":"thinking","thinking":"","signature":"s"},{"type":"text","text":"Reading."},
                            {"type":"tool_use","id":"t-2","name":"readFile","input":{}},{"type":"tool_use","id":"t-3","name":"editFiles","input":{}}]},
                        {"role":"user","content":[{"type":"tool_result","tool_use_id":"t-2","content":"a"},
                            {"type":"tool_result","tool_use_id":"t-3","content":"b"},{"type":"text","text":"Also check the tests."}]}]}""",
                    caseId = "case-7",
                )
            body.get("requesty") shouldBeJson
                json("""{"trace_id":"case-7","extra":{"case_id":"case-7","TOOL":"editFiles,readFile"},"tags":["tool:readFile","tool:editFiles"]}""")
        }

        "Responses API: a first request gets the case id only" {
            withMetadata("""{"input":[{"role":"user","content":"Hello"}]}""", caseId = "case-7").get("requesty") shouldBeJson
                json("""{"trace_id":"case-7","extra":{"case_id":"case-7"}}""")
        }

        "the first request of a run, with no tool call yet, gets no extra.TOOL and no tag" {
            assertUntouched(firstRequest())
            val requesty = withMetadata(firstRequest(), caseId = "case-1").get("requesty")

            requesty.get("extra").has("TOOL") shouldBe false
            requesty.has("tags") shouldBe false
        }

        "a request whose last message is not a tool message gets no extra.TOOL and no tag, even after a tool round" {
            assertUntouched(
                """{"messages":[{"role":"user","content":"Question"},
                ${assistantCalling("get_weather")},${toolResult(0)},
                {"role":"assistant","content":"It is sunny"},{"role":"user","content":"And tomorrow?"}]}""",
            )
        }

        "tool messages not preceded by an assistant message with tool calls get no extra.TOOL and no tag" {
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
                json(
                    """{"trace_id":"case-1","tags":["tool:get_weather"],
                    "extra":{"case_id":"case-1","TOOL":"get_weather"}}""",
                )
        }

        "a null, empty or blank case id adds no case metadata" {
            listOf(null, "", "   ").forEach { caseId ->
                assertUntouched(firstRequest(), caseId = caseId)
            }
            withMetadata(afterToolRound("read"), caseId = " ").get("requesty") shouldBeJson
                json("""{"tags":["tool:read"],"extra":{"TOOL":"read"}}""")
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
                    """{"auto_cache":false,"user_id":"u-1","trace_id":"case-1","tags":["tool:get_weather"],
                    "extra":{"team":"blue","case_id":"case-1","TOOL":"get_weather"}}""",
                )
        }

        "values already present win, the missing ones are still added" {
            val result =
                withMetadata(
                    afterToolRound(
                        "get_weather",
                        requesty = """{"trace_id":"mine","extra":{"TOOL":"mine-tool"}}""",
                    ),
                    caseId = "case-1",
                )

            result.get("requesty") shouldBeJson
                json(
                    """{"trace_id":"mine","tags":["tool:get_weather"],
                    "extra":{"TOOL":"mine-tool","case_id":"case-1"}}""",
                )
            withMetadata(firstRequest(requesty = """{"extra":{"case_id":"mine-case"}}"""), caseId = "case-1")
                .get("requesty") shouldBeJson json("""{"trace_id":"case-1","extra":{"case_id":"mine-case"}}""")
        }

        "when every value is already present the body is left as is" {
            assertUntouched(
                afterToolRound(
                    "read",
                    requesty = """{"trace_id":"t","tags":["tool:read"],"extra":{"case_id":"c","TOOL":"x"}}""",
                ),
                caseId = "case-1",
            )
        }

        "null requesty, null extra and null tags are treated as absent" {
            withMetadata(afterToolRound("read", requesty = "null"), caseId = "c").get("requesty") shouldBeJson
                json("""{"trace_id":"c","tags":["tool:read"],"extra":{"case_id":"c","TOOL":"read"}}""")
            withMetadata(afterToolRound("read", requesty = """{"extra":null}""")).get("requesty") shouldBeJson
                json("""{"tags":["tool:read"],"extra":{"TOOL":"read"}}""")
            withMetadata(afterToolRound("read", requesty = """{"tags":null}""")).get("requesty") shouldBeJson
                json("""{"tags":["tool:read"],"extra":{"TOOL":"read"}}""")
        }

        "a requesty or extra field that is not an object leaves the body unchanged" {
            assertUntouched(afterToolRound("read", requesty = "\"yes\""), caseId = "case-1")
            assertUntouched(afterToolRound("read", requesty = "[\"x\"]"), caseId = "case-1")
            assertUntouched(afterToolRound("read", requesty = """{"extra":"nope","user_id":"u"}"""), caseId = "case-1")
            assertUntouched(afterToolRound("read", requesty = """{"extra":[1]}"""))
        }

        "existing tags are kept, the tool tags come after them" {
            val result =
                withMetadata(afterToolRound("read", requesty = """{"tags":["agentos"]}"""), caseId = "case-1")

            result.get("requesty") shouldBeJson
                json(
                    """{"tags":["agentos","tool:read"],"trace_id":"case-1",
                    "extra":{"case_id":"case-1","TOOL":"read"}}""",
                )
        }

        "a tag already present is not duplicated" {
            val result =
                withMetadata(afterToolRound("read", "write", requesty = """{"tags":["tool:read","agentos"]}"""))

            result.get("requesty") shouldBeJson
                json("""{"tags":["tool:read","agentos","tool:write"],"extra":{"TOOL":"read,write"}}""")
        }

        "a first request keeps the tags of a caller and gets none of its own" {
            val result = withMetadata(firstRequest(requesty = """{"tags":["agentos"]}"""), caseId = "case-1")

            result.get("requesty") shouldBeJson
                json("""{"tags":["agentos"],"trace_id":"case-1","extra":{"case_id":"case-1"}}""")
        }

        "a tags field that is not an array skips only the tags, the other metadata is still added" {
            withMetadata(
                afterToolRound("read", requesty = """{"tags":"agentos","user_id":"u-1"}"""),
                caseId = "case-1",
            ).get("requesty") shouldBeJson
                json(
                    """{"tags":"agentos","user_id":"u-1","trace_id":"case-1",
                    "extra":{"case_id":"case-1","TOOL":"read"}}""",
                )
            withMetadata(afterToolRound("read", requesty = """{"tags":{"a":1}}""")).get("requesty") shouldBeJson
                json("""{"tags":{"a":1},"extra":{"TOOL":"read"}}""")
        }

        "a tags field that is not an array leaves the body as is when nothing else can be added" {
            assertUntouched(afterToolRound("read", requesty = """{"tags":"agentos","extra":{"TOOL":"mine"}}"""))
            assertUntouched(firstRequest(requesty = """{"tags":"agentos"}"""))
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
                    """{"auto_cache":false,"user_id":"u-1","trace_id":"case-1","tags":["tool:get_weather"],
                    "extra":{"case_id":"case-1","TOOL":"get_weather"}}""",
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
                json(
                    """{"trace_id":"case-1","tags":["tool:get_weather"],
                    "extra":{"case_id":"case-1","TOOL":"get_weather"}}""",
                )
            text.contains("cache_control") shouldBe false
            text.contains("auto_cache") shouldBe false
        }

        "a first request gets the cache markers and the case metadata, but no TOOL and no tag" {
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
