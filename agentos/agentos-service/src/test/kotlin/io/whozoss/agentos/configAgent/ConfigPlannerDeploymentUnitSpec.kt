package io.whozoss.agentos.configAgent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.sdk.api.configChange.ConfigKind
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant
import java.util.UUID

/**
 * What the planner does with a proposal that changes where an agent is deployed, with the platform setting off (the
 * default) and on: every path of the tool that deploys, undeploys or disables an agent is refused, ENABLE and the
 * operations that leave the deployment alone are not.
 */
class ConfigPlannerDeploymentUnitSpec :
    StringSpec({
        val mapper = jacksonObjectMapper()
        val callerId = UUID.randomUUID()
        val namespaceId = UUID.randomUUID()
        val agentId = UUID.randomUUID()
        val context =
            ProposalContext(
                callerId = callerId,
                namespaceId = namespaceId,
                caseId = UUID.randomUUID(),
                agentName = "config",
                questionId = UUID.randomUUID(),
                now = Instant.EPOCH,
            )
        val agent =
            ConfigEntity(
                kind = ConfigKind.AGENT,
                id = agentId,
                name = "dev",
                namespaceId = namespaceId,
                userId = null,
                dto = mapper.readTree("""{"name":"dev","modelName":"SMALL"}"""),
            )
        val readService =
            mockk<ConfigReadService> {
                every { find(any(), any(), any(), any()) } returns null
                every { find(ConfigKind.AGENT, agentId, callerId, namespaceId) } returns agent
                // Read by the warning on an ENABLE of an agent that is not deployed.
                every { deployedAgentIds(any()) } returns emptySet()
                every { masked(any()) } answers { ConfigSecretMasker.mask(firstArg<ConfigEntity>().kind, firstArg<ConfigEntity>().dto) }
            }

        fun plan(
            allowAgentDeployment: Boolean,
            json: String,
        ): PlanningResult =
            ConfigPlanner(
                readService,
                mapper,
                ConfigAgentDeploymentPolicy(ConfigAgentProperties(allowAgentDeployment)),
            ).plan(mapper.readValue(json, ProposeInput::class.java), context)

        val deploy = """{ "operations": [ { "ref": "d", "kind": "AGENT", "action": "DEPLOY", "id": "$agentId" } ] }"""
        val undeploy = """{ "operations": [ { "ref": "u", "kind": "AGENT", "action": "UNDEPLOY", "id": "$agentId" } ] }"""
        val disable = """{ "operations": [ { "ref": "off", "kind": "AGENT", "action": "DISABLE", "id": "$agentId" } ] }"""
        val enable = """{ "operations": [ { "ref": "on", "kind": "AGENT", "action": "ENABLE", "id": "$agentId" } ] }"""

        fun update(
            path: String,
            value: String,
        ) = """{ "operations": [ { "ref": "up", "kind": "AGENT", "action": "UPDATE", "id": "$agentId",
                 "changes": [ { "path": "$path", "value": $value } ] } ] }"""

        fun create(extra: String) =
            """
            { "operations": [ { "ref": "new", "kind": "AGENT", "action": "CREATE", "scope": { "namespaceId": "current" },
              $extra } ] }
            """.trimIndent()

        val createDeployToNamespace =
            create(""""value": { "name": "a", "modelName": "BIG", "enabled": true }, "deployTo": "NAMESPACE"""")
        val createDeployedOnNamespace =
            create(""""value": { "name": "a", "modelName": "BIG", "enabled": true, "deployedOnNamespace": true }, "deployTo": "NONE"""")
        val createNotDeployed =
            create(""""value": { "name": "a", "modelName": "BIG", "enabled": true }, "deployTo": "NONE"""")
        val updateDeployedOnNamespace = update("/deployedOnNamespace", "true")
        val updateInstructions = update("/instructions", "\"Help\"")
        val updateUndeployedOnNamespace = update("/deployedOnNamespace", "false")
        val updateDisabled = update("/enabled", "false")
        val updateEnabled = update("/enabled", "true")

        val changesOfDeployment =
            listOf(
                deploy,
                undeploy,
                disable,
                createDeployToNamespace,
                createDeployedOnNamespace,
                updateDeployedOnNamespace,
                updateUndeployedOnNamespace,
                updateDisabled,
            )

        "with deployment off, every path that deploys, undeploys or disables an agent is refused as a whole" {
            changesOfDeployment.forEach { proposal ->
                val refused = plan(allowAgentDeployment = false, json = proposal).shouldBeInstanceOf<PlanningResult.Refused>()

                refused.reasons shouldHaveSize 1
                refused.reasons.single() shouldContain "reserved to the namespace admin"
            }
        }

        "with deployment off, a refused proposal still reports the other errors of the plan" {
            val refused =
                plan(
                    allowAgentDeployment = false,
                    json =
                        """{ "operations": [
                            { "ref": "d", "kind": "AGENT", "action": "DEPLOY", "id": "$agentId" },
                            { "ref": "bad", "kind": "AGENT", "action": "UPDATE", "id": "${UUID.randomUUID()}", "changes": [] } ] }""",
                ).shouldBeInstanceOf<PlanningResult.Refused>()

            refused.reasons shouldHaveSize 1
            refused.errors shouldHaveSize 1
        }

        "with deployment off, ENABLE and what does not change a deployment are planned" {
            listOf(enable, createNotDeployed, updateInstructions, updateEnabled).forEach { proposal ->
                plan(allowAgentDeployment = false, json = proposal).shouldBeInstanceOf<PlanningResult.Planned>()
            }
        }

        "with deployment off, the warning on a new agent that is not deployed says an admin has to deploy it" {
            val planned = plan(allowAgentDeployment = false, json = createNotDeployed).shouldBeInstanceOf<PlanningResult.Planned>()

            planned.plan.warnings.single() shouldContain "until a namespace admin deploys it"
        }

        "there is no way to deploy to a user group through the tool: it has no such kind" {
            val invalid =
                plan(
                    allowAgentDeployment = false,
                    json = """{ "operations": [ { "ref": "g", "kind": "USER_GROUP", "action": "DEPLOY", "id": "$agentId" } ] }""",
                ).shouldBeInstanceOf<PlanningResult.Invalid>()

            invalid.errors.single() shouldContain "kind must be one of"
        }

        "with deployment on, every change of deployment is planned, and the warnings are the usual ones" {
            changesOfDeployment.forEach { proposal ->
                plan(allowAgentDeployment = true, json = proposal).shouldBeInstanceOf<PlanningResult.Planned>()
            }
            val planned = plan(allowAgentDeployment = true, json = createNotDeployed).shouldBeInstanceOf<PlanningResult.Planned>()

            planned.plan.warnings.single() shouldNotContain "admin"
            plan(allowAgentDeployment = true, json = deploy).shouldBeInstanceOf<PlanningResult.Planned>().plan.warnings.shouldBeEmpty()
        }
    })
