package io.whozoss.agentos.agent

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.advanced.RepetitionStep
import io.whozoss.agentos.agent.advanced.StepFixture
import io.whozoss.agentos.agent.advanced.TestRemoveTool
import io.whozoss.agentos.agent.advanced.chatClientAnswering
import io.whozoss.agentos.agent.advanced.chatResponseFlux
import io.whozoss.agentos.redirect.RedirectTool
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEvent
import io.whozoss.agentos.sdk.caseEvent.IntentionGeneratedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.TextChunkEvent
import io.whozoss.agentos.sdk.caseEvent.ThinkingEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlinx.coroutines.flow.toList
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.retry.NonTransientAiException

/**
 * End-to-end scenarios of [AgentAdvanced]: one per path through the pipeline. Each step is tested
 * on its own in its spec; these tests guard the assembly, i.e. the order of the steps.
 */
class AgentAdvancedSpec :
    StringSpec({
        timeout = 5000

        val f = StepFixture()

        /** A chat client: blocking calls (parameters, language) answer [parameters], streaming answers [answer]. */
        fun chatClient(
            parameters: String? = "{}",
            vararg answer: String,
        ): ChatClient {
            val chatClient = chatClientAnswering(parameters)
            val stream = mockk<ChatClient.StreamResponseSpec>(relaxed = true)
            every { chatClient.prompt(any<Prompt>()).stream() } returns stream
            every { stream.chatResponse() } returns chatResponseFlux(*answer)
            return chatClient
        }

        /** An intention generator that picks [toolNames] in turn, the last one repeating. */
        fun generatorPicking(vararg toolNames: String): AgentIntentionGenerator {
            val generator = mockk<AgentIntentionGenerator>()
            every { generator.generate(any(), any(), any(), any(), any(), any(), any()) } returnsMany toolNames.map { f.intention(it) }
            return generator
        }

        fun agent(
            context: AgentAdvancedContext,
            generator: AgentIntentionGenerator,
            maxIterations: Int = 5,
        ) = AgentAdvanced(
            metadata = EntityMetadata(id = f.agentId),
            name = "TestAgent",
            context = context,
            intentionGenerator = generator,
            objectMapper = ObjectMapper(),
            maxIterations = maxIterations,
            llmProvider = "test-provider",
            llmModel = "test-model",
        )

        suspend fun AgentAdvanced.runOn(vararg extra: CaseEvent) = run(listOf(f.userMessage("Hello, can you help me?")) + extra).toList()

        fun List<CaseEvent>.agentTexts() =
            filterIsInstance<MessageEvent>().filter { it.actor.role == ActorRole.AGENT }.map { (it.content.first() as MessageContent.Text).content }

        "direct answer: thinking, intention, streamed answer, message, finished" {
            // The language detection call answers null: no constraint, and no hanging relaxed mock.
            val events =
                agent(f.context(chatClient(null, "Here is ", "my answer.")), generatorPicking(AgentIntentionGenerator.ANSWER_TOOL)).runOn()

            events shouldHaveSize 6
            events[0].shouldBeInstanceOf<ThinkingEvent>()
            events[1].shouldBeInstanceOf<IntentionGeneratedEvent>().toolName shouldBe "Answer"
            events.filterIsInstance<TextChunkEvent>().map { it.chunk } shouldBe listOf("Here is ", "my answer.")
            val message = events.filterIsInstance<MessageEvent>().single()
            message.actor.id shouldBe f.agentId.toString()
            (message.content.first() as MessageContent.Text).content shouldBe "Here is my answer."
            events.last().shouldBeInstanceOf<AgentFinishedEvent>().agentName shouldBe "TestAgent"
        }

        "tool call: parameters, execution with its images, then the answer" {
            val images =
                listOf(
                    MessageContent.Image(content = "aGVsbG8=", mimeType = "image/jpeg", width = 791, height = 1024),
                    MessageContent.Image(content = "d29ybGQ=", mimeType = "image/jpeg", width = 791, height = 1024),
                )
            val tool =
                mockk<StandardTool<String>>(relaxed = true) {
                    every { name } returns "FILES__readAsImage"
                    coEvery { executeWithJson(any(), any()) } returns
                        ToolExecutionResult.successWithImages("Rendered PDF cv.pdf: page(s) 1-2 of 2", images)
                }

            val events =
                agent(f.context(chatClient("{}", "The CV shows..."), listOf(tool)), generatorPicking("FILES__readAsImage", "Answer")).runOn()

            val request = events.filterIsInstance<ToolRequestEvent>().single()
            val response = events.filterIsInstance<ToolResponseEvent>().single()
            response.toolRequestId shouldBe request.toolRequestId
            response.success shouldBe true
            response.images shouldBe images
            response.output shouldBe MessageContent.Text("Rendered PDF cv.pdf: page(s) 1-2 of 2")
            events.agentTexts() shouldBe listOf("The CV shows...")
            events.filterIsInstance<AgentFinishedEvent>() shouldHaveSize 1
        }

        "redirect: the request gets a response, then finished before selected, and no warning" {
            // CaseRuntime scans newest-first, so AgentSelectedEvent must come after AgentFinishedEvent.
            val redirect =
                RedirectTool(configName = "REDIRECT", eligibleAgents = listOf(RedirectTool.EligibleAgent("TargetAgent", "does stuff")))

            val events =
                agent(f.context(chatClient("""{"agentName":"TargetAgent"}"""), listOf(redirect)), generatorPicking("REDIRECT__redirect"))
                    .runOn()

            val request = events.filterIsInstance<ToolRequestEvent>().single()
            val response = events.filterIsInstance<ToolResponseEvent>().single()
            response.toolRequestId shouldBe request.toolRequestId
            response.success shouldBe true
            (response.output as MessageContent.Text).content shouldContain "TargetAgent"
            val finished = events.indexOfFirst { it is AgentFinishedEvent }
            val selected = events.indexOfFirst { it is AgentSelectedEvent }
            (events.indexOf(response) < finished) shouldBe true
            (finished in 0 until selected) shouldBe true
            (events[selected] as AgentSelectedEvent).agentName shouldBe "TargetAgent"
            events.filterIsInstance<WarnEvent>().shouldBeEmpty()
        }

        "confirmation asked: the destructive tool waits for the user, in the conversation" {
            val dir = Files.createTempDirectory("agentadvanced-ask-").also { it.toFile().deleteOnExit() }
            val target = dir.resolve("old.txt").also { it.writeText("data") }
            val confirmationManager = mockk<ConfirmationManager>()
            every { confirmationManager.formulateQuestion(any(), any(), any(), any(), any(), any()) } returns "Voulez-vous supprimer old.txt?"
            val context = f.context(chatClient("""{"path":"old.txt"}"""), listOf(TestRemoveTool(dir)), confirmationManager)

            val events = agent(context, generatorPicking("FILES__remove"), maxIterations = 3).runOn()

            val request = events.indexOfFirst { it is ToolRequestEvent }
            val pending = events.indexOfFirst { it is PendingConfirmationEvent }
            val question = events.indexOfFirst { it is MessageEvent && it.actor.role == ActorRole.AGENT }
            val finished = events.indexOfFirst { it is AgentFinishedEvent }
            (request in 0 until pending) shouldBe true
            (pending < question && question < finished) shouldBe true
            events.agentTexts() shouldBe listOf("Voulez-vous supprimer old.txt?")
            (events[pending] as PendingConfirmationEvent).inputJson shouldContain "old.txt"
            events.filterIsInstance<ToolResponseEvent>().shouldBeEmpty()
            target.exists() shouldBe true
        }

        "confirmation refused on resume: the agent goes back to its intentions and never retries the tool" {
            val dir = Files.createTempDirectory("agentadvanced-refuse-").also { it.toFile().deleteOnExit() }
            val target = dir.resolve("old.txt").also { it.writeText("data") }
            val pending =
                PendingConfirmationEvent(
                    namespaceId = f.namespaceId,
                    caseId = f.caseId,
                    toolRequestId = "orig-req",
                    toolName = "FILES__remove",
                    inputJson = """{"path":"old.txt"}""",
                )
            val confirmationManager = mockk<ConfirmationManager>(relaxed = true)
            every { confirmationManager.analyzeConfirmation(any(), any(), any(), any()) } returns ConfirmationDecision.REJECTED
            val generator = generatorPicking("Answer")

            val events =
                agent(f.context(chatClient("{}"), listOf(TestRemoveTool(dir)), confirmationManager), generator)
                    .runOn(pending, f.userMessage("non"))

            val resolved = events.filterIsInstance<ConfirmationResolvedEvent>().single()
            resolved.confirmed shouldBe false
            resolved.resultText shouldBe "Action cancelled."
            events.agentTexts().first() shouldStartWith "User declined."
            events.filterIsInstance<ToolResponseEvent>().single().apply {
                toolRequestId shouldBe "orig-req"
                success shouldBe false
            }
            events.filterIsInstance<ToolRequestEvent>().shouldBeEmpty()
            verify(atLeast = 1) { generator.generate(any(), any(), any(), any(), any(), any(), any()) }
            events.filterIsInstance<AgentFinishedEvent>() shouldHaveSize 1
            target.exists() shouldBe true
        }

        "repetition: a loop that ignores the warning is force-stopped and explained (WZ-32491)" {
            val tool =
                mockk<StandardTool<String>>(relaxed = true) {
                    every { name } returns "LOOP__tool"
                    coEvery { executeWithJson(any(), any()) } returns ToolExecutionResult.success("result")
                }

            val events =
                agent(f.context(chatClient("{}", "Forced stop."), listOf(tool)), generatorPicking("LOOP__tool"), maxIterations = 50).runOn()

            // WINDOW identical calls give count > THRESHOLD at the first detection: force-stop directly.
            val warning = events.filterIsInstance<WarnEvent>().single()
            warning.message shouldContain "Forcing loop termination"
            val forced = events.filterIsInstance<IntentionGeneratedEvent>().last()
            forced.toolName shouldBe AgentIntentionGenerator.ANSWER_TOOL
            forced.intention shouldContain "repetitions"
            (events.indexOf(warning) < events.indexOf(forced)) shouldBe true
            events.agentTexts() shouldBe listOf("Forced stop.")
            events.filterIsInstance<ToolResponseEvent>() shouldHaveSize RepetitionStep.REPETITION_WINDOW
            events.filterIsInstance<AgentFinishedEvent>() shouldHaveSize 1
        }

        "provider error: a rejected LLM call ends the run once, without looping (WZ-32274)" {
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { chatClient.prompt(any<Prompt>()).call().content() } throws NonTransientAiException("400 - bad_request_error")
            val tool = mockk<StandardTool<String>>(relaxed = true) { every { name } returns "FILES__ReadFile" }
            val generator = generatorPicking("FILES__ReadFile")

            val events = agent(f.context(chatClient, listOf(tool)), generator, maxIterations = 10).runOn()

            events.filterIsInstance<ErrorEvent>().single().message shouldContain "AI provider rejected"
            events.filterIsInstance<AgentFinishedEvent>() shouldHaveSize 1
            verify(exactly = 1) { generator.generate(any(), any(), any(), any(), any(), any(), any()) }
        }

        "unknown tool: an intention naming a missing tool ends the run with a warning" {
            val events = agent(f.context(chatClient("{}")), generatorPicking("DOES_NOT_EXIST"), maxIterations = 1).runOn()

            val warning = events.filterIsInstance<WarnEvent>().single()
            warning.message shouldContain "Unknown tool referenced"
            warning.message shouldContain "DOES_NOT_EXIST"
            events.filterIsInstance<ToolResponseEvent>().shouldBeEmpty()
        }
    })
