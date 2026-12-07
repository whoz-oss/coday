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

/** The Responses API adapter without HTTP: the request body written from a conversation, the answers read back. */
class OpenAiResponsesMappingUnitSpec :
    StringSpec({
        val mapper = ObjectMapper()
        val model = "gpt-test"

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
            autoCache: Boolean = false,
            withReasoning: Boolean = true,
        ): ObjectNode = ResponsesRequestMapper.toBody(messages, options, tools, stream, autoCache, withReasoning)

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

        "system messages become the instructions, and the body holds nothing that was not configured" {
            val body = toBody(listOf(SystemMessage("You are terse."), SystemMessage("Answer in French."), UserMessage("Hello")))

            body shouldBe
                json(
                    """{"model":"gpt-test","store":false,"instructions":"You are terse.\n\nAnswer in French.",
                       "input":[{"role":"user","content":"Hello"}]}""",
                )
        }

        "a conversation without system text has no instructions" {
            toBody(listOf(SystemMessage("  "), UserMessage("Hello"))).has("instructions") shouldBe false
        }

        "configured options are sent: stream, temperature, output limit, effort, automatic cache and tools" {
            val body =
                toBody(
                    listOf(UserMessage("Hello")),
                    tools = listOf(weather),
                    options = options({ temperature(0.2).maxCompletionTokens(300).reasoningEffort("high") }),
                    stream = true,
                    autoCache = true,
                )

            body shouldBe
                json(
                    """{"model":"gpt-test","store":false,"stream":true,"temperature":0.2,"max_output_tokens":300,
                       "reasoning":{"effort":"high"},"include":["reasoning.encrypted_content"],"requesty":{"auto_cache":true},
                       "input":[{"role":"user","content":"Hello"}],
                       "tools":[{"type":"function","name":"get_weather","description":"Return the weather of a city",
                         "strict":false,"parameters":{"type":"object","properties":{"city":{"type":"string"}},
                         "required":["city"]}}]}""",
                )
        }

        "the encrypted reasoning is not asked for when reasoning is off" {
            val body = toBody(listOf(UserMessage("Hello")), options = options({ reasoningEffort("none") }))

            body.get("reasoning").get("effort").asText() shouldBe "none"
            body.has("include") shouldBe false
        }

        "the output limit comes from max tokens when there are no max completion tokens, which win otherwise" {
            toBody(listOf(UserMessage("Hello")), options = options({ maxTokens(50) })).get("max_output_tokens").asInt() shouldBe 50
            toBody(listOf(UserMessage("Hello")), options = options({ maxTokens(50).maxCompletionTokens(70) }))
                .get("max_output_tokens")
                .asInt() shouldBe 70
        }

        "a request without a model is refused" {
            shouldThrow<IllegalArgumentException> {
                ResponsesRequestMapper.toBody(listOf(UserMessage("Hello")), OpenAiChatOptions.builder().build(), emptyList(), false, false, true)
            }
        }

        "a user image follows its text as a data URL" {
            val bytes = byteArrayOf(1, 2, 3, 4)
            val image = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(bytes).build()

            val body = toBody(listOf(UserMessage.builder().text("What is this?").media(listOf(image)).build()))

            body.get("input") shouldBe
                json(
                    """[{"role":"user","content":[{"type":"input_text","text":"What is this?"},
                       {"type":"input_image","detail":"auto","image_url":"data:image/png;base64,${Base64.getEncoder().encodeToString(bytes)}"}]}]""",
                )
        }

        "an image given by URL is sent as that URL, and any other media is refused" {
            val url = Media.builder().mimeType(MimeTypeUtils.IMAGE_JPEG).data(URI.create("https://example.com/a.jpg")).build()
            toBody(listOf(UserMessage.builder().text("Look").media(listOf(url)).build()))
                .get("input")
                .get(0)
                .get("content")
                .get(1)
                .get("image_url")
                .asText() shouldBe "https://example.com/a.jpg"

            val pdf = Media.builder().mimeType(MimeType("application", "pdf")).data(byteArrayOf(1)).build()
            shouldThrow<IllegalArgumentException> {
                toBody(listOf(UserMessage.builder().text("Read").media(listOf(pdf)).build()))
            }.message shouldContain "Only images"
        }

        fun toolRound(text: String): List<Message> =
            listOf(
                UserMessage("Weather in Paris and Oslo?"),
                AssistantMessage
                    .builder()
                    .content(text)
                    .toolCalls(
                        listOf(
                            AssistantMessage.ToolCall("call_1", "function", "get_weather", """{"city":"Paris"}"""),
                            AssistantMessage.ToolCall("call_2", "function", "get_weather", """{"city":"Oslo"}"""),
                        ),
                    ).build(),
                ToolResponseMessage
                    .builder()
                    .responses(
                        listOf(
                            ToolResponseMessage.ToolResponse("call_1", "get_weather", "sunny"),
                            ToolResponseMessage.ToolResponse("call_2", "get_weather", "rainy"),
                        ),
                    ).build(),
            )

        "an assistant turn is a message, then its calls, then their outputs, tied by call id" {
            val body = toBody(toolRound("Let me check."), tools = listOf(weather))

            body.get("input") shouldBe
                json(
                    """[{"role":"user","content":"Weather in Paris and Oslo?"},
                       {"role":"assistant","content":"Let me check."},
                       {"type":"function_call","call_id":"call_1","name":"get_weather","arguments":"{\"city\":\"Paris\"}"},
                       {"type":"function_call","call_id":"call_2","name":"get_weather","arguments":"{\"city\":\"Oslo\"}"},
                       {"type":"function_call_output","call_id":"call_1","output":"sunny"},
                       {"type":"function_call_output","call_id":"call_2","output":"rainy"}]""",
                )
        }

        "a history with tool calls is written without declared tools, and an empty assistant text gives no message" {
            val body = toBody(toolRound(""))

            body.has("tools") shouldBe false
            body.get("input").map { it.path("type").asText(it.path("role").asText()) } shouldBe
                listOf("user", "function_call", "function_call", "function_call_output", "function_call_output")
        }

        // -------------------------------------------------------------------------------------------
        // Reasoning sent back
        // -------------------------------------------------------------------------------------------

        val reasoningItem =
            json("""{"type":"reasoning","id":"","status":"completed","summary":[{"type":"summary_text","text":"thinking"}],"encrypted_content":"enc"}""")

        fun reasoningRound(recorded: String?): List<Message> =
            listOf(
                UserMessage("Weather?"),
                AssistantMessage
                    .builder()
                    .content("Let me check.")
                    .toolCalls(listOf(AssistantMessage.ToolCall("call_1", "function", "get_weather", "{}")))
                    .properties(recorded?.let { mapOf<String, Any>(ResponsesReasoning.METADATA_KEY to it) } ?: emptyMap())
                    .build(),
                ToolResponseMessage
                    .builder()
                    .responses(listOf(ToolResponseMessage.ToolResponse("call_1", "get_weather", "sunny")))
                    .build(),
            )

        fun kinds(body: ObjectNode): List<String> = body.get("input").map { it.path("type").asText(it.path("role").asText()) }

        val withoutReasoning = listOf("user", "assistant", "function_call", "function_call_output")

        "the recorded reasoning is sent before the text and the calls of its turn" {
            val recorded = ResponsesReasoning.encode(model, listOf(reasoningItem, json("""{"type":"function_call"}""")))

            val body = toBody(reasoningRound(recorded), tools = listOf(weather))

            kinds(body) shouldBe listOf("user", "reasoning") + withoutReasoning.drop(1)
            body.get("input").get(1) shouldBe
                json("""{"type":"reasoning","summary":[{"type":"summary_text","text":"thinking"}],"encrypted_content":"enc"}""")
            ResponsesRequestMapper.hasReasoning(body) shouldBe true
        }

        val recorded = ResponsesReasoning.encode(model, listOf(reasoningItem))!!
        mapOf(
            "it was recorded for another model" to
                { toBody(reasoningRound(recorded), options = options(name = "claude-other")) },
            "the provider refused it" to { toBody(reasoningRound(recorded), withReasoning = false) },
            "what was recorded is not readable" to { toBody(reasoningRound("not json {")) },
            "nothing was recorded" to { toBody(reasoningRound(null)) },
        ).forEach { (reason, body) ->
            "the reasoning is left out when $reason" {
                val sent = body()

                kinds(sent) shouldBe withoutReasoning
                ResponsesRequestMapper.hasReasoning(sent) shouldBe false
            }
        }

        // -------------------------------------------------------------------------------------------
        // ResponsesReasoning
        // -------------------------------------------------------------------------------------------

        fun item(
            type: String,
            encrypted: String? = null,
            id: String = "",
        ): JsonNode =
            mapper.createObjectNode().apply {
                put("type", type)
                put("id", id)
                encrypted?.let { put("encrypted_content", it) }
            }

        "reasoning is not recorded without encrypted content" {
            ResponsesReasoning.encode(model, listOf(item("reasoning"), item("function_call"))).shouldBeNull()
            ResponsesReasoning.encode(model, listOf(item("reasoning", "enc"), item("reasoning"), item("function_call"))).shouldBeNull()
            ResponsesReasoning.encode(model, listOf(item("function_call"))).shouldBeNull()
            ResponsesReasoning.encode(model, emptyList()).shouldBeNull()
        }

        "reasoning that also appears after another item is not recorded, as it could not be put back where it was" {
            val output = listOf(item("reasoning", "a"), item("function_call"), item("reasoning", "b"))

            ResponsesReasoning.encode(model, output).shouldBeNull()
            ResponsesReasoning.encode(model, listOf(item("message"), item("reasoning", "a"))).shouldBeNull()
        }

        "blank ids are dropped from the recorded reasoning and real ones are kept" {
            val encoded = ResponsesReasoning.encode(model, listOf(item("reasoning", "a", id = ""), item("reasoning", "b", id = "rs_2")))

            val items = ResponsesReasoning.decode(model, encoded)

            items shouldHaveSize 2
            items[0].has("id") shouldBe false
            items[1].get("id").asText() shouldBe "rs_2"
        }

        "what is recorded is decoded as it was, for the model that produced it only" {
            val summary = json("""[{"type":"summary_text","text":"thinking"}]""")
            val output = listOf(reasoningItem, item("function_call"))
            val encoded = ResponsesReasoning.encode(model, output)

            ResponsesReasoning.decode(model, encoded) shouldBe
                listOf(json("""{"type":"reasoning","summary":$summary,"encrypted_content":"enc"}"""))
            ResponsesReasoning.decode("another-model", encoded) shouldBe emptyList()
            ResponsesReasoning.decode(model, null) shouldBe emptyList()
            ResponsesReasoning.decode(model, " ") shouldBe emptyList()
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
            val total: Int,
            val reasoning: Boolean,
            val cost: Double,
            val cacheWrites: Long?,
        )

        fun call(
            id: String,
            args: String,
        ) = AssistantMessage.ToolCall(id, "function", "get_weather", args)

        val gptText =
            "Salzburg and Oslo each have two vowels; Salzburg comes first in reverse alphabetical order. Beirut has three, so Oslo is second."
        val recordings =
            listOf(
                Recorded(
                    "gpt-two-tool-calls", "",
                    listOf(call("call_U4BZQZ0IE1g106ZfKvjq46Ii", """{"city":"Paris"}"""), call("call_gb4vtgsAPqN6qPtKPRvCeTyo", """{"city":"Oslo"}""")),
                    "tool_calls", 82, 49, 131, false, 3.27e-05, 0L,
                ),
                Recorded(
                    "gemini-two-tool-calls", "",
                    listOf(call("call_f57241572cf41efb", """{"city":"Paris"}"""), call("call_f42ef32209cb4a64", """{"city":"Oslo"}""")),
                    "tool_calls", 56, 93, 149, true, 0.00039075, null,
                ),
                Recorded(
                    "claude-reasoning-tool-call", "",
                    listOf(call("toolu_bdrk_01LLbv6uxHqmXMLijiVG783m", """{"city": "Oslo"}""")),
                    "tool_calls", 497, 408, 905, true, 0.0002537, 0L,
                ),
                Recorded(
                    "gpt-reasoning-text-tool-call", gptText,
                    listOf(call("call_0oVJ8U4WTENlBfdqyYH3hpFr", """{"city":"Oslo"}""")),
                    "tool_calls", 120, 176, 296, true, 0.001, 0L,
                ),
                Recorded(
                    "claude-truncated", "One, two, three, four, five, six, seven, e", emptyList(),
                    "length", 21, 16, 37, false, 1.01e-05, 0L,
                ),
            )

        fun stream(
            fixture: String,
            cost: ProviderReportedCost? = null,
        ): Pair<List<ChatResponse>, ResponsesReader> {
            val reader = ResponsesReader(model, cost)
            return ResponsesFixtures.events(ResponsesFixtures.sse(fixture)).mapNotNull { reader.accept(it) } to reader
        }

        fun ChatResponse.text(): String = result.output.text.orEmpty()

        "the reasoning is not recorded once the provider refused to have it back, even during the answer" {
            var refused = false
            val reader = ResponsesReader(model, null, keepReasoning = { !refused })
            refused = true

            val last = ResponsesFixtures.events(ResponsesFixtures.sse("claude-reasoning-tool-call")).mapNotNull { reader.accept(it) }.last()

            last.hasToolCalls() shouldBe true
            last.result.output.metadata.containsKey(ResponsesReasoning.METADATA_KEY) shouldBe false
        }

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

            "${recorded.fixture}: the finish reason, the usage and the recorded reasoning are in the last chunk" {
                val (chunks, _) = stream(recorded.fixture)
                val last = chunks.last()

                last.result.metadata.finishReason shouldBe recorded.finish
                chunks.dropLast(1).forEach { it.result.metadata.finishReason.shouldBeNull() }
                last.metadata.usage.promptTokens shouldBe recorded.input
                last.metadata.usage.completionTokens shouldBe recorded.output
                last.metadata.usage.totalTokens shouldBe recorded.total
                val replayed = ResponsesReasoning.decode(model, last.result.output.metadata[ResponsesReasoning.METADATA_KEY] as String?)
                replayed.size shouldBe if (recorded.reasoning) 1 else 0
                replayed.forEach { it.get("encrypted_content").asText() shouldBe "encrypted-reasoning" }
            }

            "${recorded.fixture}: the provider cost and cache writes are reported" {
                val cost = ProviderReportedCost()

                stream(recorded.fixture, cost)

                cost.take() shouldBe recorded.cost
                cost.takeCacheWrites() shouldBe recorded.cacheWrites
            }

            "${recorded.fixture}: a blocking read gives what the stream ends with" {
                val cost = ProviderReportedCost()
                val streamedLast = stream(recorded.fixture).first.last()

                val response = ResponsesReader(model, cost).read(ResponsesFixtures.completedResponse(recorded.fixture))

                withClue("blocking read of ${recorded.fixture}") {
                    response.text() shouldBe recorded.text
                    response.result.output.toolCalls shouldBe recorded.calls
                    response.result.metadata.finishReason shouldBe recorded.finish
                    response.metadata.usage.totalTokens shouldBe recorded.total
                    response.result.output.metadata shouldBe streamedLast.result.output.metadata
                    cost.take() shouldBe recorded.cost
                }
            }
        }

        "the cached tokens are the cache reads of the native usage, and the cache writes go to the provider cost" {
            val sse =
                ResponsesFixtures
                    .sse("claude-reasoning-tool-call")
                    .replace("\"cached_tokens\":0,\"cache_write_tokens\":0", "\"cached_tokens\":300,\"cache_write_tokens\":120")
            val cost = ProviderReportedCost()
            val reader = ResponsesReader(model, cost)
            val chunks = ResponsesFixtures.events(sse).mapNotNull { reader.accept(it) }

            val usage = chunks.last().metadata.usage
            (usage.nativeUsage as OpenAiApi.Usage).promptTokensDetails().cachedTokens() shouldBe 300
            cost.takeCacheWrites() shouldBe 120L
            val tracked =
                CostCalculator.extract(
                    chunks.last(),
                    AiApiType.OpenAI,
                    AiModel(aiProviderId = UUID.randomUUID(), apiModelName = model, pricing = ModelPricing(inputMTokens = 1.0, outputMTokens = 1.0)),
                )
            tracked.cacheReadTokens shouldBe 300L
            tracked.inputTokens shouldBe 197L
        }

        // -------------------------------------------------------------------------------------------
        // Streamed answers, built by hand
        // -------------------------------------------------------------------------------------------

        fun reading(vararg events: String): Pair<List<ChatResponse>, ResponsesReader> {
            val reader = ResponsesReader(model, null)
            return events.mapNotNull { reader.accept(json(it)) } to reader
        }

        fun delta(
            index: Int,
            text: String,
        ) = """{"type":"response.output_text.delta","output_index":$index,"delta":"$text"}"""

        fun message(text: String) = """{"type":"message","role":"assistant","content":[{"type":"output_text","text":"$text"}]}"""

        fun completed(vararg output: String) =
            """{"type":"response.completed","response":{"status":"completed","output":[${output.joinToString(",")}]}}"""

        "two messages of one answer are separated by a paragraph" {
            val (chunks, reader) =
                reading(delta(0, "I will check."), delta(0, " Wait."), delta(1, "It is sunny."), completed(message("I will check. Wait."), message("It is sunny.")))

            chunks.map { it.text() } shouldBe listOf("I will check.", " Wait.", "\n\nIt is sunny.", "")
            reader.text shouldBe "I will check. Wait.\n\nIt is sunny."
        }

        "the text given only in the items is in the last chunk, from the finished items or from the response" {
            val done = """{"type":"response.output_item.done","output_index":0,"item":${message("Only here.")}}"""

            reading(done, completed()).first.single().text() shouldBe "Only here."
            reading(completed(message("Only here."))).first.single().text() shouldBe "Only here."
        }

        "a stream that stopped before its last event is not finished" {
            val (chunks, reader) = reading(delta(0, "Hel"))

            chunks.single().text() shouldBe "Hel"
            reader.finished shouldBe false
        }

        "an incomplete answer is cut by its output limit, unless the provider says the content was filtered" {
            fun incomplete(details: String) = """{"type":"response.incomplete","response":{"status":"incomplete"$details,"output":[]}}"""

            reading(incomplete("")).first.single().result.metadata.finishReason shouldBe "length"
            reading(incomplete(""","incomplete_details":{"reason":"max_output_tokens"}""")).first.single().result.metadata.finishReason shouldBe "length"
            reading(incomplete(""","incomplete_details":{"reason":"content_filter"}""")).first.single().result.metadata.finishReason shouldBe "content_filter"
        }

        // -------------------------------------------------------------------------------------------
        // Failures
        // -------------------------------------------------------------------------------------------

        fun failed(error: String) = """{"type":"response.failed","response":{"status":"failed","error":$error}}"""

        mapOf(
            "response.failed, rate limit" to (failed("""{"code":"rate_limit_exceeded","message":"Slow down"}""") to 429),
            "response.failed, server error" to (failed("""{"code":"server_error","message":"Oops"}""") to 500),
            "response.failed, no code" to (failed("""{"message":"Oops"}""") to 500),
            "response.failed, HTTP code" to (failed("""{"code":"503","message":"Overloaded"}""") to 503),
            "response.failed, context too large" to (failed("""{"code":"context_length_exceeded","message":"Too long"}""") to 400),
            "error event, rate limit" to ("""{"type":"error","error":{"code":"rate_limit_exceeded","message":"Slow down"}}""" to 429),
            "error event, code at the top" to ("""{"type":"error","code":"invalid_prompt","message":"Bad"}""" to 400),
            "error without type, rate limit" to ("""{"error":{"code":"rate_limit_exceeded","message":"Slow down"}}""" to 429),
            "error without type, no code" to ("""{"error":{"message":"Router down"}}""" to 500),
            "error without type, other code" to ("""{"error":{"code":"invalid_request_error","message":"Bad"}}""" to 400),
        ).forEach { (name, case) ->
            val (event, status) = case
            "$name is a failure of status $status, with the error as its body" {
                val failure = shouldThrow<ResponsesFailure> { reading(delta(0, "Hel"), event) }

                failure.status shouldBe status
                val error = json(event).let { it.path("response").path("error").takeIf { e -> e.isObject } ?: it.path("error").takeIf { e -> e.isObject } ?: it }
                json(failure.body) shouldBe error
            }
        }

        "a blocking read of a failed response is a failure too" {
            val failure =
                shouldThrow<ResponsesFailure> {
                    ResponsesReader(model, null).read(json("""{"status":"failed","error":{"code":"rate_limit_exceeded","message":"Slow down"}}"""))
                }

            failure.status shouldBe 429
        }
    })
