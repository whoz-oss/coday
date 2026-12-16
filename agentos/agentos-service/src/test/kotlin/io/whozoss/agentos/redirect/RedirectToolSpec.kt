package io.whozoss.agentos.redirect

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentInterrupt
import io.whozoss.agentos.handoff.ReachableAgent
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import tools.jackson.module.kotlin.jacksonObjectMapper

private val CONTEXT = mockk<ToolContext>(relaxed = true)

class RedirectToolSpec : StringSpec({

    fun makeEligible(vararg names: String) =
        names.map { ReachableAgent(name = it, description = "Agent $it") }

    // -------------------------------------------------------------------------
    // description - the agents are in the catalog, not here
    // -------------------------------------------------------------------------

    "description is the no-agents warning when eligible agents list is empty" {
        val tool = RedirectTool(configName = null, eligibleAgents = emptyList())
        tool.description shouldBe
            "No other agents are currently available for redirection. Do not attempt to delegate — handle the request yourself or inform the user that no other agent can address it."
    }

    "description points to the catalog section instead of listing the agents" {
        val tool = RedirectTool(
            configName = null,
            eligibleAgents = listOf(
                ReachableAgent(
                    name = "AgentA",
                    description = "Does A",
                    integrations = listOf(ReachableAgent.Integration(name = "JIRA", allowedTools = listOf("GetIssue"))),
                ),
            ),
        )
        tool.description shouldBe """
            Route the current request to another agent.
            The agents you can redirect to are listed in the "## Available Agents" section of your instructions.
            Only use this tool if at least one of them is clearly relevant to the user's request.
            If no available agent is relevant, do NOT call this tool — instead, respond directly to the user explaining that no agent can handle the request.
        """.trimIndent()
        tool.description shouldNotContain "AgentA"
        tool.description shouldNotContain "JIRA"
    }

    "schema names no agent, so that adding or editing one leaves the tool definition unchanged" {
        val schema = jacksonObjectMapper().readTree(RedirectTool(configName = "R", eligibleAgents = makeEligible("AgentA")).inputSchema)
        schema["properties"]["agentName"].has("enum") shouldBe false
        schema["properties"]["agentName"]["description"].asText() shouldContain "## Available Agents"
        schema["required"].values().map { it.asText() } shouldBe listOf("agentName")
    }

    "hands its eligible agents to the catalog, with what a call does with them" {
        val eligible = makeEligible("AgentA", "AgentB")
        val tool = RedirectTool(configName = "Delegation", eligibleAgents = eligible)
        tool.name shouldBe "Delegation__redirect"
        tool.reachableAgents shouldBe eligible
        tool.catalogUsage shouldBe "hands this conversation over to one of them"
    }

    // -------------------------------------------------------------------------
    // execute - null input
    // WZ-31894: previously threw error("RedirectTool: agentName is required but was not provided by the LLM")
    // now returns a human-readable string so the LLM can surface it gracefully
    // -------------------------------------------------------------------------

    "execute returns a human-readable string when input is null instead of throwing" {
        val tool = RedirectTool(configName = null, eligibleAgents = makeEligible("AgentA"))
        val result = tool.execute(null, CONTEXT)
        result.output shouldBe "Agent name is required."
        result.success shouldBe false
    }

    // -------------------------------------------------------------------------
    // execute - unknown agent
    // WZ-31894: previously threw error("...") exposing a raw enum list to the LLM
    // now returns a human-readable string naming the agents it accepts, so the LLM can correct its call
    // -------------------------------------------------------------------------

    "execute returns a human-readable string for an unknown agent name instead of throwing" {
        val tool = RedirectTool(
            configName = null,
            eligibleAgents = makeEligible("AgentA", "AgentB"),
        )
        val result = tool.execute(RedirectTool.Input("UnknownAgent"), CONTEXT)
        result.output shouldBe "Agent 'UnknownAgent' does not exist. Agents you can redirect to: AgentA, AgentB."
        result.success shouldBe false
    }

    "execute returns error even when eligible agents list is empty" {
        val tool = RedirectTool(configName = null, eligibleAgents = emptyList())
        val result = tool.execute(RedirectTool.Input("AnyAgent"), CONTEXT)
        result.output shouldBe "Agent 'AnyAgent' does not exist: no agent is available for redirection."
        result.success shouldBe false
    }

    "execute redirects to the agent a name written with other case stands for, under its exact name" {
        // The schema no longer enumerates the names, so a slip in case resolves instead of costing a round trip.
        val tool = RedirectTool(
            configName = null,
            eligibleAgents = makeEligible("AgentA", "AgentB"),
        )
        val ex = shouldThrow<AgentInterrupt.Redirect> {
            tool.execute(RedirectTool.Input("agenta"), CONTEXT)
        }
        ex.targetAgentName shouldBe "AgentA"
    }

    "execute refuses a name that only matches ignoring case and matches several agents" {
        val tool = RedirectTool(
            configName = null,
            eligibleAgents = makeEligible("AgentA", "agentA"),
        )
        val result = tool.execute(RedirectTool.Input("AGENTA"), CONTEXT)
        result.output shouldBe "Agent 'AGENTA' does not exist. Agents you can redirect to: AgentA, agentA."
        result.success shouldBe false
        shouldThrow<AgentInterrupt.Redirect> { tool.execute(RedirectTool.Input("agentA"), CONTEXT) }
            .targetAgentName shouldBe "agentA"
    }

    // -------------------------------------------------------------------------
    // execute - happy path: throws AgentInterrupt.Redirect
    // -------------------------------------------------------------------------

    "execute throws AgentInterrupt.Redirect for a known eligible agent" {
        val tool = RedirectTool(
            configName = null,
            eligibleAgents = makeEligible("AgentA", "AgentB"),
        )
        val ex = shouldThrow<AgentInterrupt.Redirect> {
            tool.execute(RedirectTool.Input("AgentA"), CONTEXT)
        }
        ex.targetAgentName shouldBe "AgentA"
    }

    "execute throws AgentInterrupt.Redirect targeting the exact requested agent" {
        val tool = RedirectTool(
            configName = null,
            eligibleAgents = makeEligible("AgentA", "AgentB", "AgentC"),
        )
        val ex = shouldThrow<AgentInterrupt.Redirect> {
            tool.execute(RedirectTool.Input("AgentC"), CONTEXT)
        }
        ex.targetAgentName shouldBe "AgentC"
    }
})
