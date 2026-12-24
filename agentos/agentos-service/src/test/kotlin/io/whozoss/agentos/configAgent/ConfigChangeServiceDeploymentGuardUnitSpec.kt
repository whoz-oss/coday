package io.whozoss.agentos.configAgent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.sdk.api.configChange.ConfigAction
import io.whozoss.agentos.sdk.api.configChange.ConfigAffects
import io.whozoss.agentos.sdk.api.configChange.ConfigChangeApplyRequest
import io.whozoss.agentos.sdk.api.configChange.ConfigChangeDecision
import io.whozoss.agentos.sdk.api.configChange.ConfigChangeState
import io.whozoss.agentos.sdk.api.configChange.ConfigDeployTarget
import io.whozoss.agentos.sdk.api.configChange.ConfigKind
import io.whozoss.agentos.sdk.api.configChange.ConfigOperationStatus
import io.whozoss.agentos.sdk.api.configChange.ConfigResultStatus
import io.whozoss.agentos.user.User
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * The apply-time guard: a plan frozen while agents could deploy, applied after the platform turned that off, does not
 * deploy. The refusal is a `DENIED` result of that operation only, nothing is written for it.
 */
class ConfigChangeServiceDeploymentGuardUnitSpec :
    StringSpec({
        val mapper = jacksonObjectMapper()
        val caller = User(externalId = "caller")
        val caseId = UUID.randomUUID()
        val questionId = UUID.randomUUID()
        val namespaceId = UUID.randomUUID()
        val agentTarget = PlannedTarget(id = UUID.randomUUID(), name = "dev", namespaceId = namespaceId, userId = null)
        val promptTarget = PlannedTarget(id = UUID.randomUUID(), name = "welcome", namespaceId = namespaceId, userId = null)

        val deploy =
            PlannedOperation(
                ref = "deploy",
                kind = ConfigKind.AGENT,
                action = ConfigAction.DEPLOY,
                target = agentTarget,
                affects = ConfigAffects.NAMESPACE_MEMBERS,
            )
        val updatePrompt =
            PlannedOperation(
                ref = "prompt",
                kind = ConfigKind.PROMPT,
                action = ConfigAction.UPDATE,
                target = promptTarget,
                changes = listOf(PlannedChange(path = "/content", after = mapper.readTree("""["hi"]"""))),
                affects = ConfigAffects.NAMESPACE_MEMBERS,
            )
        val createDeployed =
            PlannedOperation(
                ref = "create",
                kind = ConfigKind.AGENT,
                action = ConfigAction.CREATE,
                scope = PlannedScope(namespaceId = namespaceId, userId = null),
                value = mapper.readTree("""{"name":"fresh","modelName":"BIG","enabled":true}"""),
                deployTo = ConfigDeployTarget.NAMESPACE,
                affects = ConfigAffects.NAMESPACE_MEMBERS,
            )

        fun planOf(vararg operations: PlannedOperation) =
            ConfigChangePlan(
                questionId = questionId,
                caseId = caseId,
                namespaceId = namespaceId,
                recipientUserId = caller.id,
                agentName = "configurator",
                summary = "s",
                createdAt = Instant.EPOCH,
                expiresAt = Instant.EPOCH.plusSeconds(3600),
                order = operations.map { it.ref },
                operations = operations.toList(),
                planHash = "sha256:frozen",
            )

        class Fixture(
            plan: ConfigChangePlan,
        ) {
            val configWriter = mockk<ConfigWriter>()
            val service: ConfigChangeService

            init {
                val planReader = mockk<ConfigPlanReader>()
                every { planReader.load(caseId, questionId) } returns LoadedPlan(plan, mockk(), 0, emptyList())
                every { planReader.state(any(), any(), any()) } returns ConfigChangeState.OPEN
                val status = mockk<ConfigChangeStatus>()
                every { status.evaluate(any(), any(), any(), any()) } returns OperationEvaluation(ConfigOperationStatus.PENDING)
                val answer = mockk<ConfigChangeAnswer>()
                every { answer.applied(any(), any(), any()) } returns "applied"
                every { answer.post(any(), any(), any(), any()) } returns true
                every { configWriter.update(any(), any(), any()) } just Runs
                every { configWriter.create(any(), any()) } returns UUID.randomUUID()
                every { configWriter.setDeployed(any(), any(), any()) } just Runs
                every { configWriter.setEnabled(any(), any()) } just Runs
                service =
                    ConfigChangeService(
                        configPlanReader = planReader,
                        configChangeStatus = status,
                        configChangeAnswer = answer,
                        configReadService = mockk(),
                        configWriter = configWriter,
                        deploymentPolicy = ConfigAgentDeploymentPolicy(ConfigAgentProperties(allowAgentDeployment = false)),
                        clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
                    )
            }

            fun apply() = service.apply(caseId, questionId, caller, ConfigChangeApplyRequest(expectedPlanHash = "sha256:frozen"))
        }

        "a DEPLOY of an older plan is denied and nothing is written" {
            val fixture = Fixture(planOf(deploy))

            val report = fixture.apply()

            report.decision shouldBe ConfigChangeDecision.FAILED
            report.results.single().status shouldBe ConfigResultStatus.DENIED
            report.results.single().message shouldBe ConfigAgentDeploymentPolicy.AGENT_DEPLOYMENT_RESERVED
            verify(exactly = 0) { fixture.configWriter.setDeployed(any(), any(), any()) }
        }

        "an UNDEPLOY or a DISABLE of an older plan is denied and nothing is written" {
            listOf(ConfigAction.UNDEPLOY, ConfigAction.DISABLE).forEach { action ->
                val fixture = Fixture(planOf(deploy.copy(ref = "change", action = action)))

                val report = fixture.apply()

                report.decision shouldBe ConfigChangeDecision.FAILED
                report.results.single().status shouldBe ConfigResultStatus.DENIED
                report.results.single().message shouldBe ConfigAgentDeploymentPolicy.AGENT_DEPLOYMENT_RESERVED
                verify(exactly = 0) { fixture.configWriter.setDeployed(any(), any(), any()) }
                verify(exactly = 0) { fixture.configWriter.setEnabled(any(), any()) }
            }
        }

        "an ENABLE of an older plan is still applied" {
            val fixture = Fixture(planOf(deploy.copy(ref = "on", action = ConfigAction.ENABLE)))

            val report = fixture.apply()

            report.decision shouldBe ConfigChangeDecision.APPLIED
            verify(exactly = 1) { fixture.configWriter.setEnabled(agentTarget.id, true) }
        }

        "an agent created with deployTo NAMESPACE is denied before it is created, and the operations before it stay applied" {
            val fixture = Fixture(planOf(updatePrompt, createDeployed))

            val report = fixture.apply()

            report.decision shouldBe ConfigChangeDecision.PARTIAL
            report.results.map { it.status } shouldBe listOf(ConfigResultStatus.APPLIED, ConfigResultStatus.DENIED)
            report.results[1].message shouldBe ConfigAgentDeploymentPolicy.AGENT_DEPLOYMENT_RESERVED
            verify(exactly = 1) { fixture.configWriter.update(ConfigKind.PROMPT, promptTarget.id, any()) }
            verify(exactly = 0) { fixture.configWriter.create(any(), any()) }
            verify(exactly = 0) { fixture.configWriter.setDeployed(any(), any(), any()) }
        }
    })
