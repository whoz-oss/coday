package io.whozoss.agentos.agent.advanced

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import java.util.UUID
import kotlinx.coroutines.flow.FlowCollector

class AgentPipelineSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val agent =
            mockk<Agent> {
                every { id } returns UUID.randomUUID()
                every { name } returns "Tester"
                every { llmProvider } returns "p"
                every { llmModel } returns "m"
            }

        fun newRun(emitted: MutableList<CaseEvent>) =
            AgentRun(
                agent = agent,
                namespaceId = namespaceId,
                caseId = caseId,
                initialEvents =
                    listOf(
                        MessageEvent(
                            namespaceId = namespaceId,
                            caseId = caseId,
                            actor = Actor("u", "User", ActorRole.USER),
                            content = listOf(MessageContent.Text("hi")),
                        ),
                    ),
                shouldContinue = { true },
                collector = FlowCollector { emitted += it },
            )

        "the first step that applies wins: later steps and the LLM are skipped, every onTurnEnd runs" {
            val emitted = mutableListOf<CaseEvent>()
            val skipped = mockk<AgentStep>(relaxed = true)
            coEvery { skipped.apply(any()) } returns StepResult.NotApplicable
            val ender = mockk<AgentStep>(relaxed = true)
            coEvery { ender.apply(any()) } returns StepResult.EndTurn
            val never = mockk<AgentStep>(relaxed = true)
            val inference = mockk<IntentionInference>()
            val run = newRun(emitted)

            with(AgentPipeline(listOf(skipped, ender, never), inference)) { FlowCollector<CaseEvent> { emitted += it }.drive(run) }

            coVerify(exactly = 0) { never.apply(any()) }
            coVerify(exactly = 0) { inference.infer(any(), any()) }
            coVerify(exactly = 1) { skipped.onTurnEnd(run) }
            coVerify(exactly = 1) { never.onTurnEnd(run) }
            emitted.single().shouldBeInstanceOf<AgentFinishedEvent>()
        }
    })
