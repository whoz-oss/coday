package io.whozoss.agentos.agent.advanced

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentIntentionGenerator
import io.whozoss.agentos.agent.advanced.ParameterGenerator.Companion.MAX_PARAMETER_ATTEMPTS
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.tool.EnrichmentResult
import io.whozoss.agentos.sdk.tool.IntermediatePhaseDescriptor
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import org.springframework.ai.chat.client.ChatClient

class ParameterGeneratorSpec :
    StringSpec({
        val f = StepFixture()

        fun simpleTool(name: String = "TEST__tool") =
            mockk<StandardTool<String>>(relaxed = true) {
                every { this@mockk.name } returns name
                every { description } returns "A test tool"
                every { inputSchema } returns """{"type":"object","properties":{"value":{"type":"string"}}}"""
            }

        /** A tool with [phases] enrichment phases; [enrich] answers each phase. */
        fun enrichableTool(
            phases: Int,
            seenPreviousContents: MutableList<String?> = mutableListOf(),
            seenPhaseJson: MutableList<String> = mutableListOf(),
            enrich: (Int) -> EnrichmentResult,
        ) = object : StandardTool<Map<String, Any>> {
            override val name = "TEST__enrichable"
            override val description = "Tool with enrichment"
            override val inputSchema = """{"type":"object","properties":{"data":{"type":"string"}}}"""
            override val version = "1.0.0"
            override val paramType = null

            override suspend fun getIntermediatePhaseCount() = phases

            override suspend fun getIntermediatePhaseDescriptor(
                phaseIndex: Int,
                previousContent: String?,
            ): IntermediatePhaseDescriptor {
                seenPreviousContents += previousContent
                return IntermediatePhaseDescriptor(inputSchema = """{"type":"object"}""", prompt = "Phase $phaseIndex prompt.")
            }

            override suspend fun enrich(
                phaseIndex: Int,
                phaseParametersJson: String,
                context: ToolContext,
            ): EnrichmentResult {
                seenPhaseJson += phaseParametersJson
                return enrich(phaseIndex)
            }

            override suspend fun execute(
                input: Map<String, Any>?,
                context: ToolContext,
            ) = ToolExecutionResult.success("done")
        }

        /** Runs the step on a turn whose last intention names [tool]; returns the recorded request. */
        suspend fun requestFor(
            tool: StandardTool<*>,
            chatClient: ChatClient,
        ): ToolRequestEvent {
            val step = f.toolSteps(listOf(tool), chatClient)
            val run = f.run(turn = listOf(f.intention(tool.name)))
            step.apply(run) shouldBe StepResult.StateChanged
            return run.turnEvents().last().shouldBeInstanceOf<ToolRequestEvent>()
        }

        "an intention awaits parameters until its request is recorded, and never for Answer" {
            f.run().intentionAwaitingParameters() shouldBe null
            f.run(turn = listOf(f.intention("TEST__tool"))).intentionAwaitingParameters()?.toolName shouldBe "TEST__tool"
            f.run(turn = listOf(f.intention("TEST__tool"), f.request("TEST__tool"))).intentionAwaitingParameters() shouldBe null
            f.run(turn = listOf(f.intention(AgentIntentionGenerator.ANSWER_TOOL))).intentionAwaitingParameters() shouldBe null
        }

        "uses the JSON of the first attempt when it is valid" {
            requestFor(simpleTool(), chatClientAnswering("""{"value":"hello"}""")).args shouldBe """{"value":"hello"}"""
            f.emittedOf<WarnEvent>().shouldBeEmpty()
        }

        "retries when the first attempt is not valid JSON" {
            requestFor(simpleTool(), chatClientAnswering("not valid json at all", """{"value":"hello"}""")).args shouldBe
                """{"value":"hello"}"""
            f.emittedOf<WarnEvent>().shouldBeEmpty()
        }

        "extracts the JSON from canonical <parameter> tags" {
            val answer = """<parameter>{"entitiesId":["6790ca2213906f27c141a80b","698c66db04182c7fb1dbd119"]}</parameter>"""
            requestFor(simpleTool("ReadEntities"), chatClientAnswering(answer)).args shouldBe
                """{"entitiesId":["6790ca2213906f27c141a80b","698c66db04182c7fb1dbd119"]}"""
        }

        "falls back to null args and warns when every attempt is invalid" {
            val answers = (1..MAX_PARAMETER_ATTEMPTS).map { "not json attempt $it" }.toTypedArray()
            // null args: passing invalid output to the tool would fail server-side instead of cleanly.
            requestFor(simpleTool(), chatClientAnswering(*answers)).args shouldBe null
            f.emittedOf<WarnEvent>().single().message shouldContain "Failed to generate valid JSON parameters for 'TEST__tool'"
        }

        "enrichment: one phase feeds enrich() and the final prompt, and is traced on the request" {
            val phaseJson = mutableListOf<String>()
            val tool = enrichableTool(1, seenPhaseJson = phaseJson) { EnrichmentResult(success = true, content = "Entity details: name=Foo") }

            val request = requestFor(tool, chatClientAnswering("""{"id":"123"}""", """{"data":"enriched"}"""))

            phaseJson.single() shouldContain "123"
            request.args.shouldNotBeNull() shouldContain "enriched"
            val phase = request.enrichmentPhases.shouldNotBeNull().single()
            phase.phaseIndex shouldBe 0
            phase.prompt shouldBe "Phase 0 prompt."
            phase.llmOutput shouldContain "123"
            phase.enrichmentContent shouldBe "Entity details: name=Foo"
            phase.success shouldBe true
        }

        "enrichment: a tool without phases is never asked for a phase descriptor" {
            val tool = simpleTool("TEST__simple")
            requestFor(tool, chatClientAnswering("{}")).enrichmentPhases shouldBe null
            coVerify(exactly = 0) { tool.getIntermediatePhaseDescriptor(any(), any()) }
        }

        "enrichment: a failed enrich() falls back to plain generation and keeps the failed trace" {
            val tool = enrichableTool(1) { EnrichmentResult(success = false, errorMessage = "Service unavailable") }

            val request = requestFor(tool, chatClientAnswering("""{"id":"456"}""", """{"x":"fallback"}"""))

            request.args shouldBe """{"x":"fallback"}"""
            val phase = request.enrichmentPhases.shouldNotBeNull().single()
            phase.llmOutput shouldContain "456"
            phase.enrichmentContent shouldBe null
            phase.success shouldBe false
            f.emittedOf<WarnEvent>().shouldBeEmpty()
        }

        "enrichment: phases chain previousContent" {
            val previous = mutableListOf<String?>()
            val tool = enrichableTool(2, seenPreviousContents = previous) { EnrichmentResult(success = true, content = "phase-$it-data") }

            val request = requestFor(tool, chatClientAnswering("""{"p":"a"}""", """{"p":"b"}""", """{"final":"result"}"""))

            previous shouldBe listOf(null, "phase-0-data")
            val phases = request.enrichmentPhases.shouldNotBeNull()
            phases shouldHaveSize 2
            phases.map { it.enrichmentContent } shouldBe listOf("phase-0-data", "phase-1-data")
            phases.all { it.success } shouldBe true
            request.args shouldBe """{"final":"result"}"""
        }
    })
