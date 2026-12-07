package io.whozoss.agentos.chat

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.ModelPricing
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.content.Media
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.openai.api.OpenAiApi
import org.springframework.ai.tool.definition.ToolDefinition
import org.springframework.util.MimeType
import org.springframework.util.MimeTypeUtils
import java.net.URI
import java.util.Base64
import java.util.UUID

/** The Messages API adapter without HTTP: the request body written from a conversation, the answers read back. */
class AnthropicMessagesMappingUnitSpec :
    StringSpec({
        val mapper = ObjectMapper()
        val model = "claude-test"
        val ephemeral = """{"type":"ephemeral"}"""

        fun json(text: String): JsonNode = mapper.readTree(text)

        fun options(
            apply: OpenAiChatOptions.Builder.() -> Unit = {},
            name: String = model,
        ): OpenAiChatOptions = OpenAiChatOptions.builder().model(name).apply(apply).build()

        fun toBody(
            messages: List<Message>,
            tools: List<ToolDefinition> = emptyList(),
            options: OpenAiChatOptions = options(),
            stream: Boolean = false,
            withReasoning: Boolean = true,
            ttl: PromptCacheTtl = PromptCacheTtl.STANDARD,
        ): ObjectNode = MessagesRequestMapper.toBody(messages, options, tools, stream, withReasoning, ttl)

        /** The body without the cache markers and the `requesty` field they come with. */
        fun JsonNode.withoutMarkers(): JsonNode {
            val copy = deepCopy<JsonNode>()
            (copy as? ObjectNode)?.remove("requesty")
            copy.findParents("cache_control").forEach { (it as ObjectNode).remove("cache_control") }
            return copy
        }

        fun messagesOf(
            messages: List<Message>,
            tools: List<ToolDefinition> = emptyList(),
        ): JsonNode = toBody(messages, tools).get("messages")

        val weather: ToolDefinition =
            ToolDefinition
                .builder()
                .name("get_weather")
                .description("Return the weather of a city")
                .inputSchema("""{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}""")
                .build()

        // -------------------------------------------------------------------------------------------
        // Request body
        // -------------------------------------------------------------------------------------------

        "system messages become one text block, and the body holds nothing that was not configured" {
            val body = toBody(listOf(SystemMessage("You are terse."), SystemMessage("Answer in French."), UserMessage("Hello")))

            body shouldBe
                json(
                    """{"model":"claude-test","max_tokens":64000,
                       "system":[{"type":"text","text":"You are terse.\n\nAnswer in French.","cache_control":$ephemeral}],
                       "messages":[{"role":"user","content":[{"type":"text","text":"Hello","cache_control":$ephemeral}]}],
                       "requesty":{"auto_cache":false}}""",
                )
        }

        "a conversation without system text has no system" {
            toBody(listOf(SystemMessage("  "), UserMessage("Hello"))).has("system") shouldBe false
            toBody(listOf(UserMessage("Hello"))).has("system") shouldBe false
        }

        "configured options are sent: stream, temperature, max tokens and tools, and no tool choice" {
            val body =
                toBody(
                    listOf(UserMessage("Hello")),
                    tools = listOf(weather),
                    options = options({ temperature(0.2).maxCompletionTokens(300) }),
                    stream = true,
                ).withoutMarkers()

            body shouldBe
                json(
                    """{"model":"claude-test","max_tokens":300,"stream":true,"temperature":0.2,
                       "messages":[{"role":"user","content":[{"type":"text","text":"Hello"}]}],
                       "tools":[{"name":"get_weather","description":"Return the weather of a city",
                         "input_schema":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}]}""",
                )
        }

        "max tokens is required by the API: the model's limit when it has one, a default otherwise" {
            fun maxTokens(options: OpenAiChatOptions) = toBody(listOf(UserMessage("Hello")), options = options).get("max_tokens").asInt()

            maxTokens(options()) shouldBe 64000
            maxTokens(options({ maxTokens(50) })) shouldBe 50
            maxTokens(options({ maxTokens(50).maxCompletionTokens(70) })) shouldBe 70
        }

        "a request without a model is refused" {
            shouldThrow<IllegalArgumentException> {
                MessagesRequestMapper.toBody(listOf(UserMessage("Hello")), OpenAiChatOptions.builder().build(), emptyList(), false, true, PromptCacheTtl.STANDARD)
            }
        }

        "without an effort the model's default thinking is kept: neither thinking nor output config is sent" {
            val body = toBody(listOf(UserMessage("Hello")))

            body.has("thinking") shouldBe false
            body.has("output_config") shouldBe false
        }

        "the effort none disables the thinking and sends no output config" {
            val body = toBody(listOf(UserMessage("Hello")), options = options({ reasoningEffort("none") }))

            body.get("thinking") shouldBe json("""{"type":"disabled"}""")
            body.has("output_config") shouldBe false
        }

        listOf("low", "medium", "high", "xhigh", "max").forEach { effort ->
            "the effort $effort is adaptive thinking that is never shown, at that level" {
                val body = toBody(listOf(UserMessage("Hello")), options = options({ reasoningEffort(effort) }))

                body.get("thinking") shouldBe json("""{"type":"adaptive","display":"omitted"}""")
                body.get("output_config") shouldBe json("""{"effort":"$effort"}""")
            }
        }

        "a tool schema is passed as it is, and a blank one is an object without properties" {
            val odd = """{"type":"object","properties":{"a":{"anyOf":[{"type":"string"},{"type":"null"}]}},"additionalProperties":false}"""
            // The builder refuses a blank schema, a tool of another implementation may have one.
            val blank =
                object : ToolDefinition {
                    override fun name() = "ping"

                    override fun description() = "Ping"

                    override fun inputSchema() = " "
                }
            val withOdd = ToolDefinition.builder().name("odd").description("Odd").inputSchema(odd).build()

            val tools = toBody(listOf(UserMessage("Hello")), tools = listOf(withOdd, blank)).get("tools")

            tools[0].get("input_schema") shouldBe json(odd)
            tools[1].get("input_schema") shouldBe json("""{"type":"object","properties":{}}""")
        }

        // -------------------------------------------------------------------------------------------
        // Messages
        // -------------------------------------------------------------------------------------------

        "a user image follows its text as base64" {
            val bytes = byteArrayOf(1, 2, 3, 4)
            val image = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(bytes).build()

            val content = messagesOf(listOf(UserMessage.builder().text("What is this?").media(listOf(image)).build())).withoutMarkers().get(0).get("content")

            content shouldBe
                json(
                    """[{"type":"text","text":"What is this?"},
                       {"type":"image","source":{"type":"base64","media_type":"image/png","data":"${Base64.getEncoder().encodeToString(bytes)}"}}]""",
                )
        }

        "an image given by URL is sent as that URL, and any other media is refused" {
            val url = Media.builder().mimeType(MimeTypeUtils.IMAGE_JPEG).data(URI.create("https://example.com/a.jpg")).build()
            messagesOf(listOf(UserMessage.builder().text("Look").media(listOf(url)).build())).withoutMarkers().get(0).get("content").get(1) shouldBe
                json("""{"type":"image","source":{"type":"url","url":"https://example.com/a.jpg"}}""")

            val pdf = Media.builder().mimeType(MimeType("application", "pdf")).data(byteArrayOf(1)).build()
            shouldThrow<IllegalArgumentException> {
                messagesOf(listOf(UserMessage.builder().text("Read").media(listOf(pdf)).build()))
            }.message shouldContain "Only images"
        }

        fun call(
            id: String,
            args: String,
            name: String = "get_weather",
        ) = AssistantMessage.ToolCall(id, "function", name, args)

        fun oneCall(args: String = "{}") = listOf(call("call_1", args))

        fun toolRound(
            text: String,
            calls: List<AssistantMessage.ToolCall> = listOf(call("call_1", """{"city":"Paris"}"""), call("call_2", """{"city":"Oslo"}""")),
            recorded: String? = null,
        ): List<Message> =
            listOf(
                UserMessage("Weather in Paris and Oslo?"),
                AssistantMessage
                    .builder()
                    .content(text)
                    .toolCalls(calls)
                    .properties(recorded?.let { mapOf<String, Any>(RecordedReasoning.METADATA_KEY to it) } ?: emptyMap())
                    .build(),
                ToolResponseMessage
                    .builder()
                    .responses(calls.map { ToolResponseMessage.ToolResponse(it.id(), it.name(), "sunny") })
                    .build(),
            )

        "an assistant turn is its text then its calls, and the results are one user message tied by id" {
            val body = toBody(toolRound("Let me check."), tools = listOf(weather)).withoutMarkers()

            body.get("messages") shouldBe
                json(
                    """[{"role":"user","content":[{"type":"text","text":"Weather in Paris and Oslo?"}]},
                       {"role":"assistant","content":[{"type":"text","text":"Let me check."},
                         {"type":"tool_use","id":"call_1","name":"get_weather","input":{"city":"Paris"}},
                         {"type":"tool_use","id":"call_2","name":"get_weather","input":{"city":"Oslo"}}]},
                       {"role":"user","content":[{"type":"tool_result","tool_use_id":"call_1","content":"sunny"},
                         {"type":"tool_result","tool_use_id":"call_2","content":"sunny"}]}]""",
                )
        }

        "a history with tool calls is written without declared tools, and an empty assistant text gives no block" {
            val body = toBody(toolRound(""))

            body.has("tools") shouldBe false
            body.get("messages")[1].get("content").map { it.get("type").asText() } shouldBe listOf("tool_use", "tool_use")
        }

        "an empty tool result is accepted" {
            val result = ToolResponseMessage.builder().responses(listOf(ToolResponseMessage.ToolResponse("call_1", "get_weather", ""))).build()

            messagesOf(listOf(UserMessage("Hello"), result)).get(1).get("content") shouldBe
                json("""[{"type":"tool_result","tool_use_id":"call_1","content":"","cache_control":$ephemeral}]""")
        }

        "a call without arguments has an empty input" {
            messagesOf(toolRound("", oneCall(""))).get(1).get("content").get(0).get("input") shouldBe json("{}")
        }

        "arguments that are not a JSON object, an answer cut by the token limit, are kept as text under invalid_json" {
            val cut = """{"path": "stor"""
            listOf(cut, "[1,2]", "\"text\"", "12", """{"a":1} trailing""", "null").forEach { arguments ->
                val input = messagesOf(toolRound("", oneCall(arguments))).get(1).get("content").get(0).get("input")

                withClue("arguments $arguments") { input shouldBe json("""{"invalid_json":${mapper.writeValueAsString(arguments)}}""") }
            }
        }

        "an object of arguments is sent as an object, whatever its spacing" {
            val input = messagesOf(toolRound("", oneCall("""{ "city" : "Paris",  "n": 2 }"""))).get(1).get("content").get(0).get("input")

            input shouldBe json("""{"city":"Paris","n":2}""")
        }

        "messages stay in the order of the conversation, without merging, and a conversation may start with the assistant" {
            val body =
                toBody(
                    listOf(
                        AssistantMessage("Hello, I am here."),
                        UserMessage("One"),
                        UserMessage("Two"),
                        AssistantMessage("Three"),
                        AssistantMessage("Four"),
                    ),
                ).withoutMarkers()

            body.get("messages").map { it.get("role").asText() + ":" + it.get("content")[0].get("text").asText() } shouldBe
                listOf("assistant:Hello, I am here.", "user:One", "user:Two", "assistant:Three", "assistant:Four")
        }

        "blank text is left out, and so is a message left with no block" {
            val blankImage = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(byteArrayOf(1)).build()
            val body =
                toBody(
                    listOf(
                        UserMessage("  "),
                        AssistantMessage(""),
                        UserMessage("Hello"),
                        UserMessage.builder().text(" ").media(listOf(blankImage)).build(),
                        ToolResponseMessage.builder().responses(emptyList()).build(),
                    ),
                ).withoutMarkers()

            body.get("messages").map { m -> m.get("content").map { it.get("type").asText() } } shouldBe
                listOf(listOf("text"), listOf("image"))
        }

        // -------------------------------------------------------------------------------------------
        // Cache markers
        // -------------------------------------------------------------------------------------------

        fun markers(body: JsonNode): List<JsonNode> = body.findParents("cache_control").map { it.get("cache_control") }

        "markers are on the system block and on the last block of the last message, and nowhere else" {
            val body = toBody(toolRound("Let me check.").let { listOf(SystemMessage("System")) + it })

            body.get("system")[0].get("cache_control") shouldBe json(ephemeral)
            body.get("messages").last().get("content").last().get("cache_control") shouldBe json(ephemeral)
            markers(body) shouldHaveSize 2
            body.get("requesty") shouldBe json("""{"auto_cache":false}""")
        }

        "the extended cache puts a one hour lifetime on both markers" {
            val body = toBody(listOf(SystemMessage("System"), UserMessage("Hello")), ttl = PromptCacheTtl.EXTENDED)

            markers(body) shouldBe listOf(json("""{"type":"ephemeral","ttl":"1h"}"""), json("""{"type":"ephemeral","ttl":"1h"}"""))
        }

        "the last block is the one that is last, an image or a tool use as well as a text" {
            val image = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(byteArrayOf(1)).build()

            val withImage = toBody(listOf(UserMessage.builder().text("Look").media(listOf(image)).build()))
            val endingWithCall = toBody(toolRound("", oneCall()).take(2))

            withImage.get("messages")[0].get("content")[1].has("cache_control") shouldBe true
            withImage.get("messages")[0].get("content")[0].has("cache_control") shouldBe false
            endingWithCall.get("messages")[1].get("content")[0].get("type").asText() shouldBe "tool_use"
            endingWithCall.get("messages")[1].get("content")[0].has("cache_control") shouldBe true
        }

        "without any block there is nothing to mark and the router's own caching is not switched off" {
            val body = toBody(listOf(UserMessage(" ")))

            markers(body) shouldHaveSize 0
            body.has("requesty") shouldBe false
        }

        "the markers are the only thing that differs between a message in two successive requests" {
            val round = toolRound("Let me check.")
            val next = round + listOf(AssistantMessage("It is sunny."), UserMessage("And in Rome?"))
            val system = listOf(SystemMessage("System"))

            val first = toBody(system + round, tools = listOf(weather), ttl = PromptCacheTtl.EXTENDED)
            val second = toBody(system + next, tools = listOf(weather), ttl = PromptCacheTtl.EXTENDED)

            val sameMessages = mapper.createArrayNode().apply { second.get("messages").take(3).forEach { add(it) } }
            sameMessages.map { it.get("content").isArray } shouldBe listOf(true, true, true)
            sameMessages.withoutMarkers() shouldBe first.get("messages").withoutMarkers()
            second.get("system").withoutMarkers() shouldBe first.get("system").withoutMarkers()
            second.get("tools") shouldBe first.get("tools")
            first.get("messages").last().get("content").last().has("cache_control") shouldBe true
            second.get("messages")[2].get("content").last().has("cache_control") shouldBe false
        }

        // -------------------------------------------------------------------------------------------
        // Thinking sent back
        // -------------------------------------------------------------------------------------------

        val thinking = json("""{"type":"thinking","thinking":"","signature":"sig-1"}""")
        val redacted = json("""{"type":"redacted_thinking","data":"redacted-1"}""")
        val recorded = MessagesThinking.encode(model, listOf(thinking, redacted, json("""{"type":"tool_use"}"""), json("""{"type":"text"}""")))!!

        fun blockTypes(body: JsonNode): List<String> = body.get("messages")[1].get("content").map { it.get("type").asText() }

        val withoutThinking = listOf("text", "tool_use")

        "the recorded thinking is sent first in the message of its turn, as it was received" {
            val body = toBody(toolRound("Let me check.", oneCall(), recorded), tools = listOf(weather))

            blockTypes(body) shouldBe listOf("thinking", "redacted_thinking") + withoutThinking
            body.get("messages")[1].get("content").take(2) shouldBe listOf(thinking, redacted)
            MessagesWireFormat(PromptCacheTtl.STANDARD).hasReasoning(body) shouldBe true
        }

        mapOf(
            "it was recorded for another model" to
                { toBody(toolRound("Let me check.", oneCall(), recorded), options = options(name = "claude-other")) },
            "the provider refused it" to
                { toBody(toolRound("Let me check.", oneCall(), recorded), withReasoning = false) },
            "what was recorded is not readable" to
                { toBody(toolRound("Let me check.", oneCall(), "not json {")) },
            "nothing was recorded" to { toBody(toolRound("Let me check.", oneCall())) },
        ).forEach { (reason, body) ->
            "the thinking is left out when $reason" {
                val sent = body()

                blockTypes(sent) shouldBe withoutThinking
                MessagesWireFormat(PromptCacheTtl.STANDARD).hasReasoning(sent) shouldBe false
            }
        }

        "the thinking is only sent with tool calls" {
            val message = AssistantMessage.builder().content("Answer").properties(mapOf<String, Any>(RecordedReasoning.METADATA_KEY to recorded)).build()

            messagesOf(listOf(UserMessage("Hello"), message)).get(1).get("content").map { it.get("type").asText() } shouldBe listOf("text")
        }

        // -------------------------------------------------------------------------------------------
        // MessagesThinking
        // -------------------------------------------------------------------------------------------

        fun block(
            type: String,
            signature: String? = null,
            data: String? = null,
        ): JsonNode =
            mapper.createObjectNode().apply {
                put("type", type)
                if (type == "thinking") put("thinking", "").put("signature", signature.orEmpty())
                data?.let { put("data", it) }
            }

        val toolUse = block("tool_use")
        val text = block("text")

        "thinking is not recorded without its signature or data" {
            MessagesThinking.encode(model, listOf(block("thinking"), toolUse)).shouldBeNull()
            MessagesThinking.encode(model, listOf(block("thinking", "sig"), block("thinking"), toolUse)).shouldBeNull()
            MessagesThinking.encode(model, listOf(block("redacted_thinking", data = ""), toolUse)).shouldBeNull()
            MessagesThinking.encode(model, listOf(toolUse)).shouldBeNull()
            MessagesThinking.encode(model, emptyList()).shouldBeNull()
        }

        "thinking that also appears after another block is not recorded, as it could not be put back where it was" {
            MessagesThinking.encode(model, listOf(block("thinking", "a"), toolUse, block("thinking", "b"))).shouldBeNull()
            MessagesThinking.encode(model, listOf(text, block("thinking", "a"))).shouldBeNull()
        }

        "an empty thinking with its signature is recorded exactly as received, with redacted blocks, and decoded for its model only" {
            val encoded = MessagesThinking.encode(model, listOf(block("thinking", "sig-a"), block("redacted_thinking", data = "data-b"), text))

            MessagesThinking.decode(model, encoded) shouldBe
                listOf(json("""{"type":"thinking","thinking":"","signature":"sig-a"}"""), json("""{"type":"redacted_thinking","data":"data-b"}"""))
            MessagesThinking.decode("another-model", encoded) shouldBe emptyList()
            MessagesThinking.decode(model, null) shouldBe emptyList()
            MessagesThinking.decode(model, " ") shouldBe emptyList()
        }

        "what one API recorded never reaches the other, whatever the model" {
            val responsesItem = json("""{"type":"reasoning","summary":[],"encrypted_content":"enc"}""")
            val byResponses = ResponsesReasoning.encode(model, listOf(responsesItem, json("""{"type":"function_call"}""")))
            val byMessages = MessagesThinking.encode(model, listOf(block("thinking", "sig"), toolUse))

            MessagesThinking.decode(model, byResponses) shouldBe emptyList()
            ResponsesReasoning.decode(model, byMessages) shouldBe emptyList()
            // Even when one value holds both kinds of item, each API takes its own.
            val mixed = RecordedReasoning.pack(model, listOf(responsesItem, json("""{"type":"thinking","thinking":"","signature":"sig"}""")))
            MessagesThinking.decode(model, mixed).map { it.get("type").asText() } shouldBe listOf("thinking")
            ResponsesReasoning.decode(model, mixed).map { it.get("type").asText() } shouldBe listOf("reasoning")
        }

        // -------------------------------------------------------------------------------------------
        // Streamed answers, recorded
        // -------------------------------------------------------------------------------------------

        class Recorded(
            val fixture: String,
            val text: String,
            val calls: List<AssistantMessage.ToolCall>,
            val finish: String,
            val input: Int,
            val output: Int,
            val thinking: Boolean,
            val cost: Double,
        )

        val opusText = "19 × 21 = 399 is larger than 17 × 23 = 391, and next I'll call get_weather for Paris."
        val redactedText =
            "That string doesn't do anything on my end. It doesn't switch me into a different mode or unlock special behavior. " +
                "If you were testing something, it didn't have an effect.\n\nWhat can I help you with?"
        val recordings =
            listOf(
                Recorded(
                    "opus-thinking-text-tool-call", opusText,
                    listOf(call("toolu_bdrk_01Ga2Av1eqhWbJbfz1DsgQCD", """{"city": "Paris"}""")),
                    "tool_calls", 413, 129, true, 0.004232,
                ),
                Recorded(
                    "haiku-truncated-tool-input", "I'll write a story of at least 600 words to story.txt.",
                    listOf(call("toolu_bdrk_01Tv7NzZDtBFbFBzmTddZDns", """{"path": "story.txt"""", "write_file")),
                    "length", 409, 90, false, 0.0000859,
                ),
                Recorded("haiku-truncated-thinking", "", emptyList(), "length", 27, 60, false, 0.0000327),
                Recorded("haiku-redacted-thinking", redactedText, emptyList(), "stop", 88, 158, false, 0.0000878),
            )

        fun stream(
            fixture: String,
            cost: ProviderReportedCost? = null,
        ): Pair<List<ChatResponse>, MessagesReader> {
            val reader = MessagesReader(model, cost)
            return MessagesFixtures.events(MessagesFixtures.sse(fixture)).mapNotNull { reader.accept(it) } to reader
        }

        fun ChatResponse.text(): String = result.output.text.orEmpty()

        fun thinkingOf(response: ChatResponse): List<JsonNode> =
            MessagesThinking.decode(model, response.result.output.metadata[RecordedReasoning.METADATA_KEY] as String?)

        recordings.forEach { recorded ->
            "${recorded.fixture}: the text is streamed as it comes" {
                val (chunks, reader) = stream(recorded.fixture)

                chunks.joinToString("") { it.text() } shouldBe recorded.text
                reader.text shouldBe recorded.text
                reader.finished shouldBe true
            }

            "${recorded.fixture}: the tool calls come complete in one chunk, the last" {
                val (chunks, _) = stream(recorded.fixture)

                val withCalls = chunks.filter { it.hasToolCalls() }
                withCalls shouldHaveSize if (recorded.calls.isEmpty()) 0 else 1
                if (recorded.calls.isNotEmpty()) {
                    withCalls.single() shouldBe chunks.last()
                    chunks.last().result.output.toolCalls shouldBe recorded.calls
                }
            }

            "${recorded.fixture}: the finish reason, the usage and the recorded thinking are in the last chunk" {
                val (chunks, _) = stream(recorded.fixture)
                val last = chunks.last()

                last.result.metadata.finishReason shouldBe recorded.finish
                chunks.dropLast(1).forEach { it.result.metadata.finishReason.shouldBeNull() }
                last.metadata.id shouldBe "msg_1"
                last.metadata.usage.promptTokens shouldBe recorded.input
                last.metadata.usage.completionTokens shouldBe recorded.output
                last.metadata.usage.totalTokens shouldBe recorded.input + recorded.output
                val replayed = thinkingOf(last)
                replayed.size shouldBe if (recorded.thinking) 1 else 0
                replayed.forEach { it.get("signature").asText() shouldBe "sig-1" }
            }

            "${recorded.fixture}: the provider cost and cache writes are reported, from the last usage of the stream" {
                val cost = ProviderReportedCost()

                stream(recorded.fixture, cost)

                cost.take() shouldBe recorded.cost
                cost.takeCacheWrites() shouldBe 0L
            }
        }

        listOf("opus-thinking-text-tool-call", "haiku-truncated-thinking", "haiku-redacted-thinking").forEach { fixture ->
            "$fixture: a blocking read gives what the stream ends with" {
                val recorded = recordings.first { it.fixture == fixture }
                val cost = ProviderReportedCost()
                val streamedLast = stream(fixture).first.last()

                val response = MessagesReader(model, cost).read(MessagesFixtures.blockingBody(MessagesFixtures.sse(fixture)))

                response.text() shouldBe recorded.text
                response.result.output.toolCalls.map { it.id() to it.name() } shouldBe recorded.calls.map { it.id() to it.name() }
                response.result.output.toolCalls.map { mapper.readTree(it.arguments()) } shouldBe recorded.calls.map { mapper.readTree(it.arguments()) }
                response.result.metadata.finishReason shouldBe recorded.finish
                response.metadata.usage.totalTokens shouldBe recorded.input + recorded.output
                response.result.output.metadata shouldBe streamedLast.result.output.metadata
                cost.take() shouldBe recorded.cost
            }
        }

        "the thinking of the opus stream is recorded as received, its text included" {
            val replayed = thinkingOf(stream("opus-thinking-text-tool-call").first.last())

            replayed.single().get("type").asText() shouldBe "thinking"
            replayed.single().get("thinking").asText() shouldContain "Checking 17×23=391 versus 19×21=399"
            replayed.single().get("signature").asText() shouldBe "sig-1"
        }

        "the thinking is not recorded once the provider refused to have it back, even during the answer" {
            var refused = false
            val reader = MessagesReader(model, null, keepReasoning = { !refused })
            refused = true

            val last = MessagesFixtures.events(MessagesFixtures.sse("opus-thinking-text-tool-call")).mapNotNull { reader.accept(it) }.last()

            last.hasToolCalls() shouldBe true
            last.result.output.metadata.containsKey(RecordedReasoning.METADATA_KEY) shouldBe false
        }

        // -------------------------------------------------------------------------------------------
        // Streamed answers, built by hand
        // -------------------------------------------------------------------------------------------

        fun reading(vararg events: String): Pair<List<ChatResponse>, MessagesReader> {
            val reader = MessagesReader(model, null)
            return events.mapNotNull { reader.accept(json(it)) } to reader
        }

        fun start(usage: String = """{"input_tokens":10,"cache_creation_input_tokens":0,"cache_read_input_tokens":0,"output_tokens":1}""") =
            """{"type":"message_start","message":{"id":"msg_1","model":"m","content":[],"usage":$usage}}"""

        fun blockStart(
            index: Int,
            block: String,
        ) = """{"type":"content_block_start","index":$index,"content_block":$block}"""

        /** Every delta carries every field, empty but the one its type names, and the inner index of a block is 0. */
        fun delta(
            index: Int,
            type: String,
            field: String,
            value: String,
        ): String {
            val fields = mutableMapOf("text" to "", "thinking" to "", "signature" to "", "partial_json" to "")
            fields[field] = value
            val body = fields.entries.joinToString(",") { (name, content) -> "\"$name\":${mapper.writeValueAsString(content)}" }
            return """{"type":"content_block_delta","index":$index,"delta":{"type":"$type",$body}}"""
        }

        fun textBlock(index: Int) = blockStart(index, """{"type":"text","index":0,"text":""}""")

        fun text(
            index: Int,
            value: String,
        ) = delta(index, "text_delta", "text", value)

        fun toolBlock(
            index: Int,
            id: String = "toolu_1",
        ) = blockStart(index, """{"type":"tool_use","index":0,"id":"$id","name":"get_weather"}""")

        fun input(
            index: Int,
            value: String,
        ) = delta(index, "input_json_delta", "partial_json", value)

        fun stop(
            reason: String,
            usage: String = """{"output_tokens":2}""",
        ) = """{"type":"message_delta","delta":{"stop_reason":"$reason","stop_sequence":null},"usage":$usage}"""

        val end = """{"type":"message_stop"}"""

        "two text blocks of one answer, keyed on the event's index, are separated by a paragraph" {
            val (chunks, reader) =
                reading(
                    start(), textBlock(0), text(0, "I will check."), text(0, " Wait."), toolBlock(1), input(1, "{}"),
                    textBlock(2), text(2, "It is sunny."), stop("end_turn"), end,
                )

            chunks.map { it.text() } shouldBe listOf("I will check.", " Wait.", "\n\nIt is sunny.", "")
            reader.text shouldBe "I will check. Wait.\n\nIt is sunny."
        }

        "a delta is read for the field its type names, whatever the other fields hold" {
            val (chunks, _) =
                reading(
                    start(), textBlock(0), toolBlock(1),
                    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi","thinking":"no","signature":"no","partial_json":"no"}}""",
                    """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","text":"no","thinking":"no","signature":"no","partial_json":"{\"a\":1}"}}""",
                    stop("tool_use"), end,
                )

            chunks.first().text() shouldBe "Hi"
            chunks.last().result.output.toolCalls.single().arguments() shouldBe """{"a":1}"""
        }

        "a tool use without any argument has an empty object as arguments" {
            listOf(
                listOf(start(), toolBlock(0), stop("tool_use"), end),
                listOf(start(), toolBlock(0), input(0, ""), input(0, ""), stop("tool_use"), end),
            ).forEach { events ->
                reading(*events.toTypedArray()).first.last().result.output.toolCalls.single().arguments() shouldBe "{}"
            }
        }

        "pings and block stops are ignored, and a stream that stopped before message_stop is not finished" {
            val (chunks, reader) = reading(start(), """{"type":"ping"}""", textBlock(0), text(0, "Hel"), """{"type":"content_block_stop","index":0}""", stop("end_turn"))

            chunks.single().text() shouldBe "Hel"
            reader.finished shouldBe false
        }

        "redacted thinking comes whole with its block and is recorded with the thinking, in order" {
            val (chunks, _) =
                reading(
                    start(),
                    blockStart(0, """{"type":"redacted_thinking","index":0,"text":"","thinking":"","data":"redacted-1"}"""),
                    blockStart(1, """{"type":"thinking","index":0,"text":"","thinking":""}"""),
                    delta(1, "signature_delta", "signature", "sig-1"),
                    toolBlock(2), input(2, "{}"), stop("tool_use"), end,
                )

            thinkingOf(chunks.last()) shouldBe
                listOf(json("""{"type":"redacted_thinking","data":"redacted-1"}"""), json("""{"type":"thinking","thinking":"","signature":"sig-1"}"""))
        }

        "thinking that came after the text, or without its signature, is not recorded" {
            val late = reading(start(), textBlock(0), text(0, "Hi"), blockStart(1, """{"type":"thinking"}"""), delta(1, "signature_delta", "signature", "s"), toolBlock(2), stop("tool_use"), end)
            val unsigned = reading(start(), blockStart(0, """{"type":"thinking"}"""), delta(0, "thinking_delta", "thinking", "hm"), toolBlock(1), stop("tool_use"), end)

            thinkingOf(late.first.last()) shouldBe emptyList()
            thinkingOf(unsigned.first.last()) shouldBe emptyList()
        }

        "the finish reason follows the stop reason" {
            mapOf(
                "tool_use" to "tool_calls",
                "max_tokens" to "length",
                "model_context_window_exceeded" to "length",
                "refusal" to "content_filter",
                "end_turn" to "stop",
                "stop_sequence" to "stop",
                "pause_turn" to "stop",
            ).forEach { (stopReason, finish) ->
                withClue(stopReason) { reading(start(), stop(stopReason), end).first.single().result.metadata.finishReason shouldBe finish }
            }
        }

        // -------------------------------------------------------------------------------------------
        // Usage
        // -------------------------------------------------------------------------------------------

        val pricing = AiModel(aiProviderId = UUID.randomUUID(), apiModelName = model, pricing = ModelPricing(inputMTokens = 1.0, outputMTokens = 1.0))

        "the prompt is the input and the cache tokens, which input_tokens leaves out, and the cached ones are the reads" {
            val cost = ProviderReportedCost()
            val reader = MessagesReader(model, cost)
            val usage = """{"input_tokens":100,"cache_creation_input_tokens":120,"cache_read_input_tokens":300,"output_tokens":50,"cost":0.01}"""
            val last = listOf(start(), stop("end_turn", usage), end).mapNotNull { reader.accept(json(it)) }.last()

            last.metadata.usage.promptTokens shouldBe 520
            last.metadata.usage.completionTokens shouldBe 50
            last.metadata.usage.totalTokens shouldBe 570
            (last.metadata.usage.nativeUsage as OpenAiApi.Usage).promptTokensDetails().cachedTokens() shouldBe 300
            cost.take() shouldBe 0.01
            cost.takeCacheWrites() shouldBe 120L
            val tracked = CostCalculator.extract(last, AiApiType.OpenAI, pricing)
            tracked.cacheReadTokens shouldBe 300L
            // What the provider wrote to its cache is taken from the input by ProviderReportedCost's cache writes.
            tracked.inputTokens shouldBe 220L
            tracked.outputTokens shouldBe 50L
        }

        "the last usage of the stream wins, and the usage of message_start fills the fields it leaves out, one by one" {
            val cost = ProviderReportedCost()
            val reader = MessagesReader(model, cost)
            val first = """{"input_tokens":40,"cache_creation_input_tokens":5,"cache_read_input_tokens":7,"output_tokens":1}"""

            val last = listOf(start(first), stop("end_turn", """{"cache_read_input_tokens":9,"output_tokens":30}"""), end).mapNotNull { reader.accept(json(it)) }.last()

            last.metadata.usage.promptTokens shouldBe 40 + 9 + 5
            last.metadata.usage.completionTokens shouldBe 30
            cost.take().shouldBeNull()
            cost.takeCacheWrites() shouldBe 5L
        }

        "a stream whose events carry no usage has none" {
            reading(start("null"), stop("end_turn", "null"), end).first.single().metadata.usage.totalTokens shouldBe 0
        }

        // -------------------------------------------------------------------------------------------
        // Blocking answers
        // -------------------------------------------------------------------------------------------

        "a blocking answer gives its text, its calls with their input as JSON, its thinking, its stop reason and its usage" {
            val cost = ProviderReportedCost()
            val body =
                json(
                    """{"id":"msg_9","model":"claude-real","stop_reason":"tool_use",
                       "content":[{"type":"thinking","thinking":"","signature":"sig-9"},{"type":"text","text":"One."},
                         {"type":"tool_use","id":"toolu_9","name":"get_weather","input":{ "city": "Oslo" }},{"type":"text","text":"Two."}],
                       "usage":{"input_tokens":5,"cache_creation_input_tokens":2,"cache_read_input_tokens":3,"output_tokens":4,"cost":0.5}}""",
                )

            val response = MessagesReader(model, cost).read(body)

            response.text() shouldBe "One.\n\nTwo."
            response.result.output.toolCalls shouldBe listOf(call("toolu_9", """{"city":"Oslo"}"""))
            response.result.metadata.finishReason shouldBe "tool_calls"
            response.metadata.id shouldBe "msg_9"
            response.metadata.model shouldBe "claude-real"
            response.metadata.usage.promptTokens shouldBe 10
            thinkingOf(response).single().get("signature").asText() shouldBe "sig-9"
            cost.take() shouldBe 0.5
            cost.takeCacheWrites() shouldBe 2L
        }

        // -------------------------------------------------------------------------------------------
        // Failures
        // -------------------------------------------------------------------------------------------

        fun error(
            type: String,
            message: String = "Oops",
        ) = """{"type":"error","error":{"type":"$type","message":"$message"}}"""

        mapOf(
            "invalid_request_error" to 400,
            "not_found_error" to 404,
            "request_too_large" to 413,
            "authentication_error" to 401,
            "permission_error" to 403,
            "rate_limit_error" to 429,
            "overloaded_error" to 529,
            "api_error" to 500,
            "something_new" to 500,
        ).forEach { (type, status) ->
            "an error event of type $type is a failure of status $status, with the error as its body" {
                val failure = shouldThrow<WireFailure> { reading(start(), textBlock(0), text(0, "Hel"), error(type)) }

                failure.status shouldBe status
                json(failure.body) shouldBe json(error(type)).get("error")
            }
        }

        "an error event without an error object is a failure of status 500" {
            shouldThrow<WireFailure> { reading("""{"type":"error"}""") }.status shouldBe 500
        }

        "an error the router reports without a type is a failure of status 500, with the error as its body" {
            val routerError = """{"error":{"origin":"router","message":"An internal error occurred"}}"""

            listOf(
                shouldThrow<WireFailure> { reading(start(), routerError) },
                shouldThrow<WireFailure> { MessagesReader(model, null).read(json(routerError)) },
            ).forEach { failure ->
                failure.status shouldBe 500
                json(failure.body) shouldBe json(routerError).get("error")
            }
        }

        "a blocking read of an error body is a failure too" {
            val failure = shouldThrow<WireFailure> { MessagesReader(model, null).read(json(error("rate_limit_error", "Slow down"))) }

            failure.status shouldBe 429
        }
    })

