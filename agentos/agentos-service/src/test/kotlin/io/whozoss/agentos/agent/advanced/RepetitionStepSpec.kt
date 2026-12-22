package io.whozoss.agentos.agent.advanced

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentIntentionGenerator
import io.whozoss.agentos.agent.advanced.RepetitionStep.Companion.REPETITION_THRESHOLD
import io.whozoss.agentos.agent.advanced.RepetitionStep.Companion.REPETITION_WINDOW
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.IntentionGeneratedEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID

class RepetitionStepSpec :
    StringSpec({
        val f = StepFixture()
        val step = RepetitionStep("TestAgent")

        fun calls(vararg toolAndArgs: Pair<String, String>) = toolAndArgs.flatMap { (tool, args) -> f.call(tool, args) }

        fun sameCalls(
            n: Int,
            tool: String = "FILES__ReadFile",
            args: String = """{"path":"foo.txt"}""",
        ) = calls(*Array(n) { tool to args })

        // ── detect ──────────────────────────────────────────────────────────────────────────────

        "detect returns null when fewer than REPETITION_WINDOW tool responses" {
            step.detect(sameCalls(REPETITION_WINDOW - 1)) shouldBe null
        }

        "detect counts identical calls within the window" {
            val repetition = step.detect(sameCalls(REPETITION_WINDOW)).shouldNotBeNull()
            repetition.toolName shouldBe "FILES__ReadFile"
            repetition.count shouldBe REPETITION_WINDOW
        }

        "detect catches a two-tool alternation loop (A,B,A,B,A)" {
            val a = "toolA" to """{"q":"B2"}"""
            val b = "toolB" to """{"q":"E2"}"""
            val repetition = step.detect(calls(a, b, a, b, a)).shouldNotBeNull()
            repetition.toolName shouldBe "toolA"
            repetition.count shouldBe 3
        }

        "detect ignores calls to the same tool with different args (WZ-32262)" {
            val args = listOf("B2", "E2", "E4", "B3", "E5").map { """{"qualificationNameInput":"$it"}""" }
            step.detect(calls(*args.map { "SearchQualifications" to it }.toTypedArray())) shouldBe null
        }

        "detect counts failed calls with the same args" {
            val events = (1..REPETITION_WINDOW).flatMap { f.call("FILES__ReadFile", """{"path":"missing.txt"}""", success = false) }
            step.detect(events).shouldNotBeNull().count shouldBe REPETITION_WINDOW
        }

        "detect returns null when no (toolName, args) pair reaches the threshold" {
            val events =
                calls(
                    "FILES__ReadFile" to """{"path":"a.txt"}""",
                    "JIRA__GetIssue" to """{"id":"WZ-1"}""",
                    "FILES__ReadFile" to """{"path":"a.txt"}""",
                    "JIRA__GetIssue" to """{"id":"WZ-2"}""",
                    "JIRA__GetIssue" to """{"id":"WZ-3"}""",
                )
            step.detect(events) shouldBe null
        }

        "detect only looks at the current turn (cross-turn false positive)" {
            val events = listOf(f.userMessage("first turn")) + sameCalls(REPETITION_WINDOW) + f.userMessage("second turn")
            step.detect(events) shouldBe null
        }

        "detect returns null when the window holds the response of a resolved confirmation" {
            val pendingId = UUID.randomUUID()
            val pending =
                PendingConfirmationEvent(
                    metadata = EntityMetadata(id = pendingId),
                    namespaceId = f.namespaceId,
                    caseId = f.caseId,
                    toolRequestId = "synth-req",
                    toolName = "FILES__remove",
                    inputJson = "{}",
                )
            val resolved = ConfirmationResolvedEvent(namespaceId = f.namespaceId, caseId = f.caseId, pendingEventId = pendingId, confirmed = true)
            val events =
                listOf(pending, resolved) +
                    sameCalls(2, "FILES__remove", "{}") +
                    f.response("FILES__remove", "synth-req") +
                    sameCalls(2, "FILES__remove", "{}")
            step.detect(events) shouldBe null
        }

        // ── evaluate ────────────────────────────────────────────────────────────────────────────

        "evaluate warns when count equals REPETITION_THRESHOLD" {
            val outcome = step.evaluate(ToolRepetition("FILES__ReadFile", REPETITION_THRESHOLD)).shouldBeInstanceOf<RepetitionOutcome.Warned>()
            outcome.message shouldContain "FILES__ReadFile"
            outcome.message shouldContain "times"
        }

        "evaluate force-stops when count exceeds REPETITION_THRESHOLD (WZ-32491)" {
            step
                .evaluate(ToolRepetition("FILES__ReadFile", REPETITION_THRESHOLD + 1))
                .shouldBeInstanceOf<RepetitionOutcome.ForceStop>()
                .message shouldContain "Forcing loop termination"
        }

        "evaluate returns null when there is no repetition" {
            step.evaluate(null) shouldBe null
        }

        // ── beforeIntention ─────────────────────────────────────────────────────────────────────

        "beforeIntention proceeds without hint when nothing repeats" {
            step.beforeIntention(f.run(turn = sameCalls(2))) shouldBe IntentionCheck.Proceed()
        }

        "beforeIntention adds the warning as a hint when the threshold is just reached" {
            // (WINDOW - THRESHOLD) other calls, then THRESHOLD identical ones: count == THRESHOLD.
            val turn = sameCalls(REPETITION_WINDOW - REPETITION_THRESHOLD, "FILES__List", "{}") + sameCalls(REPETITION_THRESHOLD)
            step.beforeIntention(f.run(turn = turn)).shouldBeInstanceOf<IntentionCheck.Proceed>().hint.shouldNotBeNull() shouldContain
                "FILES__ReadFile"
        }

        "beforeIntention stops the turn when the repetition persists" {
            val stop = step.beforeIntention(f.run(turn = sameCalls(REPETITION_WINDOW))).shouldBeInstanceOf<IntentionCheck.Stop>()
            stop.warning shouldContain "Forcing loop termination"
            stop.intention shouldContain "repetitions"
        }

        // ── the hint reaches the intention prompt ───────────────────────────────────────────────

        "IntentionInference records the hint as a WarnEvent and passes it to the intention generator" {
            val generator = mockk<AgentIntentionGenerator>()
            every { generator.generate(any(), any(), any(), any(), any(), any(), any()) } returns f.intention("Answer")
            val inference = IntentionInference("TestAgent", f.context(), generator, maxIterations = 5)
            val run = f.run()

            inference.infer(run) { IntentionCheck.Proceed("stop looping") } shouldBe StepResult.StateChanged

            f.emittedOf<WarnEvent>().single().message shouldBe "stop looping"
            verify { generator.generate(any(), any(), any(), any(), any(), "stop looping", any()) }
            run.lastIntention.shouldBeInstanceOf<IntentionGeneratedEvent>().toolName shouldBe "Answer"
        }

        "IntentionInference does not call the LLM when a check stops the turn" {
            val generator = mockk<AgentIntentionGenerator>()
            val inference = IntentionInference("TestAgent", f.context(), generator, maxIterations = 5)
            val run = f.run()

            inference.infer(run) { IntentionCheck.Stop("stuck", "stopped because stuck") } shouldBe StepResult.EndTurn

            verify(exactly = 0) { generator.generate(any(), any(), any(), any(), any(), any(), any()) }
            run.lastIntention!!.toolName shouldBe AgentIntentionGenerator.ANSWER_TOOL
            run.history.none { it is IntentionGeneratedEvent } shouldBe true
        }
    })
