package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.caseEvent.CONTEXT_RESET_METADATA_KEY
import io.whozoss.agentos.caseEvent.ContextResetKind
import io.whozoss.agentos.chat.AnthropicProperties
import io.whozoss.agentos.chat.ChatClientProvider
import io.whozoss.agentos.chat.ChatModelFactory
import io.whozoss.agentos.chat.ProviderStubServer
import io.whozoss.agentos.chat.ThinkingGuard
import io.whozoss.agentos.chat.UsageAccumulator
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.TextChunkEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * The thinking Claude gets back over the turns of a case, on the Messages API. [ThinkingGuard] plays Anthropic, which
 * refuses a thinking block when anything before it is not what it was produced after. The agent runs on the real chat
 * client, and each turn on the events the previous ones emitted.
 */
class AgentSimpleThinkingWireSpec :
    StringSpec({
        timeout = 60_000

        val stub = ProviderStubServer().also { it.start() }
        val path = ProviderStubServer.ANTHROPIC_PATH
        val mapper = ObjectMapper()

        var duringTool = {}

        // One for a whole case, like the one of the service.
        lateinit var factory: ChatModelFactory

        afterSpec { stub.stop() }
        beforeTest {
            stub.reset()
            factory =
                ChatModelFactory(
                    ObservationRegistry.NOOP,
                    AnthropicProperties(promptCachingEnabled = true),
                    UsageConfigProperties(enabled = true),
                    isRequestyBaseUrl = { true },
                )
            stub.thinkingGuard = ThinkingGuard()
            duringTool = {}
        }

        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val agentId = UUID.randomUUID()

        // The inbox of the last agent made: a run closes its own.
        lateinit var inbox: SteeringInbox

        fun message(
            text: String,
            context: Map<String, Any?>? = null,
            startsAgentTurn: Boolean = true,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            actor = Actor("user", "User", ActorRole.USER),
            content = listOf(MessageContent.Text(text)),
            sessionContext = context,
            startsAgentTurn = startsAgentTurn,
        )

        fun tool(
            toolName: String,
            metadata: Map<String, Any> = emptyMap(),
        ) = object : StandardTool<Nothing> {
            override val name = toolName
            override val description = "A tool"
            override val inputSchema = """{"type":"object","properties":{"path":{"type":"string"}}}"""
            override val version = "1"
            override val paramType: Class<Nothing>? = null

            override suspend fun execute(
                input: Nothing?,
                context: ToolContext,
            ) = ToolExecutionResult.success("done", metadata).also { duringTool() }
        }

        val tools = listOf(tool("FILES__read"), tool("CASE__reset", mapOf(CONTEXT_RESET_METADATA_KEY to ContextResetKind.CLEAR.name)))

        fun agent(
            systemPrompt: String = "You develop this repository.",
            usageTracking: Boolean = true,
            apiType: AiApiType = AiApiType.OpenAI,
        ): AgentSimple {
            inbox = SteeringInbox(UUID.randomUUID())
            val providerId = UUID.randomUUID()
            val chatClient =
                ChatClientProvider(factory, usageConfig = UsageConfigProperties(enabled = usageTracking)).getChatClient(
                    AiModel(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        aiProviderId = providerId,
                        apiModelName = "policy/claude-haiku",
                        reasoningEffort = ReasoningEffort.HIGH,
                    ),
                    AiProvider(
                        metadata = EntityMetadata(id = providerId),
                        namespaceId = namespaceId,
                        name = "stub",
                        apiType = apiType,
                        baseUrl = stub.baseUrl,
                        apiKey = "sk-test",
                    ),
                    caseId = caseId.toString(),
                    accumulator = if (usageTracking) UsageAccumulator() else null,
                )
            return AgentSimple(
                metadata = EntityMetadata(id = agentId),
                name = "dev",
                chatClient = chatClient,
                tools = tools,
                systemPrompt = systemPrompt,
                llmProvider = "stub",
                llmModel = "policy/claude-haiku",
                steeringInbox = inbox,
            )
        }

        fun thinking(signature: String) = """{"type":"thinking","thinking":"","signature":""}""" to """{"type":"signature_delta","signature":"$signature"}"""

        fun text(text: String) = """{"type":"text","text":""}""" to """{"type":"text_delta","text":"$text"}"""

        fun call(
            id: String,
            tool: String = "FILES__read",
        ) = """{"type":"tool_use","id":"$id","name":"$tool","input":{}}""" to """{"type":"input_json_delta","partial_json":"{\"path\":\"$id\"}"}"""

        /** Queues one streamed answer made of [blocks]: what starts each block, and its delta. */
        fun answer(vararg blocks: Pair<String, String>) {
            val stopReason = if (blocks.any { "tool_use" in it.first }) "tool_use" else "end_turn"
            val events =
                listOf(
                    """{"type":"message_start","message":{"id":"${UUID.randomUUID()}","type":"message","role":"assistant","model":"m","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":1}}}""",
                ) +
                    blocks.flatMapIndexed { index, (start, delta) ->
                        listOf(
                            """{"type":"content_block_start","index":$index,"content_block":$start}""",
                            """{"type":"content_block_delta","index":$index,"delta":$delta}""",
                            """{"type":"content_block_stop","index":$index}""",
                        )
                    } +
                    """{"type":"message_delta","delta":{"stop_reason":"$stopReason","stop_sequence":null},"usage":{"output_tokens":2}}""" +
                    """{"type":"message_stop"}"""
            stub.enqueueSse(path, events.joinToString("") { "event: ${mapper.readTree(it).path("type").asString()}\ndata: $it\n\n" })
        }

        /** Adds to this case the message of the user and what the agent emits in answer to it. */
        suspend fun MutableList<CaseEvent>.turn(
            text: String,
            agent: AgentSimple = agent(),
            context: Map<String, Any?>? = null,
            onEvent: (CaseEvent) -> Unit = {},
        ) {
            add(message(text, context))
            addAll(agent.run(toList()) { true }.onEach(onEvent).toList())
            // A case is read again in this order.
            sortBy { it.timestamp }
        }

        fun requests(): List<JsonNode> = stub.requestBodies(path).map(mapper::readTree)

        /** The messages of a request, all with blocks and without the cache markers, which are not content. */
        fun JsonNode.messages(): List<JsonNode> =
            path("messages").values().map { message ->
                val content = message.path("content")
                val blocks =
                    when {
                        content.isString -> listOf(mapOf("type" to "text", "text" to content.asString()))
                        else -> content.values().map { block -> (block as ObjectNode).deepCopy().also { it.remove("cache_control") } }
                    }
                mapper.valueToTree(mapOf("role" to message.path("role").asString(), "content" to blocks))
            }

        /** What Claude gets back of its answers, block by block: a signature, a call id or a text. */
        fun JsonNode.replayed(): List<String> =
            messages().filter { it.path("role").asString() == "assistant" }.flatMap { message ->
                message.path("content").values().map { block -> listOf("signature", "id", "text").firstNotNullOf { block.get(it)?.asString() } }
            }

        listOf(true, false).forEach { usageTracking ->
            val loop = if (usageTracking) "the AgentOS tool loop" else "the Spring AI tool loop"
            "$loop: with another session context on each message, every request repeats the previous one and no thinking is refused" {
                val case = mutableListOf<CaseEvent>()
                (1..3).forEach { turn ->
                    answer(thinking("sig-$turn"), text("I look."), call("toolu_$turn"))
                    answer(thinking("sig-$turn-end"), text("Answer $turn."))
                    case.turn("Question $turn", agent(usageTracking = usageTracking), mapOf("page" to "page-$turn"))
                }

                val requests = requests()
                requests.size shouldBe 6
                requests.map { it.messages() }.zipWithNext().forEach { (previous, next) -> next.take(previous.size) shouldBe previous }
                requests.last().replayed() shouldBe
                    listOf("sig-1", "I look.", "toolu_1", "Answer 1.", "sig-2", "I look.", "toolu_2", "Answer 2.", "sig-3", "I look.", "toolu_3")
            }
        }

        listOf(true, false).forEach { usageTracking ->
            val loop = if (usageTracking) "the AgentOS tool loop" else "the Spring AI tool loop"
            "$loop: messages sent during a round and during the answer follow them, and the next turn repeats what Claude saw" {
                val case = mutableListOf<CaseEvent>()
                var calls = 0
                // During the first of the two calls of the second round.
                duringTool = { if (++calls == 2) inbox.offer(message("Also b", startsAgentTurn = false)) }
                answer(thinking("sig-1"), text("One."), call("toolu_1"))
                answer(thinking("sig-2"), text("Two."), call("toolu_2"), call("toolu_3"))
                answer(thinking("sig-3"), text("Three."), call("toolu_4"))
                answer(thinking("sig-4"), text("Answer."))
                answer(thinking("sig-5"), call("toolu_5"))
                answer(thinking("sig-6"), text("Answer again."))
                case.turn("Question 1", agent(usageTracking = usageTracking)) {
                    if ((it as? TextChunkEvent)?.chunk == "Answer.") inbox.offer(message("Also c", startsAgentTurn = false))
                }
                answer(text("Bye."))
                case.turn("Question 2", agent(usageTracking = usageTracking))

                val requests = requests().map { it.messages() }
                requests.size shouldBe 7
                requests.zipWithNext().forEach { (previous, next) -> next.take(previous.size) shouldBe previous }
                requests.last().joinToString("\n") { message ->
                    message.path("content").values().joinToString(" ", "${message.path("role").asString()}: ") { block ->
                        listOf("signature", "id", "tool_use_id", "text").firstNotNullOf { block.get(it)?.asString() }
                    }
                } shouldBe
                    """
                    user: <user name="User">Question 1</user>
                    assistant: sig-1 One. toolu_1
                    user: toolu_1
                    assistant: sig-2 Two. toolu_2 toolu_3
                    user: toolu_2 toolu_3
                    user: <user name="User">Also b</user>
                    assistant: sig-3 Three. toolu_4
                    user: toolu_4
                    assistant: Answer.
                    user: <user name="User">Also c</user>
                    assistant: sig-5 toolu_5
                    user: toolu_5
                    assistant: Answer again.
                    user: <user name="User">Question 2</user>
                    """.trimIndent()
            }
        }

        "the thinking of the turns that a context reset cut, its own turn included, is not sent back" {
            val case = mutableListOf<CaseEvent>()
            answer(thinking("sig-1"), call("toolu_1"))
            answer(text("Answer 1."))
            case.turn("Question 1")
            answer(thinking("sig-2"), call("toolu_2", "CASE__reset"))
            answer(thinking("sig-3"), call("toolu_3"))
            answer(text("Answer 2."))
            case.turn("Start again")
            (4..5).forEach { turn ->
                answer(thinking("sig-$turn"), call("toolu_$turn"))
                answer(text("Answer."))
                case.turn("Question $turn")
            }

            requests().size shouldBe 9
            requests().last().replayed() shouldBe
                listOf("toolu_2", "toolu_3", "Answer 2.", "sig-4", "toolu_4", "Answer.", "sig-5", "toolu_5")
        }

        mapOf(
            "a context reset" to arrayOf(thinking("sig-1"), call("toolu_1", "CASE__reset")),
            "thinking between two calls" to arrayOf(thinking("sig-1"), call("toolu_1"), thinking("sig-2"), call("toolu_2")),
        ).forEach { (name, round) ->
            "no thinking is refused when a message follows the answer of a run with $name" {
                val case = mutableListOf<CaseEvent>()
                answer(thinking("sig-0"), call("toolu_0"))
                answer(text("Answer 0."))
                case.turn("Question 0")
                answer(*round)
                answer(text("Answer."))
                answer(thinking("sig-3"), call("toolu_3"))
                answer(thinking("sig-4"), call("toolu_4"))
                answer(text("Answer again."))
                case.turn("Question 1") {
                    if ((it as? TextChunkEvent)?.chunk == "Answer.") inbox.offer(message("Also b", startsAgentTurn = false))
                }
                answer(thinking("sig-5"), call("toolu_5"))
                answer(text("Bye."))
                case.turn("Question 2")

                // A refused request would be one more.
                requests().size shouldBe 2 + 5 + 2
            }
        }

        "thinking between two calls goes back in its order within the run, and is left out of the next turns with all that precedes it" {
            val case = mutableListOf<CaseEvent>()
            answer(thinking("sig-1"), call("toolu_1"))
            answer(thinking("sig-2"), call("toolu_2"), thinking("sig-3"), call("toolu_3"))
            answer(thinking("sig-4"), call("toolu_4"))
            answer(text("Answer 1."))
            case.turn("Question 1")
            answer(text("Answer 2."))
            case.turn("Question 2")

            requests().size shouldBe 5
            requests()[3].replayed() shouldBe
                listOf("sig-1", "toolu_1", "sig-2", "toolu_2", "sig-3", "toolu_3", "sig-4", "toolu_4")
            requests().last().replayed() shouldBe
                listOf("toolu_1", "toolu_2", "toolu_3", "sig-4", "toolu_4", "Answer 1.")
        }

        listOf(AiApiType.OpenAI, AiApiType.Anthropic).forEach { apiType ->
            "a provider of type $apiType: thinking refused once is never sent again, and the thinking that follows the refusal is" {
                val case = mutableListOf<CaseEvent>()
                answer(thinking("sig-1"), call("toolu_1"))
                answer(text("Answer 1."))
                case.turn("Question 1", agent(apiType = apiType))
                (2..3).forEach { turn ->
                    answer(thinking("sig-$turn"), call("toolu_$turn"))
                    answer(text("Answer $turn."))
                    case.turn("Question $turn", agent("You now develop another repository.", apiType = apiType))
                }

                // The first turn, then the refused request, then the two last turns.
                requests().size shouldBe 2 + 1 + 4
                requests()[2].replayed() shouldBe listOf("sig-1", "toolu_1", "Answer 1.")
                requests().last().replayed() shouldBe
                    listOf("toolu_1", "Answer 1.", "sig-2", "toolu_2", "Answer 2.", "sig-3", "toolu_3")
            }
        }
    })
