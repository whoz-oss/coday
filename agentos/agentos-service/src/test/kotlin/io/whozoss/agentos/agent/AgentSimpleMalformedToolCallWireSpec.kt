package io.whozoss.agentos.agent

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.chat.AnthropicProperties
import io.whozoss.agentos.chat.ChatClientProvider
import io.whozoss.agentos.chat.ChatModelFactory
import io.whozoss.agentos.chat.ProviderStubServer
import io.whozoss.agentos.chat.RequestyPromptCacheProperties
import io.whozoss.agentos.chat.UnknownToolCallback
import io.whozoss.agentos.chat.UsageAccumulator
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.flow.toList
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * What an [AgentSimple] run does with the malformed tool calls of WZ-36463: a call to a tool the request does not
 * declare (`GH_PLACEHOLDER`, `FILES__fetch`) and an array sent as JSON text (`{"edits":"[...]"}`). Both used to cost
 * the call or the whole run; now the model reads a failed result for the first and the tool gets the parsed array for
 * the second, and the run goes on.
 *
 * Real chat clients ([ChatModelFactory] + [ChatClientProvider]) talk to the loopback [ProviderStubServer], which plays
 * the model, in both provider formats and through both tool loops: AgentOS's (usage tracking on, as in production)
 * and Spring AI's (usage tracking off).
 *
 * Streamed through Spring AI's own loop, Anthropic only runs the last tool call of a response (Spring AI 1.1.2
 * aggregates the tool blocks of a stream by replacing them): the other calls are dropped without a result, before
 * and after this fix. The tests account for it rather than hide it.
 */
class AgentSimpleMalformedToolCallWireSpec :
    StringSpec({
        timeout = 30_000

        val stub = ProviderStubServer().also { it.start() }
        val mapper = ObjectMapper()

        afterSpec { stub.stop() }
        beforeTest { stub.reset() }

        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()

        val readFileRuns = AtomicInteger()
        beforeTest { readFileRuns.set(0) }

        val readFile =
            object : StandardTool<Nothing> {
                override val name = "repo__readFile"
                override val description = "Reads a file"
                override val inputSchema = """{"type":"object","properties":{"filePath":{"type":"string"}}}"""
                override val version = "1"
                override val paramType: Class<Nothing>? = null

                override suspend fun execute(
                    input: Nothing?,
                    context: ToolContext,
                ): ToolExecutionResult {
                    readFileRuns.incrementAndGet()
                    return ToolExecutionResult.success("file content")
                }
            }

        // The input shape of EditFilesTool (edits: List<Edit>), read by the default executeWithJson.
        val editFiles =
            object : StandardTool<EditFilesInput> {
                override val name = "case-exchange__editFiles"
                override val description = "Edits files"
                override val inputSchema =
                    """{"type":"object","properties":{"edits":{"type":"array","items":{"type":"object"}}},"required":["edits"]}"""
                override val version = "1"
                override val paramType = EditFilesInput::class.java

                override suspend fun execute(
                    input: EditFilesInput?,
                    context: ToolContext,
                ) = ToolExecutionResult.success("edited ${input?.edits?.map { it.path }}")
            }

        data class Call(
            val id: String,
            val name: String,
            val args: String,
        )

        /** One streamed OpenAI-compatible response: optional text, then tool calls. */
        fun openAi(
            text: String,
            vararg calls: Call,
        ): String {
            fun chunk(choice: String) = """{"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[$choice]}"""
            val events =
                buildList {
                    if (text.isNotEmpty()) {
                        add(chunk("""{"index":0,"delta":{"role":"assistant","content":${mapper.writeValueAsString(text)}},"finish_reason":null}"""))
                    }
                    calls.forEachIndexed { index, call ->
                        val toolCall =
                            """{"index":$index,"id":"${call.id}","type":"function","function":{"name":"${call.name}",""" +
                                """"arguments":${mapper.writeValueAsString(call.args)}}}"""
                        add(chunk("""{"index":0,"delta":{"tool_calls":[$toolCall]},"finish_reason":null}"""))
                    }
                    add(chunk("""{"index":0,"delta":{},"finish_reason":"${if (calls.isEmpty()) "stop" else "tool_calls"}"}"""))
                    add("""{"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12}}""")
                    add("[DONE]")
                }
            return events.joinToString("") { "data: $it\n\n" }
        }

        /** One streamed Anthropic response: optional text, then tool uses. */
        fun anthropic(
            text: String,
            vararg calls: Call,
        ): String {
            val events =
                buildList {
                    add(
                        "message_start" to
                            """{"type":"message_start","message":{"id":"msg","type":"message","role":"assistant","model":"m","content":[],""" +
                            """"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":1}}}""",
                    )
                    var index = 0
                    if (text.isNotEmpty()) {
                        add("content_block_start" to """{"type":"content_block_start","index":$index,"content_block":{"type":"text","text":""}}""")
                        add(
                            "content_block_delta" to
                                """{"type":"content_block_delta","index":$index,"delta":{"type":"text_delta","text":${mapper.writeValueAsString(text)}}}""",
                        )
                        add("content_block_stop" to """{"type":"content_block_stop","index":$index}""")
                        index++
                    }
                    calls.forEach { call ->
                        add(
                            "content_block_start" to
                                """{"type":"content_block_start","index":$index,"content_block":{"type":"tool_use","id":"${call.id}",""" +
                                """"name":"${call.name}","input":{}}}""",
                        )
                        add(
                            "content_block_delta" to
                                """{"type":"content_block_delta","index":$index,"delta":{"type":"input_json_delta",""" +
                                """"partial_json":${mapper.writeValueAsString(call.args)}}}""",
                        )
                        add("content_block_stop" to """{"type":"content_block_stop","index":$index}""")
                        index++
                    }
                    add(
                        "message_delta" to
                            """{"type":"message_delta","delta":{"stop_reason":"${if (calls.isEmpty()) "end_turn" else "tool_use"}",""" +
                            """"stop_sequence":null},"usage":{"output_tokens":2}}""",
                    )
                    add("message_stop" to """{"type":"message_stop"}""")
                }
            return events.joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" }
        }

        fun chatClient(
            apiType: AiApiType,
            usageTracking: Boolean,
            maxToolRounds: Int? = null,
        ) = run {
            val usageConfig = UsageConfigProperties(enabled = usageTracking)
            val factory =
                ChatModelFactory(
                    ObservationRegistry.NOOP,
                    AnthropicProperties(promptCachingEnabled = true),
                    usageConfig,
                    RequestyPromptCacheProperties(),
                    isRequestyBaseUrl = { false },
                )
            val providerId = UUID.randomUUID()
            val provider =
                AiProvider(
                    metadata = EntityMetadata(id = providerId),
                    namespaceId = namespaceId,
                    name = "stub",
                    apiType = apiType,
                    baseUrl = stub.baseUrl,
                    apiKey = "sk-test",
                )
            val model =
                AiModel(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    aiProviderId = providerId,
                    apiModelName = "m",
                    maxCompletionTokens = 1024,
                )
            ChatClientProvider(factory, usageConfig = usageConfig).getChatClient(
                model,
                provider,
                caseId = caseId.toString(),
                accumulator = if (usageTracking) UsageAccumulator() else null,
                maxToolRounds = maxToolRounds,
                promptCacheTtl = PromptCacheTtl.STANDARD,
            )
        }

        fun userMessage(text: String) =
            MessageEvent(
                namespaceId = namespaceId,
                caseId = caseId,
                actor = Actor("user", "User", ActorRole.USER),
                content = listOf(MessageContent.Text(text)),
            )

        fun List<CaseEvent>.describe() =
            joinToString("\n") { event ->
                when (event) {
                    is ToolRequestEvent -> "ToolRequestEvent ${event.toolName} ${event.args}"
                    is ToolResponseEvent -> "ToolResponseEvent ${event.toolName} success=${event.success} ${event.output}"
                    is WarnEvent -> "WarnEvent ${event.message}"
                    is MessageEvent -> "MessageEvent ${event.content}"
                    else -> event::class.simpleName.orEmpty()
                }
            }

        fun ToolResponseEvent.text() = (output as MessageContent.Text).content

        fun List<CaseEvent>.answer() =
            (filterIsInstance<MessageEvent>().single().content.single() as MessageContent.Text).content

        /** The tool results a request sends back, by call id, in either format. */
        fun JsonNode.toolResults(): Map<String, String> =
            get("messages")
                .flatMap { message ->
                    val openAi =
                        listOfNotNull(
                            message.takeIf { it.path("role").asText() == "tool" }?.let {
                                it.get("tool_call_id").asText() to it.get("content").asText()
                            },
                        )
                    val anthropic =
                        message.path("content").filter { it.path("type").asText() == "tool_result" }.map { part ->
                            val content = part.get("content")
                            part.get("tool_use_id").asText() to
                                if (content.isTextual) content.asText() else content.joinToString("") { it.path("text").asText() }
                        }
                    openAi + anthropic
                }.toMap()

        /**
         * The request as the provider caches it: the cache markers move to the newest message on every request and
         * are not content, and a text given as a string or as a single text part is the same text.
         */
        fun JsonNode.withoutCacheMarkers(): JsonNode =
            when (this) {
                is ObjectNode -> {
                    val copy = mapper.createObjectNode()
                    properties().forEach { (name, value) ->
                        if (name != "cache_control") copy.set<JsonNode>(name, value.withoutCacheMarkers())
                    }
                    val content = copy.get("content")
                    if (content != null && content.isTextual && copy.has("role")) {
                        val part = mapper.createObjectNode().put("type", "text").put("text", content.asText())
                        copy.set<JsonNode>("content", mapper.createArrayNode().add(part))
                    }
                    copy
                }

                is ArrayNode -> {
                    mapper.createArrayNode().also { array -> forEach { array.add(it.withoutCacheMarkers()) } }
                }

                else -> {
                    this
                }
            }

        val paths =
            mapOf(
                AiApiType.OpenAI to ProviderStubServer.OPENAI_PATH,
                AiApiType.Anthropic to ProviderStubServer.ANTHROPIC_PATH,
            )

        for (apiType in listOf(AiApiType.OpenAI, AiApiType.Anthropic)) {
            for (usageTracking in listOf(true, false)) {
                val loop = if (usageTracking) "AgentOS tool loop" else "Spring AI tool loop"
                val path = paths.getValue(apiType)
                val answer = if (apiType == AiApiType.Anthropic) ::anthropic else ::openAi
                // Only the last call of a response runs there, see the class comment.
                val onlyLastCallRuns = apiType == AiApiType.Anthropic && !usageTracking

                fun agent(maxToolRounds: Int? = null) =
                    AgentSimple(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        name = "Builder",
                        chatClient = chatClient(apiType, usageTracking, maxToolRounds),
                        tools = listOf(readFile, editFiles),
                        llmProvider = "stub",
                        llmModel = "m",
                    )

                "$apiType, $loop: a call to an undeclared tool fails, the model reads why and the run goes on" {
                    stub.enqueueSse(path, answer("", arrayOf(Call("call_a", "GH_PLACEHOLDER", "{}"))))
                    stub.enqueueSse(path, answer("Done.", emptyArray()))

                    val events = agent().run(listOf(userMessage("Open the PR"))) { true }.toList()

                    withClue("events:\n${events.describe()}") {
                        events.filterIsInstance<WarnEvent>().shouldBeEmpty()
                        events.filterIsInstance<ToolRequestEvent>().single().toolName shouldBe "GH_PLACEHOLDER"
                        val response = events.filterIsInstance<ToolResponseEvent>().single()
                        response.success shouldBe false
                        response.text() shouldBe UnknownToolCallback.message("GH_PLACEHOLDER")
                        val bodies = stub.requestBodies(path)
                        bodies shouldHaveSize 2
                        mapper.readTree(bodies[1]).toolResults() shouldBe mapOf("call_a" to response.text())
                        events.answer() shouldBe "Done."
                    }
                }

                "$apiType, $loop: an undeclared tool with a name a provider refuses is answered, not recorded" {
                    stub.enqueueSse(path, answer("", arrayOf(Call("call_a", "multi_tool_use.parallel", "{}"))))
                    stub.enqueueSse(path, answer("Done.", emptyArray()))

                    val events = agent().run(listOf(userMessage("Read both files"))) { true }.toList()

                    withClue("events:\n${events.describe()}") {
                        events.filterIsInstance<WarnEvent>().shouldBeEmpty()
                        events.filterIsInstance<ToolRequestEvent>().shouldBeEmpty()
                        events.filterIsInstance<ToolResponseEvent>().shouldBeEmpty()
                        mapper.readTree(stub.requestBodies(path)[1]).toolResults() shouldBe
                            mapOf("call_a" to UnknownToolCallback.message("multi_tool_use.parallel"))
                        events.answer() shouldBe "Done."
                    }
                }

                "$apiType, $loop: next to a declared call, an undeclared one names the close declared tools" {
                    stub.enqueueSse(
                        path,
                        answer(
                            "Let me look.",
                            arrayOf(
                                Call("call_a", "repo__readFile", """{"filePath":"a"}"""),
                                Call("call_b", "FILES__readFile", """{"filePath":"b"}"""),
                            ),
                        ),
                    )
                    stub.enqueueSse(path, answer("Done.", emptyArray()))

                    val events = agent().run(listOf(userMessage("Read a and b"))) { true }.toList()

                    val unknownResult = UnknownToolCallback.message("FILES__readFile", listOf("repo__readFile"))
                    val expectedResults =
                        if (onlyLastCallRuns) {
                            mapOf("call_b" to unknownResult)
                        } else {
                            mapOf("call_a" to "file content", "call_b" to unknownResult)
                        }
                    withClue("events:\n${events.describe()}") {
                        events.filterIsInstance<WarnEvent>().shouldBeEmpty()
                        readFileRuns.get() shouldBe if (onlyLastCallRuns) 0 else 1
                        events.filterIsInstance<ToolResponseEvent>().associate { it.toolName to it.text() } shouldBe
                            expectedResults.mapKeys { (id, _) -> if (id == "call_a") "repo__readFile" else "FILES__readFile" }
                        mapper.readTree(stub.requestBodies(path)[1]).toolResults() shouldBe expectedResults
                        // The agent's message is the whole stream of the run.
                        events.answer() shouldBe "Let me look.Done."
                    }
                }

                "$apiType, $loop: the next turn starts with the exact request that ended the turn of the failed call" {
                    val calls =
                        arrayOf(
                            Call("call_a", "repo__readFile", """{"filePath":"a"}"""),
                            Call("call_b", "FILES__fetch", """{"url":"https://example.com"}"""),
                        )
                    stub.enqueueSse(path, answer("Let me look.", calls))
                    stub.enqueueSse(path, answer("Done.", emptyArray()))
                    stub.enqueueSse(path, answer("Next done.", emptyArray()))

                    val agent = agent()
                    val firstTurn = userMessage("Read a and fetch the page")
                    val stored =
                        agent
                            .run(listOf(firstTurn)) { true }
                            .toList()
                            .filter { it is ToolRequestEvent || it is ToolResponseEvent || it is MessageEvent }
                    agent.run(listOf(firstTurn) + stored + userMessage("And now?")) { true }.toList()

                    val bodies = stub.requestBodies(path).map { mapper.readTree(it).withoutCacheMarkers() }
                    bodies shouldHaveSize 3
                    val previous = bodies[1].get("messages").toList()
                    val next = bodies[2].get("messages").toList()
                    withClue("first turn ended with:\n$previous\nsecond turn started with:\n$next") {
                        next.take(previous.size) shouldBe previous
                        next shouldHaveSize previous.size + 2
                    }
                }

                "$apiType, $loop: an array sent as JSON text reaches the tool parsed, the request keeps it as sent" {
                    val stringified = """{"edits":"[{\"operation\":\"write\",\"path\":\"a.txt\",\"content\":\"x\"}]"}"""
                    stub.enqueueSse(path, answer("", arrayOf(Call("call_a", "case-exchange__editFiles", stringified))))
                    stub.enqueueSse(path, answer("Done.", emptyArray()))

                    val events = agent().run(listOf(userMessage("Write a.txt"))) { true }.toList()

                    withClue("events:\n${events.describe()}") {
                        events.filterIsInstance<ToolRequestEvent>().single().args shouldBe stringified
                        val response = events.filterIsInstance<ToolResponseEvent>().single()
                        response.success shouldBe true
                        response.text() shouldBe "edited [a.txt]"
                        stub.requestBodies(path) shouldHaveSize 2
                        events.answer() shouldBe "Done."
                    }
                }

                if (usageTracking) {
                    "$apiType, $loop: a model that keeps calling an undeclared tool stops at the tool round limit" {
                        repeat(3) { round ->
                            stub.enqueueSse(path, answer("", arrayOf(Call("call_$round", "GH_PLACEHOLDER", "{}"))))
                        }
                        stub.enqueueSse(path, answer("GH_PLACEHOLDER does not exist, I stopped.", emptyArray()))

                        val events = agent(maxToolRounds = 2).run(listOf(userMessage("Open the PR"))) { true }.toList()

                        withClue("events:\n${events.describe()}") {
                            events.filterIsInstance<ToolResponseEvent>().map { it.success } shouldBe listOf(false, false)
                            stub.requestBodies(path) shouldHaveSize 4
                            events.answer() shouldBe "GH_PLACEHOLDER does not exist, I stopped."
                            (events.last() as AgentFinishedEvent).maxIterationsReached shouldBe 2
                        }
                    }
                }
            }
        }
    })

private data class EditFilesInput(
    val edits: List<EditFilesEdit> = emptyList(),
)

private data class EditFilesEdit(
    val operation: String,
    val path: String,
    val content: String? = null,
)
