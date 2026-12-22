package io.whozoss.agentos.agent.advanced

import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentAdvancedContext
import io.whozoss.agentos.agent.ConfirmationManager
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.IntentionGeneratedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.tool.ConfirmationMode
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.withContext
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.metadata.ChatGenerationMetadata
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import reactor.core.publisher.Flux

/**
 * Builds the state a single [AgentStep] is tested on: a run whose history holds [history]
 * (previous turns) followed by [turn] (events already recorded in the current turn), and the
 * list of what the step publishes from there on.
 */
internal class StepFixture(
    val namespaceId: UUID = UUID.randomUUID(),
    val caseId: UUID = UUID.randomUUID(),
    val agentId: UUID = UUID.randomUUID(),
) {
    /** Everything the step emitted or recorded, in order. */
    val emitted = mutableListOf<CaseEvent>()

    private val agent =
        mockk<Agent> {
            every { id } returns agentId
            every { name } returns "TestAgent"
            every { llmProvider } returns "test-provider"
            every { llmModel } returns "test-model"
        }

    suspend fun run(
        history: List<CaseEvent> = listOf(userMessage("Hello, can you help me?")),
        turn: List<CaseEvent> = emptyList(),
        shouldContinue: () -> Boolean = { true },
    ): AgentRun {
        val run = AgentRun(agent, namespaceId, caseId, history, shouldContinue, FlowCollector { emitted += it })
        turn.forEach { run.record(it) }
        emitted.clear()
        return run
    }

    inline fun <reified T : CaseEvent> emittedOf(): List<T> = emitted.filterIsInstance<T>()

    fun agentTexts(): List<String> =
        emittedOf<MessageEvent>()
            .filter { it.actor.role == ActorRole.AGENT }
            .map { (it.content.first() as MessageContent.Text).content }

    fun userMessage(
        text: String,
        sessionContext: Map<String, Any?>? = null,
    ) = MessageEvent(
        namespaceId = namespaceId,
        caseId = caseId,
        actor = Actor("user1", "User One", ActorRole.USER),
        content = listOf(MessageContent.Text(text)),
        sessionContext = sessionContext,
    )

    fun agentMessage(text: String) =
        MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            actor = Actor("agent1", "Astra", ActorRole.AGENT),
            content = listOf(MessageContent.Text(text)),
        )

    fun intention(
        toolName: String,
        text: String = "Calling $toolName.",
    ) = IntentionGeneratedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, intention = text, toolName = toolName)

    fun request(
        toolName: String,
        args: String? = "{}",
        id: String = "req-${UUID.randomUUID()}",
    ) = ToolRequestEvent(namespaceId = namespaceId, caseId = caseId, toolRequestId = id, toolName = toolName, args = args)

    fun response(
        toolName: String,
        id: String,
        text: String = "ok",
        success: Boolean = true,
    ) = ToolResponseEvent(
        namespaceId = namespaceId,
        caseId = caseId,
        toolRequestId = id,
        toolName = toolName,
        output = MessageContent.Text(text),
        success = success,
    )

    /** A request and its response, as a tool call of the turn leaves them in the history. */
    fun call(
        toolName: String,
        args: String,
        id: String = "req-${UUID.randomUUID()}",
        text: String = "ok",
        success: Boolean = true,
    ) = listOf(request(toolName, args, id), response(toolName, id, text, success))

    fun context(
        chatClient: ChatClient = mockk(relaxed = true),
        tools: List<StandardTool<*>> = emptyList(),
        confirmationManager: ConfirmationManager = mockk(relaxed = true),
    ) = AgentAdvancedContext(
        chatClient = chatClient,
        tools = tools,
        instructions = null,
        agentId = agentId,
        confirmationManager = confirmationManager,
    )

    fun toolInvoker(caseEvents: () -> List<CaseEvent> = { emptyList() }) = ToolInvoker("TestAgent", null, null, caseEvents, null)

    fun confirmation(
        confirmationManager: ConfirmationManager = mockk(relaxed = true),
        tools: List<StandardTool<*>> = emptyList(),
        caseEvents: () -> List<CaseEvent> = { emptyList() },
    ) = ToolConfirmation("TestAgent", context(tools = tools, confirmationManager = confirmationManager), toolInvoker(caseEvents), UserFacingGuidelines(mockk(relaxed = true)), null)

    /** One [ToolStep] for [tool], wired as [io.whozoss.agentos.agent.AgentAdvanced] wires it. */
    fun toolStep(
        tool: StandardTool<*>,
        chatClient: ChatClient = mockk(relaxed = true),
        confirmationManager: ConfirmationManager = mockk(relaxed = true),
        caseEvents: () -> List<CaseEvent> = { emptyList() },
    ): ToolStep {
        val context = context(chatClient, listOf(tool), confirmationManager)
        val invoker = toolInvoker(caseEvents)
        val guidelines = UserFacingGuidelines(mockk(relaxed = true))
        return ToolStep(
            tool,
            ToolConfirmation("TestAgent", context, invoker, guidelines, null),
            ParameterGenerator("TestAgent", context, ObjectMapper(), invoker, null),
            invoker,
        )
    }

    /** The tool steps of an agent with [tools], then the safety net, as one step. */
    fun toolSteps(
        tools: List<StandardTool<*>>,
        chatClient: ChatClient = mockk(relaxed = true),
        confirmationManager: ConfirmationManager = mockk(relaxed = true),
    ): AgentStep {
        val steps =
            tools.map { toolStep(it, chatClient, confirmationManager) } + UnknownToolStep(confirmation(confirmationManager, tools))
        return object : AgentStep {
            override val name = "tools"

            override suspend fun apply(run: AgentRun) =
                steps.firstNotNullOfOrNull { op -> op.apply(run).takeIf { it != StepResult.NotApplicable } }
                    ?: StepResult.NotApplicable
        }
    }
}

/** A chat client whose blocking calls answer [contents], one per call (the last one repeats). */
internal fun chatClientAnswering(vararg contents: String?): ChatClient {
    val chatClient = mockk<ChatClient>(relaxed = true)
    every { chatClient.prompt(any<Prompt>()).call().content() } returnsMany contents.toList()
    return chatClient
}

/**
 * Test-only confirmation-aware tool that mimics the shape of RemoveFileTool. Deletes a
 * file path under [rootDir] when invoked. The orchestrator calls `executeWithJson`
 * (default impl parses then delegates to `execute`) for both standard and post-
 * confirmation paths.
 */
internal class TestRemoveTool(
    private val rootDir: java.nio.file.Path,
    override val name: String = "FILES__remove",
    private val forcedMode: ConfirmationMode = ConfirmationMode.EVERY_TIME,
) : StandardTool<TestRemoveTool.Input> {
    data class Input(
        val path: String? = null,
    )

    override val description: String = "Remove a file"
    override val inputSchema: String = """{"type":"object","properties":{"path":{"type":"string"}}}"""
    override val version: String = "1.0.0"
    override val paramType: Class<Input> = Input::class.java

    override suspend fun execute(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult {
        val path = input?.path?.takeIf { it.isNotBlank() } ?: return ToolExecutionResult.error("Error: path required")
        val resolved = rootDir.resolve(path)
        if (Files.isDirectory(resolved)) return ToolExecutionResult.error("Error: Cannot remove directories: $path")
        withContext(Dispatchers.IO) {
            Files.deleteIfExists(resolved)
        }
        return ToolExecutionResult.success("File $path deleted successfully")
    }

    override suspend fun getConfirmationMode(argsJson: String?, context: ToolContext?) = forcedMode

    override fun getConfirmationInstructions(): String = "Be strict: explicit confirmation only after the assistant's question."

    // The orchestrator invokes executeWithJson (parses JSON then calls execute) for the
    // post-confirmation path. onRejected: default returns "Action cancelled.".
}

/**
 * Creates a Flux<ChatResponse> from text chunks, suitable for mocking .chatResponse().
 * The last chunk carries finishReason="stop"; earlier chunks have null finishReason.
 */
fun chatResponseFlux(vararg chunks: String): Flux<ChatResponse> =
    Flux.fromIterable(
        chunks.mapIndexed { index, text ->
            val isLast = index == chunks.size - 1
            val metadata =
                if (isLast) {
                    ChatGenerationMetadata.builder().finishReason("stop").build()
                } else {
                    ChatGenerationMetadata.NULL
                }
            ChatResponse(listOf(Generation(AssistantMessage(text), metadata)))
        },
    )
