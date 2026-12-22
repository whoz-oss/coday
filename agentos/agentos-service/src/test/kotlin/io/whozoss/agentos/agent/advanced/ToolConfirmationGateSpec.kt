package io.whozoss.agentos.agent.advanced

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.agent.ConfirmationManager
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.tool.ConfirmationMode
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.writeText

class ToolConfirmationGateSpec :
    StringSpec({
        val f = StepFixture()

        /** A tool whose mode is [mode] and whose execution is [execute]. */
        fun tool(
            name: String,
            mode: suspend (String?, ToolContext?) -> ConfirmationMode,
            instructions: String = "",
            execute: () -> ToolExecutionResult = { ToolExecutionResult.success("ok") },
        ) = object : StandardTool<Map<String, Any>> {
            override val name = name
            override val description = "test tool"
            override val inputSchema = "{}"
            override val version = "1.0.0"
            override val paramType = null

            override suspend fun getConfirmationMode(
                argsJson: String?,
                context: ToolContext?,
            ) = mode(argsJson, context)

            override fun getConfirmationInstructions() = instructions

            override suspend fun execute(
                input: Map<String, Any>?,
                context: ToolContext,
            ) = execute()
        }

        fun judge(shouldConfirm: Boolean) =
            mockk<ConfirmationManager> {
                every { shouldConfirm(any(), any(), any(), any(), any(), any()) } returns shouldConfirm
                every { formulateQuestion(any(), any(), any(), any(), any(), any()) } returns "confirm?"
            }

        fun gate(
            tool: StandardTool<*>,
            confirmationManager: ConfirmationManager,
            caseEvents: () -> List<CaseEvent> = { emptyList() },
        ) = object : AgentStep {
            override val name = "gate"

            override suspend fun apply(run: AgentRun) =
                f.confirmation(confirmationManager, listOf(tool), caseEvents).gate(run, tool, run.unansweredToolRequest()!!)
        }

        "INFER with implicit consent runs the tool right away, without asking" {
            val dir = Files.createTempDirectory("gate-infer-").also { it.toFile().deleteOnExit() }
            val target = dir.resolve("safe.txt").also { it.writeText("data") }
            val tool = TestRemoveTool(dir, name = "TEST__safe", forcedMode = ConfirmationMode.INFER)

            gate(tool, judge(shouldConfirm = false)).apply(f.run(turn = listOf(f.request("TEST__safe", """{"path":"safe.txt"}""")))) shouldBe
                StepResult.StateChanged

            f.emittedOf<PendingConfirmationEvent>().shouldBeEmpty()
            val response = f.emittedOf<ToolResponseEvent>().single()
            response.success shouldBe true
            (response.output as MessageContent.Text).content shouldContain "deleted successfully"
            target.exists() shouldBe false
        }

        "INFER with implicit consent turns a tool failure into an error response" {
            val tool = tool("TEST__failing", { _, _ -> ConfirmationMode.INFER }) { throw RuntimeException("boom") }

            gate(tool, judge(shouldConfirm = false)).apply(f.run(turn = listOf(f.request("TEST__failing")))) shouldBe StepResult.StateChanged

            val response = f.emittedOf<ToolResponseEvent>().single()
            response.success shouldBe false
            (response.output as MessageContent.Text).content shouldContain "boom"
        }

        "a dynamic NONE mode leaves the request to the tool call, without asking the judge" {
            val confirmationManager = judge(shouldConfirm = true)
            val tool = tool("TEST__bypassable", { _, _ -> ConfirmationMode.NONE })

            gate(tool, confirmationManager).apply(f.run(turn = listOf(f.request("TEST__bypassable")))) shouldBe StepResult.NotApplicable

            f.emitted.shouldBeEmpty()
            verify(exactly = 0) { confirmationManager.shouldConfirm(any(), any(), any(), any(), any(), any()) }
        }

        "INFER forwards the tool's confirmation instructions to the judge" {
            val instructions = slot<String>()
            val confirmationManager = mockk<ConfirmationManager>()
            every {
                confirmationManager.shouldConfirm(any(), any(), any(), any(), any(), capture(instructions))
            } returns false
            val tool = tool("TEST__withGuidance", { _, _ -> ConfirmationMode.INFER }, instructions = "Be strict: 'pourquoi pas' is not consent.")

            gate(tool, confirmationManager).apply(f.run(turn = listOf(f.request("TEST__withGuidance"))))

            instructions.captured shouldBe "Be strict: 'pourquoi pas' is not consent."
        }

        "getConfirmationMode receives the generated args and the case events, and EVERY_TIME asks the user" {
            var seenArgs: String? = null
            var seenEvents: List<CaseEvent>? = null
            val tool =
                tool("TEST__capturingTool", { args, context ->
                    seenArgs = args
                    seenEvents = context?.caseEvents
                    ConfirmationMode.EVERY_TIME
                })
            val caseEvents = listOf(f.userMessage("delete it"))

            gate(tool, judge(shouldConfirm = false), { caseEvents })
                .apply(f.run(turn = listOf(f.request("TEST__capturingTool", """{"id":"abc-123"}""", id = "r1")))) shouldBe StepResult.AwaitUser

            seenArgs shouldBe """{"id":"abc-123"}"""
            seenEvents.shouldNotBeNull().any { it is MessageEvent && it.actor.role == ActorRole.USER } shouldBe true
            val pending = f.emittedOf<PendingConfirmationEvent>().single()
            pending.toolRequestId shouldBe "r1"
            pending.inputJson shouldBe """{"id":"abc-123"}"""
            f.agentTexts() shouldBe listOf("confirm?")
            f.emittedOf<ToolResponseEvent>().shouldBeEmpty()
        }
    })
