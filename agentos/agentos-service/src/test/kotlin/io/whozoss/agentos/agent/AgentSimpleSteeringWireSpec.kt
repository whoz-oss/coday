package io.whozoss.agentos.agent

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.chat.AnthropicProperties
import io.whozoss.agentos.chat.ChatClientProvider
import io.whozoss.agentos.chat.ChatModelFactory
import io.whozoss.agentos.chat.ProviderStubServer
import io.whozoss.agentos.chat.RequestyPromptCacheProperties
import io.whozoss.agentos.chat.UsageAccumulator
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.TransientCaseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * What leaves AgentOS when the user steers a run (issue #1785), with real chat clients ([ChatModelFactory] +
 * [ChatClientProvider]) talking to the loopback [ProviderStubServer], which plays the model. The request that follows
 * the message must start with the exact previous request and end with what was added to the conversation, and the
 * next turn, rebuilt from the recorded events sorted as Neo4j sorts them, must start with the exact last request of
 * the steered turn: the provider reads the prefix it cached instead of writing it again. No API key is involved.
 */
class AgentSimpleSteeringWireSpec :
    StringSpec({
        timeout = 30_000

        val stub = ProviderStubServer().also { it.start() }
        val mapper = ObjectMapper()

        afterSpec { stub.stop() }
        beforeTest { stub.reset() }

        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val agentId = UUID.randomUUID()
        val alice = Actor(UUID.randomUUID().toString(), "Alice", ActorRole.USER)
        val toolName = "repo__readFile"

        /** One streamed OpenAI-compatible response: optional text, then calls to the tool. */
        fun openAi(
            text: String,
            vararg callIds: String,
        ): String {
            fun chunk(choice: String) = """{"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[$choice]}"""
            val events =
                buildList {
                    if (text.isNotEmpty()) {
                        add(chunk("""{"index":0,"delta":{"role":"assistant","content":${mapper.writeValueAsString(text)}},"finish_reason":null}"""))
                    }
                    callIds.forEachIndexed { index, id ->
                        val call = """{"index":$index,"id":"$id","type":"function","function":{"name":"$toolName","arguments":"{}"}}"""
                        add(chunk("""{"index":0,"delta":{"tool_calls":[$call]},"finish_reason":null}"""))
                    }
                    add(chunk("""{"index":0,"delta":{},"finish_reason":"${if (callIds.isEmpty()) "stop" else "tool_calls"}"}"""))
                    add("""{"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12}}""")
                    add("[DONE]")
                }
            return events.joinToString("") { "data: $it\n\n" }
        }

        /** One streamed Anthropic response: optional text, then calls to the tool. */
        fun anthropic(
            text: String,
            vararg callIds: String,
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
                    callIds.forEach { id ->
                        add(
                            "content_block_start" to
                                """{"type":"content_block_start","index":$index,"content_block":{"type":"tool_use","id":"$id","name":"$toolName","input":{}}}""",
                        )
                        add(
                            "content_block_delta" to
                                """{"type":"content_block_delta","index":$index,"delta":{"type":"input_json_delta","partial_json":"{}"}}""",
                        )
                        add("content_block_stop" to """{"type":"content_block_stop","index":$index}""")
                        index++
                    }
                    add(
                        "message_delta" to
                            """{"type":"message_delta","delta":{"stop_reason":"${if (callIds.isEmpty()) "end_turn" else "tool_use"}",""" +
                            """"stop_sequence":null},"usage":{"output_tokens":2}}""",
                    )
                    add("message_stop" to """{"type":"message_stop"}""")
                }
            return events.joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" }
        }

        fun chatClient(
            apiType: AiApiType,
            usageTracking: Boolean,
        ) = run {
            val usageConfig = UsageConfigProperties(enabled = usageTracking)
            val factory =
                ChatModelFactory(
                    ObservationRegistry.NOOP,
                    AnthropicProperties(promptCachingEnabled = true),
                    usageConfig,
                    RequestyPromptCacheProperties(),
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
                    // A Claude model name, so that RequestyPromptCache marks the OpenAI-compatible requests.
                    apiModelName = if (apiType == AiApiType.Anthropic) "claude-sonnet-4-5" else "anthropic/claude-sonnet-4-5",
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

        /** A tool that runs [onFirstCall] (the user sending a message) during its first call. */
        fun readFile(onFirstCall: () -> Unit) =
            object : StandardTool<Nothing> {
                private val calls = AtomicInteger()
                override val name = toolName
                override val description = "Reads a file"
                override val inputSchema = """{"type":"object","properties":{"filePath":{"type":"string"}}}"""
                override val version = "1"
                override val paramType: Class<Nothing>? = null

                override suspend fun execute(
                    input: Nothing?,
                    context: ToolContext,
                ): ToolExecutionResult {
                    if (calls.incrementAndGet() == 1) onFirstCall()
                    return ToolExecutionResult.success("file content")
                }
            }

        fun userMessage(text: String) =
            MessageEvent(
                namespaceId = namespaceId,
                caseId = caseId,
                actor = alice,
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

        /** What a message is made of, in either format: its role, then the kind of each part. */
        fun JsonNode.kind(): String {
            val parts =
                get("content")?.takeIf { it.isArray }?.joinToString(",") { it.path("type").asText() }.orEmpty()
            return "${get("role").asText()}${if (get("tool_calls") != null) "+tool_calls" else ""}[$parts]"
        }

        /** The case log as Neo4j hands it back: what is durable, by timestamp and then id. */
        fun List<CaseEvent>.asStored(): List<CaseEvent> =
            filter { it !is TransientCaseEvent }.sortedWith(compareBy({ it.timestamp }, { it.id.toString() }))

        fun agent(
            apiType: AiApiType,
            usageTracking: Boolean,
            tool: StandardTool<*>,
            inbox: SteeringInbox,
        ) = AgentSimple(
            metadata = EntityMetadata(id = agentId),
            name = "dev",
            chatClient = chatClient(apiType, usageTracking),
            tools = listOf(tool),
            systemPrompt = "You develop this repository.",
            llmProvider = "stub",
            llmModel = "m",
            steeringInbox = inbox,
        )

        val paths =
            mapOf(
                AiApiType.OpenAI to ProviderStubServer.OPENAI_PATH,
                AiApiType.Anthropic to ProviderStubServer.ANTHROPIC_PATH,
            )

        for (apiType in listOf(AiApiType.OpenAI, AiApiType.Anthropic)) {
            val path = paths.getValue(apiType)
            val answer = if (apiType == AiApiType.Anthropic) ::anthropic else ::openAi

            "$apiType, AgentOS tool loop: the request after the message extends the previous one, and the next turn extends that" {
                stub.enqueueSse(path, answer("Let me look.", arrayOf("call_a", "call_b")))
                stub.enqueueSse(path, answer("Done, with b.", emptyArray()))
                stub.enqueueSse(path, answer("Next done.", emptyArray()))
                val inbox = SteeringInbox(UUID.fromString(alice.id))
                val tool = readFile { inbox.offer(SteeringMessage(UUID.randomUUID(), alice, listOf(MessageContent.Text("Also check b")))) }
                val agent = agent(apiType, usageTracking = true, tool, inbox)
                val firstTurn = userMessage("Read the files")

                // The collector takes a moment per event, as the storing of a real run does: timestamps differ.
                val run = agent.run(listOf(firstTurn)) { true }.onEach { delay(2) }.toList()
                val stored = (listOf(firstTurn) + run).asStored()
                agent(apiType, usageTracking = true, tool, SteeringInbox(UUID.fromString(alice.id)))
                    .run(stored + userMessage("And now?")) { true }
                    .toList()

                val bodies = stub.requestBodies(path).map { mapper.readTree(it).withoutCacheMarkers() }
                bodies shouldHaveSize 3
                val (previous, steered, nextTurn) = bodies.map { it.get("messages").toList() }
                withClue("first request:\n$previous\nafter the message:\n$steered") {
                    steered.take(previous.size) shouldBe previous
                    // The round that ran, both calls with their results, then the user's text.
                    steered.drop(previous.size).map { it.kind() } shouldBe
                        when (apiType) {
                            AiApiType.OpenAI -> listOf("assistant+tool_calls[text]", "tool[text]", "tool[text]", "user[text]")
                            else -> listOf("assistant[text,tool_use,tool_use]", "user[tool_result,tool_result]", "user[text]")
                        }
                    steered.last().toString() shouldContain "<user name=\\\"Alice\\\">Also check b</user>"
                    steered.drop(previous.size).toString().also {
                        it shouldContain "call_a"
                        it shouldContain "call_b"
                    }
                }
                withClue("request of the steered turn:\n$steered\nnext turn:\n$nextTurn") {
                    nextTurn.take(steered.size) shouldBe steered
                    nextTurn shouldHaveSize steered.size + 2
                }
                bodies[2].get("tools") shouldBe bodies[1].get("tools")
                bodies[2].get("system") shouldBe bodies[1].get("system")
            }

            "$apiType, Spring AI tool loop: a message waiting when the model ends its answer is added after that answer" {
                stub.enqueueSse(path, answer("Let me look.", arrayOf("call_a", "call_b")))
                stub.enqueueSse(path, answer("Done.", emptyArray()))
                stub.enqueueSse(path, answer("Done, with b.", emptyArray()))
                stub.enqueueSse(path, answer("Next done.", emptyArray()))
                val inbox = SteeringInbox(UUID.fromString(alice.id))
                val tool = readFile { inbox.offer(SteeringMessage(UUID.randomUUID(), alice, listOf(MessageContent.Text("Also check b")))) }
                val agent = agent(apiType, usageTracking = false, tool, inbox)
                val firstTurn = userMessage("Read the files")

                val run = agent.run(listOf(firstTurn)) { true }.onEach { delay(2) }.toList()
                val stored = (listOf(firstTurn) + run).asStored()
                agent(apiType, usageTracking = false, tool, SteeringInbox(UUID.fromString(alice.id)))
                    .run(stored + userMessage("And now?")) { true }
                    .toList()

                val bodies = stub.requestBodies(path).map { mapper.readTree(it).withoutCacheMarkers() }
                bodies shouldHaveSize 4
                val (_, answered, steered, nextTurn) = bodies.map { it.get("messages").toList() }
                withClue("request that ended the answer:\n$answered\nafter the message:\n$steered") {
                    steered.take(answered.size) shouldBe answered
                    steered shouldHaveSize answered.size + 2
                    steered.last().toString() shouldContain "<user name=\\\"Alice\\\">Also check b</user>"
                }
                withClue("steered request:\n$steered\nnext turn:\n$nextTurn") {
                    nextTurn.take(steered.size) shouldBe steered
                    nextTurn shouldHaveSize steered.size + 2
                }
            }
        }
    })
