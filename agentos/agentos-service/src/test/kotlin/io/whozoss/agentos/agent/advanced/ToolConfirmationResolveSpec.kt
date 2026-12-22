package io.whozoss.agentos.agent.advanced

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.ConfirmationDecision
import io.whozoss.agentos.agent.ConfirmationManager
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.ConfirmationMode
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import java.nio.file.Files
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.writeText

class ToolConfirmationResolveSpec :
    StringSpec({
        val f = StepFixture()
        val dir = Files.createTempDirectory("resolution-").also { it.toFile().deleteOnExit() }

        fun pending(
            toolName: String = "FILES__remove",
            id: UUID = UUID.randomUUID(),
        ) = PendingConfirmationEvent(
            metadata = EntityMetadata(id = id),
            namespaceId = f.namespaceId,
            caseId = f.caseId,
            toolRequestId = "orig-req",
            toolName = toolName,
            inputJson = """{"path":"old.txt"}""",
        )

        fun judge(decision: ConfirmationDecision) =
            mockk<ConfirmationManager> {
                every { analyzeConfirmation(any(), any(), any(), any()) } returns decision
                every { formulateQuestion(any(), any(), any(), any(), any(), any()) } returns "Oui ou non ?"
            }

        fun step(
            tools: List<StandardTool<*>>,
            confirmationManager: ConfirmationManager,
        ) = f.toolSteps(tools, confirmationManager = confirmationManager)

        fun targetFile() = dir.resolve("old.txt").also { it.writeText("data") }

        "only applies at the start of a run, when a confirmation is still open" {
            val step = step(listOf(TestRemoveTool(dir)), judge(ConfirmationDecision.CONFIRMED))
            step.apply(f.run()) shouldBe StepResult.NotApplicable
            step.apply(f.run(history = listOf(pending(), f.userMessage("oui")), turn = listOf(f.intention("Answer")))) shouldBe
                StepResult.NotApplicable
        }

        "a confirmation runs the tool and pairs the original request with its result" {
            val target = targetFile()
            val pendingId = UUID.randomUUID()
            val confirmationManager = judge(ConfirmationDecision.CONFIRMED)

            step(listOf(TestRemoveTool(dir)), confirmationManager)
                .apply(f.run(history = listOf(f.userMessage("supprime old.txt"), pending(id = pendingId), f.userMessage("oui")))) shouldBe
                StepResult.StateChanged

            val resolved = f.emittedOf<ConfirmationResolvedEvent>().single()
            resolved.confirmed shouldBe true
            resolved.pendingEventId shouldBe pendingId
            resolved.resultText shouldContain "deleted successfully"
            f.agentTexts().single() shouldStartWith "User confirmed."
            val response = f.emittedOf<ToolResponseEvent>().single()
            response.toolRequestId shouldBe "orig-req"
            response.success shouldBe true
            target.exists() shouldBe false
            verify(exactly = 1) { confirmationManager.analyzeConfirmation(any(), any(), any(), any()) }
        }

        "an ambiguous reply asks again and keeps the confirmation open" {
            val target = targetFile()

            step(listOf(TestRemoveTool(dir)), judge(ConfirmationDecision.AMBIGUOUS))
                .apply(f.run(history = listOf(pending(), f.userMessage("hmm peut-être")))) shouldBe StepResult.AwaitUser

            f.agentTexts() shouldBe listOf("Oui ou non ?")
            f.emittedOf<ConfirmationResolvedEvent>().shouldBeEmpty()
            f.emittedOf<ToolResponseEvent>().shouldBeEmpty()
            f.emittedOf<WarnEvent>().shouldBeEmpty()
            target.exists() shouldBe true
        }

        "without a reply after the question, the agent keeps waiting and nothing happens" {
            val target = targetFile()
            val confirmationManager = judge(ConfirmationDecision.CONFIRMED)

            step(listOf(TestRemoveTool(dir)), confirmationManager)
                .apply(f.run(history = listOf(f.userMessage("supprime old.txt"), pending()))) shouldBe StepResult.AwaitUser

            f.emitted.shouldBeEmpty()
            target.exists() shouldBe true
            verify(exactly = 0) { confirmationManager.analyzeConfirmation(any(), any(), any(), any()) }
        }

        "a tool failing after the confirmation closes it as declined" {
            val tool =
                object : StandardTool<Map<String, Any>> {
                    override val name = "FAILING__remove"
                    override val description = "always throws"
                    override val inputSchema = "{}"
                    override val version = "1.0.0"
                    override val paramType = null

                    override suspend fun getConfirmationMode(
                        argsJson: String?,
                        context: ToolContext?,
                    ) = ConfirmationMode.EVERY_TIME

                    override suspend fun execute(
                        input: Map<String, Any>?,
                        context: ToolContext,
                    ): ToolExecutionResult = throw RuntimeException("disk full")
                }

            step(listOf(tool), judge(ConfirmationDecision.CONFIRMED))
                .apply(f.run(history = listOf(pending("FAILING__remove"), f.userMessage("oui")))) shouldBe StepResult.AwaitUser

            val resolved = f.emittedOf<ConfirmationResolvedEvent>().single()
            resolved.confirmed shouldBe false
            resolved.resultText shouldContain "disk full"
            val response = f.emittedOf<ToolResponseEvent>().single()
            response.success shouldBe false
            (response.output as MessageContent.Text).content shouldContain "disk full"
            f.agentTexts().single() shouldStartWith "User declined."
        }

        "a confirmation whose tool is gone is closed for good, with a warning" {
            val pendingId = UUID.randomUUID()

            step(emptyList(), judge(ConfirmationDecision.CONFIRMED))
                .apply(f.run(history = listOf(pending("SOMETHING__obsolete", pendingId)))) shouldBe StepResult.AwaitUser

            val resolved = f.emittedOf<ConfirmationResolvedEvent>().single()
            resolved.pendingEventId shouldBe pendingId
            resolved.confirmed shouldBe false
            resolved.resultText shouldContain "tool 'SOMETHING__obsolete' not available"
            f.agentTexts().single() shouldContain "Cannot resolve confirmation"
            f.emittedOf<WarnEvent>().single().message shouldContain "Cannot resolve pending confirmation"
        }
    })
