package io.whozoss.agentos.configAgent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.sdk.tool.ToolContext
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.util.UUID

/**
 * Pins the one thing the config agent can only learn from this tool: that `subAgents` is keyed by name.
 *
 * The description's field list is the whole specification the agent gets for an entity's shape, and
 * every other reference in it is an id (`agentConfigId`, `scope.namespaceId`, the `id` an UPDATE
 * targets, a `{"$op": ref}` that resolves to one). Told only the field's name, the agent writes an id
 * there, [io.whozoss.agentos.agentConfig.SubAgentSelectorValidation] refuses the write, and the user
 * finds out when their Apply fails. So the rule belongs in the description, not only in the guard.
 *
 * It also pins what the agent is told about agent deployment, which the platform may reserve to the namespace admin.
 */
class ConfigProposeToolUnitSpec :
    StringSpec({
        fun tool(
            allowAgentDeployment: Boolean = true,
            planner: ConfigPlanner = mockk(),
        ) = ConfigProposeTool(
            callerId = UUID.randomUUID(),
            namespaceId = UUID.randomUUID(),
            caseId = UUID.randomUUID(),
            agentName = "Configurator",
            allowAgentDeployment = allowAgentDeployment,
            configPlanner = planner,
            objectMapper = ObjectMapper(),
            clock = Clock.systemUTC(),
        )

        "subAgents is described as keyed by agent name, with ids ruled out" {
            val description = tool().description

            description shouldContain "subAgents (the names of the agents"
            description shouldContain "never an id"
        }

        "when agents may deploy, the description keeps inviting deployTo NAMESPACE" {
            val description = tool(allowAgentDeployment = true).description

            description shouldContain "'deployTo': NAMESPACE so members can"
            description shouldContain "DEPLOY and UNDEPLOY take the same scope"
            description shouldNotContain "reserved to the namespace admin"
        }

        "when agents may not change deployments, the description reserves them to the namespace admin" {
            val description = tool(allowAgentDeployment = false).description

            description shouldContain "Deploying, undeploying or disabling an agent"
            description shouldContain "reserved to the namespace admin"
            description shouldNotContain "'deployTo': NAMESPACE so members can"
            description shouldNotContain "DEPLOY and UNDEPLOY take the same scope"
            description shouldNotContain "UNDEPLOY takes the same scope"
            description shouldContain "UPDATE NAMESPACE changes a namespace's settings"
        }

        "a refused deployment is a non-retryable error that says nothing was submitted" {
            val planner = mockk<ConfigPlanner>()
            every { planner.plan(any(), any()) } returns
                PlanningResult.Refused(
                    reasons = listOf("op1: deploying an agent is reserved to the namespace admin, who deploys it manually."),
                )

            val result = tool(allowAgentDeployment = false, planner = planner).execute(ProposeInput(), mockk<ToolContext>())

            result.success shouldBe false
            result.errorType shouldBe ConfigProposeTool.AGENT_DEPLOYMENT_NOT_ALLOWED
            result.output shouldContain "Changing the deployment of an agent is not allowed"
            result.output shouldContain "reserved to the namespace admin"
            result.output shouldContain "nothing was submitted"
        }
    })
