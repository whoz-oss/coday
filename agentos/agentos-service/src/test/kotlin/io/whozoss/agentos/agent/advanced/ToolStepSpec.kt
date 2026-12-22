package io.whozoss.agentos.agent.advanced

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentInterrupt
import io.whozoss.agentos.agent.ToolNotFoundException
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.tool.ConfirmationMode
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolExecutionResult

class ToolStepSpec :
    StringSpec({
        val f = StepFixture()

        fun tool(execute: () -> ToolExecutionResult) =
            mockk<StandardTool<*>>(relaxed = true) {
                every { name } returns "CALC__add"
                every { description } returns "Adds two numbers"
                every { inputSchema } returns "{}"
                coEvery { getConfirmationMode(any(), any()) } returns ConfirmationMode.NONE
                coEvery { getIntermediatePhaseCount() } returns 0
                coEvery { executeWithJson(any(), any()) } answers { execute() }
            }

        fun List<*>.text() = ((last() as ToolResponseEvent).output as MessageContent.Text).content

        "presents its tool to the LLM" {
            val tool = tool { ToolExecutionResult.success("3") }
            f.toolStep(tool).tools shouldBe listOf(tool)
        }

        "turns the intention naming its tool into a request, and leaves other tools' intentions alone" {
            val step = f.toolStep(tool { ToolExecutionResult.success("3") }, chatClientAnswering("""{"a":1,"b":2}"""))

            step.apply(f.run()) shouldBe StepResult.NotApplicable
            step.apply(f.run(turn = listOf(f.intention("CALC__mul")))) shouldBe StepResult.NotApplicable

            val run = f.run(turn = listOf(f.intention("CALC__add")))
            step.apply(run) shouldBe StepResult.StateChanged
            val request = run.turnEvents().last().shouldBeInstanceOf<ToolRequestEvent>()
            request.toolName shouldBe "CALC__add"
            request.args shouldBe """{"a":1,"b":2}"""
        }

        "runs the open request that names its tool, then lets go" {
            val step = f.toolStep(tool { ToolExecutionResult.success("3") })

            step.apply(f.run(turn = listOf(f.request("CALC__mul")))) shouldBe StepResult.NotApplicable

            val run = f.run(turn = listOf(f.request("CALC__add", """{"a":1,"b":2}""", id = "r1")))
            step.apply(run) shouldBe StepResult.StateChanged
            val response = f.emittedOf<ToolResponseEvent>().single()
            response.toolRequestId shouldBe "r1"
            response.success shouldBe true
            f.emitted.text() shouldBe "3"
            step.apply(run) shouldBe StepResult.NotApplicable
        }

        "asks for consent before running a tool that needs it" {
            val tool = tool { ToolExecutionResult.success("3") }
            coEvery { tool.getConfirmationMode(any(), any()) } returns ConfirmationMode.EVERY_TIME

            f.toolStep(tool).apply(f.run(turn = listOf(f.request("CALC__add")))) shouldBe StepResult.AwaitUser

            coVerify(exactly = 0) { tool.executeWithJson(any(), any()) }
        }

        "a failing tool gets an error response and the turn goes on" {
            val step = f.toolStep(tool { throw RuntimeException("boom") })

            step.apply(f.run(turn = listOf(f.request("CALC__add")))) shouldBe StepResult.StateChanged

            f.emittedOf<ToolResponseEvent>().single().success shouldBe false
            f.emitted.text() shouldContain "Error executing tool: boom"
        }

        "an interrupting tool gets its response recorded before the interruption propagates" {
            val step = f.toolStep(tool { throw AgentInterrupt.Redirect("TargetAgent") })
            val run = f.run(turn = listOf(f.request("CALC__add")))

            shouldThrow<AgentInterrupt.Redirect> { step.apply(run) }

            run.turnEvents().last() shouldBe f.emittedOf<ToolResponseEvent>().single()
            f.emitted.text() shouldBe "Redirecting to agent 'TargetAgent'."
        }

        "UnknownToolStep answers a request no tool claimed" {
            val step = UnknownToolStep(f.confirmation())
            step.apply(f.run()) shouldBe StepResult.NotApplicable

            step.apply(f.run(turn = listOf(f.request("GONE__tool")))) shouldBe StepResult.StateChanged

            f.emittedOf<ToolResponseEvent>().single().success shouldBe false
            f.emitted.text() shouldBe "Tool not found: GONE__tool"
        }

        "UnknownToolStep ends the run on an intention naming a missing tool" {
            shouldThrow<ToolNotFoundException> {
                UnknownToolStep(f.confirmation()).apply(f.run(turn = listOf(f.intention("GONE__tool"))))
            }.message shouldContain "GONE__tool"
        }
    })
