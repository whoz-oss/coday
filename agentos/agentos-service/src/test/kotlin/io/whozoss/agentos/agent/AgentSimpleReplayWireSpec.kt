package io.whozoss.agentos.agent

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.chat.AnthropicProperties
import io.whozoss.agentos.chat.ChatClientProvider
import io.whozoss.agentos.chat.ChatModelFactory
import io.whozoss.agentos.chat.ProviderStubServer
import io.whozoss.agentos.chat.RequestyMessagesProperties
import io.whozoss.agentos.chat.RequestyPromptCacheProperties
import io.whozoss.agentos.chat.UsageAccumulator
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.flow.toList
import java.util.UUID

/**
 * What leaves AgentOS on the second turn of a case: its request must start with the exact messages of the last
 * request of the first turn, so that the provider reads the prefix it cached instead of writing it again.
 *
 * Real chat clients ([ChatModelFactory] + [ChatClientProvider]) talk to the loopback [ProviderStubServer], which plays
 * the model: two tool rounds, an answer, then the answer of the second turn. Each provider path an agent can take is
 * covered: OpenAI-compatible through Requesty, for Claude models on the Messages API (with their cache markers and
 * the thinking of the model) or on chat completions when it is switched off, and for the others on the Responses API
 * (with the reasoning of the model), and Anthropic, each with the tool loop of AgentOS (usage tracking on) and the one
 * of Spring AI (usage tracking off). No API key is involved.
 */
class AgentSimpleReplayWireSpec :
    StringSpec({
        timeout = 30_000

        val stub = ProviderStubServer().also { it.start() }
        val mapper = ObjectMapper()

        afterSpec { stub.stop() }
        beforeTest { stub.reset() }

        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()

        val tool =
            object : StandardTool<Nothing> {
                override val name = "repo__readFile"
                override val description = "Reads a file"
                override val inputSchema = """{"type":"object","properties":{"filePath":{"type":"string"}}}"""
                override val version = "1"
                override val paramType: Class<Nothing>? = null

                override suspend fun execute(
                    input: Nothing?,
                    context: ToolContext,
                ) = ToolExecutionResult.success("file content")
            }

        data class Call(
            val id: String,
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
                            """{"index":$index,"id":"${call.id}","type":"function","function":{"name":"${tool.name}",""" +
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
                                """"name":"${tool.name}","input":{}}}""",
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

        /**
         * One streamed Responses API answer: optional reasoning (with the encrypted content that is sent back), optional
         * text, then function calls, in the order the API gives them.
         */
        fun responses(
            text: String,
            vararg calls: Call,
            encryptedReasoning: String? = null,
        ): String {
            val items =
                buildList {
                    encryptedReasoning?.let {
                        add(
                            """{"id":"rs_$it","type":"reasoning","status":"completed","encrypted_content":"$it",""" +
                                """"summary":[{"type":"summary_text","text":"Thinking about $it"}]}""",
                        )
                    }
                    if (text.isNotEmpty()) {
                        add(
                            """{"id":"msg_1","type":"message","role":"assistant","status":"completed",""" +
                                """"content":[{"type":"output_text","text":${mapper.writeValueAsString(text)}}]}""",
                        )
                    }
                    calls.forEach {
                        add(
                            """{"id":"fc_${it.id}","type":"function_call","status":"completed","call_id":"${it.id}",""" +
                                """"name":"${tool.name}","arguments":${mapper.writeValueAsString(it.args)}}""",
                        )
                    }
                }
            val events =
                buildList {
                    add("response.created" to """{"type":"response.created","response":{"id":"resp_1","status":"in_progress","output":[]}}""")
                    items.forEachIndexed { index, item ->
                        if (item.contains(""""type":"message"""")) {
                            add(
                                "response.output_text.delta" to
                                    """{"type":"response.output_text.delta","output_index":$index,"delta":${mapper.writeValueAsString(text)}}""",
                            )
                        }
                        add("response.output_item.done" to """{"type":"response.output_item.done","output_index":$index,"item":$item}""")
                    }
                    add(
                        "response.completed" to
                            """{"type":"response.completed","response":{"id":"resp_1","status":"completed","model":"m",""" +
                            """"output":[${items.joinToString(",")}],""" +
                            """"usage":{"input_tokens":10,"output_tokens":2,"total_tokens":12}}}""",
                    )
                }
            return events.joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" }
        }

        /**
         * One streamed Messages API answer: optional thinking (with the signature that is sent back), optional text, then
         * tool uses, in the order the API gives them.
         */
        fun messages(
            text: String,
            vararg calls: Call,
            signature: String? = null,
        ): String {
            val events =
                buildList {
                    add(
                        "message_start" to
                            """{"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"m","content":[],""" +
                            """"usage":{"input_tokens":10,"cache_creation_input_tokens":0,"cache_read_input_tokens":0,"output_tokens":1}}}""",
                    )
                    var index = 0
                    fun block(
                        start: String,
                        delta: String,
                    ) {
                        add("content_block_start" to """{"type":"content_block_start","index":$index,"content_block":$start}""")
                        add("content_block_delta" to """{"type":"content_block_delta","index":$index,"delta":$delta}""")
                        add("content_block_stop" to """{"type":"content_block_stop","index":$index}""")
                        index++
                    }
                    signature?.let {
                        block("""{"type":"thinking","thinking":""}""", """{"type":"signature_delta","signature":"$it"}""")
                    }
                    if (text.isNotEmpty()) {
                        block("""{"type":"text","text":""}""", """{"type":"text_delta","text":${mapper.writeValueAsString(text)}}""")
                    }
                    calls.forEach {
                        block(
                            """{"type":"tool_use","id":"${it.id}","name":"${tool.name}"}""",
                            """{"type":"input_json_delta","partial_json":${mapper.writeValueAsString(it.args)}}""",
                        )
                    }
                    add(
                        "message_delta" to
                            """{"type":"message_delta","delta":{"stop_reason":"${if (calls.isEmpty()) "end_turn" else "tool_use"}"},""" +
                            """"usage":{"input_tokens":10,"cache_creation_input_tokens":0,"cache_read_input_tokens":0,"output_tokens":2}}""",
                    )
                    add("message_stop" to """{"type":"message_stop"}""")
                }
            return events.joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" }
        }

        fun chatClient(
            apiType: AiApiType,
            usageTracking: Boolean,
            modelName: String? = null,
            messagesApi: Boolean = false,
        ) = run {
            val usageConfig = UsageConfigProperties(enabled = usageTracking)
            val factory =
                ChatModelFactory(
                    ObservationRegistry.NOOP,
                    AnthropicProperties(promptCachingEnabled = true),
                    usageConfig,
                    RequestyPromptCacheProperties(),
                    requestyMessages = RequestyMessagesProperties(enabled = messagesApi),
                    // The stub stands in for Requesty, so the cache markers of RequestyPromptCache are sent.
                    isRequestyBaseUrl = { true },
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
                    // A Claude model name: RequestyPromptCache marks its requests, on chat completions unless messagesApi.
                    apiModelName =
                        modelName ?: if (apiType == AiApiType.Anthropic) "claude-sonnet-4-5" else "anthropic/claude-sonnet-4-5",
                    maxCompletionTokens = 1024,
                )
            ChatClientProvider(factory, usageConfig = usageConfig).getChatClient(
                model,
                provider,
                caseId = caseId.toString(),
                accumulator = if (usageTracking) UsageAccumulator() else null,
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

        /**
         * The request as the provider caches it: the cache markers move to the newest message on every request and
         * are not content, and a text given as a string or as a single text part is the same text.
         */
        fun JsonNode.withoutCacheMarkers(): JsonNode =
            when (this) {
                is ObjectNode -> {
                    val copy = mapper.createObjectNode()
                    fields().forEach { (name, value) ->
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

                else -> this
            }

        val paths =
            mapOf(
                AiApiType.OpenAI to ProviderStubServer.OPENAI_PATH,
                AiApiType.Anthropic to ProviderStubServer.ANTHROPIC_PATH,
            )

        for (apiType in listOf(AiApiType.OpenAI, AiApiType.Anthropic)) {
            for (usageTracking in listOf(true, false)) {
                val loop = if (usageTracking) "the AgentOS tool loop" else "the Spring AI tool loop"
                "$apiType, $loop: the second turn starts with the exact request that ended the first one" {
                    val path = paths.getValue(apiType)
                    val answer = if (apiType == AiApiType.Anthropic) ::anthropic else ::openAi
                    val firstRound = arrayOf(Call("call_a", """{"filePath":"a"}"""), Call("call_b", """{"filePath":"b"}"""))
                    stub.enqueueSse(path, answer("Let me look.", firstRound))
                    stub.enqueueSse(path, answer("", arrayOf(Call("call_c", """{"filePath":"c"}"""))))
                    stub.enqueueSse(path, answer("Done.", emptyArray()))
                    stub.enqueueSse(path, answer("Next done.", emptyArray()))

                    val agent =
                        AgentSimple(
                            metadata = EntityMetadata(id = UUID.randomUUID()),
                            name = "dev",
                            chatClient = chatClient(apiType, usageTracking),
                            tools = listOf(tool),
                            systemPrompt = "You develop this repository.",
                            llmProvider = "stub",
                            llmModel = "m",
                        )
                    val firstTurn = userMessage("Read the three files")
                    val firstRun = agent.run(listOf(firstTurn)) { true }.toList()
                    val stored =
                        firstRun.filter { it is ToolRequestEvent || it is ToolResponseEvent || it is MessageEvent }
                    agent.run(listOf(firstTurn) + stored + userMessage("And now?")) { true }.toList()

                    val bodies = stub.requestBodies(path).map { mapper.readTree(it).withoutCacheMarkers() }
                    bodies shouldHaveSize 4
                    val lastOfFirstTurn = bodies[2]
                    val firstOfSecondTurn = bodies[3]
                    val previous = lastOfFirstTurn.get("messages").toList()
                    val next = firstOfSecondTurn.get("messages").toList()
                    withClue("first turn ended with:\n$previous\nsecond turn started with:\n$next") {
                        next.take(previous.size) shouldBe previous
                        next shouldHaveSize previous.size + 2
                    }
                    firstOfSecondTurn.get("tools") shouldBe lastOfFirstTurn.get("tools")
                    firstOfSecondTurn.get("system") shouldBe lastOfFirstTurn.get("system")
                }
            }
        }

        /** The first turn of a case on the Responses API: two tool rounds, with text, reasoning and two calls in one. */
        fun enqueueResponsesTurn(lastAnswer: String) {
            val path = ProviderStubServer.RESPONSES_PATH
            val firstRound = arrayOf(Call("call_a", """{"filePath":"a"}"""), Call("call_b", """{"filePath":"b"}"""))
            stub.enqueueSse(path, responses("Let me look.", *firstRound, encryptedReasoning = "enc-1"))
            stub.enqueueSse(path, responses("", Call("call_c", """{"filePath":"c"}"""), encryptedReasoning = "enc-2"))
            stub.enqueueSse(path, responses("Done.", encryptedReasoning = "enc-3"))
            stub.enqueueSse(path, responses(lastAnswer))
        }

        fun responsesAgent(
            id: UUID,
            usageTracking: Boolean,
            modelName: String,
        ) = AgentSimple(
            metadata = EntityMetadata(id = id),
            name = "dev",
            chatClient = chatClient(AiApiType.OpenAI, usageTracking, modelName),
            tools = listOf(tool),
            systemPrompt = "You develop this repository.",
            llmProvider = "stub",
            llmModel = "m",
        )

        fun List<JsonNode>.ofType(type: String) = filter { it.path("type").asText() == type }

        for (usageTracking in listOf(true, false)) {
            val loop = if (usageTracking) "the AgentOS tool loop" else "the Spring AI tool loop"
            "Responses API, $loop: the second turn starts with the exact request that ended the first one, reasoning included" {
                enqueueResponsesTurn(lastAnswer = "Next done.")
                val agent = responsesAgent(UUID.randomUUID(), usageTracking, "openai/gpt-5")
                val firstTurn = userMessage("Read the three files")
                val stored =
                    agent
                        .run(listOf(firstTurn)) { true }
                        .toList()
                        .filter { it is ToolRequestEvent || it is ToolResponseEvent || it is MessageEvent }
                agent.run(listOf(firstTurn) + stored + userMessage("And now?")) { true }.toList()

                val bodies = stub.requestBodies(ProviderStubServer.RESPONSES_PATH).map { mapper.readTree(it) }
                bodies shouldHaveSize 4
                val lastOfFirstTurn = bodies[2]
                val firstOfSecondTurn = bodies[3]
                val previous = lastOfFirstTurn.get("input").toList()
                val next = firstOfSecondTurn.get("input").toList()
                // Guards the comparison below: what the model gave back must be in the request it is compared with.
                previous.ofType("reasoning").map { it.get("encrypted_content").asText() } shouldBe listOf("enc-1", "enc-2")
                previous.ofType("function_call") shouldHaveSize 3
                withClue("first turn ended with:\n$previous\nsecond turn started with:\n$next") {
                    next.take(previous.size) shouldBe previous
                    next shouldHaveSize previous.size + 2
                }
                firstOfSecondTurn.get("instructions") shouldBe lastOfFirstTurn.get("instructions")
                firstOfSecondTurn.get("tools") shouldBe lastOfFirstTurn.get("tools")
            }
        }

        "Responses API: when the case model changed, the next turn sends no reasoning but every call and output" {
            enqueueResponsesTurn(lastAnswer = "Next done.")
            val agentId = UUID.randomUUID()
            val firstTurn = userMessage("Read the three files")
            val stored =
                responsesAgent(agentId, usageTracking = true, modelName = "openai/gpt-5")
                    .run(listOf(firstTurn)) { true }
                    .toList()
                    .filter { it is ToolRequestEvent || it is ToolResponseEvent || it is MessageEvent }
            responsesAgent(agentId, usageTracking = true, modelName = "openai/gpt-5-mini")
                .run(listOf(firstTurn) + stored + userMessage("And now?")) { true }
                .toList()

            val bodies = stub.requestBodies(ProviderStubServer.RESPONSES_PATH).map { mapper.readTree(it) }
            bodies shouldHaveSize 4
            val previous = bodies[2].get("input").toList()
            val next = bodies[3].get("input").toList()
            withClue("second turn started with:\n$next") {
                next.ofType("reasoning") shouldHaveSize 0
                val withoutReasoning = previous.filter { it.path("type").asText() != "reasoning" }
                next.take(withoutReasoning.size) shouldBe withoutReasoning
                next.ofType("function_call").map { it.get("call_id").asText() } shouldBe listOf("call_a", "call_b", "call_c")
                next.ofType("function_call_output").map { it.get("call_id").asText() } shouldBe listOf("call_a", "call_b", "call_c")
            }
        }

        /** The request as it is, with its cache markers, which move to the newest message on every request, removed. */
        fun JsonNode.withoutCacheControl(): JsonNode =
            when (this) {
                is ObjectNode -> {
                    val copy = mapper.createObjectNode()
                    fields().forEach { (name, value) -> if (name != "cache_control") copy.set<JsonNode>(name, value.withoutCacheControl()) }
                    copy
                }

                is ArrayNode -> {
                    mapper.createArrayNode().also { array -> forEach { array.add(it.withoutCacheControl()) } }
                }

                else -> {
                    this
                }
            }

        /** The first turn of a case on the Messages API: two tool rounds, with text, thinking and two calls in one. */
        fun enqueueMessagesTurn(lastAnswer: String) {
            val path = ProviderStubServer.ANTHROPIC_PATH
            val firstRound = arrayOf(Call("call_a", """{"filePath":"a"}"""), Call("call_b", """{"filePath":"b"}"""))
            stub.enqueueSse(path, messages("Let me look.", *firstRound, signature = "sig-1"))
            stub.enqueueSse(path, messages("", Call("call_c", """{"filePath":"c"}"""), signature = "sig-2"))
            stub.enqueueSse(path, messages("Done.", signature = "sig-3"))
            stub.enqueueSse(path, messages(lastAnswer))
        }

        for (usageTracking in listOf(true, false)) {
            val loop = if (usageTracking) "the AgentOS tool loop" else "the Spring AI tool loop"
            "Messages API, $loop: the second turn starts with the exact request that ended the first one, thinking included" {
                enqueueMessagesTurn(lastAnswer = "Next done.")
                val agent =
                    AgentSimple(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        name = "dev",
                        chatClient = chatClient(AiApiType.OpenAI, usageTracking, messagesApi = true),
                        tools = listOf(tool),
                        systemPrompt = "You develop this repository.",
                        llmProvider = "stub",
                        llmModel = "m",
                    )
                val firstTurn = userMessage("Read the three files")
                val stored =
                    agent
                        .run(listOf(firstTurn)) { true }
                        .toList()
                        .filter { it is ToolRequestEvent || it is ToolResponseEvent || it is MessageEvent }
                agent.run(listOf(firstTurn) + stored + userMessage("And now?")) { true }.toList()

                val raw = stub.requestBodies(ProviderStubServer.ANTHROPIC_PATH).map { mapper.readTree(it) }
                raw shouldHaveSize 4
                // The markers are really there, on the system block and on the last block of the last message.
                raw.forEach { body ->
                    body.at("/system/0/cache_control/type").asText() shouldBe "ephemeral"
                    body.get("messages").last().get("content").last().get("cache_control").get("type").asText() shouldBe "ephemeral"
                }
                val bodies = raw.map { it.withoutCacheControl() }
                val lastOfFirstTurn = bodies[2]
                val firstOfSecondTurn = bodies[3]
                val previous = lastOfFirstTurn.get("messages").toList()
                val next = firstOfSecondTurn.get("messages").toList()
                val blocks = previous.flatMap { it.get("content").toList() }
                // Guards the comparison below: what the model gave back must be in the request it is compared with.
                blocks.ofType("thinking").map { it.get("signature").asText() } shouldBe listOf("sig-1", "sig-2")
                blocks.ofType("tool_use") shouldHaveSize 3
                withClue("first turn ended with:\n$previous\nsecond turn started with:\n$next") {
                    next.take(previous.size) shouldBe previous
                    next shouldHaveSize previous.size + 2
                }
                (firstOfSecondTurn as ObjectNode).deepCopy().apply { remove("messages") } shouldBe
                    (lastOfFirstTurn as ObjectNode).deepCopy().apply { remove("messages") }
            }
        }

        /** The ids of the tool calls and tool results a request replays, in either format. */
        fun JsonNode.replayedCallIds(): List<String> =
            get("messages").flatMap { message ->
                message.path("tool_calls").map { it.get("id").asText() } +
                    listOfNotNull(message.path("tool_call_id").takeIf { it.isTextual }?.asText()) +
                    message.path("content").mapNotNull { part ->
                        when (part.path("type").asText()) {
                            "tool_use" -> part.get("id").asText()
                            "tool_result" -> part.get("tool_use_id").asText()
                            else -> null
                        }
                    }
            }

        // The case model can change, and another agent replays the calls: a model of another provider made them.
        val refusedIds =
            mapOf(
                // Kimi served by vLLM: Anthropic refuses a tool_use id outside [a-zA-Z0-9_-].
                AiApiType.Anthropic to "functions.repo__readFile:0",
                // DeepSeek: OpenAI refuses an id over 40 characters.
                AiApiType.OpenAI to "call_0_2b4a85ee-b04a-40ad-a16b-a405caf6e65b",
            )
        for ((apiType, refusedId) in refusedIds) {
            "$apiType: a call id it would refuse, from another provider's model, is replayed under the call's own id" {
                stub.enqueueSse(ProviderStubServer.OPENAI_PATH, openAi("", Call(refusedId, """{"filePath":"a"}""")))
                stub.enqueueSse(ProviderStubServer.OPENAI_PATH, openAi("Done."))
                val path = paths.getValue(apiType)
                val answer = if (apiType == AiApiType.Anthropic) ::anthropic else ::openAi
                stub.enqueueSse(path, answer("Next done.", emptyArray()))

                fun agent(apiType: AiApiType) =
                    AgentSimple(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        name = "dev",
                        chatClient = chatClient(apiType, usageTracking = true),
                        tools = listOf(tool),
                        llmProvider = "stub",
                        llmModel = "m",
                    )
                val firstTurn = userMessage("Read the file")
                val stored =
                    agent(AiApiType.OpenAI)
                        .run(listOf(firstTurn)) { true }
                        .toList()
                        .filter { it is ToolRequestEvent || it is ToolResponseEvent || it is MessageEvent }
                val request = stored.filterIsInstance<ToolRequestEvent>().single()
                request.providerCallId shouldBe refusedId

                agent(apiType).run(listOf(firstTurn) + stored + userMessage("And now?")) { true }.toList()

                val body = mapper.readTree(stub.requestBodies(path).last())
                withClue("request:\n$body") {
                    body.replayedCallIds() shouldBe listOf(request.toolRequestId, request.toolRequestId)
                }
            }
        }
    })
