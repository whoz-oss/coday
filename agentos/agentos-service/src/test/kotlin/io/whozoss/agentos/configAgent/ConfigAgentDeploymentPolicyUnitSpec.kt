package io.whozoss.agentos.configAgent

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.whozoss.agentos.sdk.api.configChange.ConfigAction
import io.whozoss.agentos.sdk.api.configChange.ConfigAffects
import io.whozoss.agentos.sdk.api.configChange.ConfigDeployTarget
import io.whozoss.agentos.sdk.api.configChange.ConfigKind
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant
import java.util.UUID

/**
 * What counts as an agent deployment in a plan of the config agent, and what the platform setting does with it:
 * refused at propose time and at apply time, logged, and off by default.
 */
class ConfigAgentDeploymentPolicyUnitSpec :
    StringSpec({
        val mapper = jacksonObjectMapper()
        val namespaceId = UUID.randomUUID()
        val callerId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val target = PlannedTarget(id = UUID.randomUUID(), name = "dev", namespaceId = namespaceId, userId = null)

        fun json(text: String): JsonNode = mapper.readTree(text)

        fun op(
            action: ConfigAction,
            kind: ConfigKind = ConfigKind.AGENT,
            ref: String = "op1",
            deployTo: ConfigDeployTarget? = null,
            value: JsonNode? = null,
            changes: List<PlannedChange> = emptyList(),
        ) = PlannedOperation(
            ref = ref,
            kind = kind,
            action = action,
            target = target.takeUnless { action == ConfigAction.CREATE },
            scope = PlannedScope(namespaceId = namespaceId, userId = null).takeIf { action == ConfigAction.CREATE },
            value = value,
            changes = changes,
            deployTo = deployTo,
            affects = ConfigAffects.NAMESPACE_MEMBERS,
        )

        fun deployedOnNamespace(
            raw: String?,
            remove: Boolean = false,
        ) = op(
            ConfigAction.UPDATE,
            changes = listOf(PlannedChange(path = "/deployedOnNamespace", after = raw?.let(::json), remove = remove)),
        )

        val context =
            ProposalContext(
                callerId = callerId,
                namespaceId = namespaceId,
                caseId = caseId,
                agentName = "configurator",
                questionId = UUID.randomUUID(),
                now = Instant.EPOCH,
            )

        fun plan(vararg operations: PlannedOperation) =
            ConfigChangePlan(
                questionId = context.questionId,
                caseId = caseId,
                namespaceId = namespaceId,
                recipientUserId = callerId,
                agentName = "configurator",
                summary = "s",
                createdAt = Instant.EPOCH,
                expiresAt = Instant.EPOCH,
                order = operations.map { it.ref },
                operations = operations.toList(),
            )

        "agent deployment is off by default" {
            ConfigAgentProperties().allowAgentDeployment shouldBe false
        }

        "a DEPLOY, an agent created with deployTo NAMESPACE or deployedOnNamespace true, and an update to deployedOnNamespace true request a deployment" {
            op(ConfigAction.DEPLOY).requestsAgentDeployment() shouldBe true
            op(ConfigAction.CREATE, deployTo = ConfigDeployTarget.NAMESPACE, value = json("""{"name":"a"}""")).requestsAgentDeployment() shouldBe true
            op(
                ConfigAction.CREATE,
                deployTo = ConfigDeployTarget.NONE,
                value = json("""{"name":"a","deployedOnNamespace":true}"""),
            ).requestsAgentDeployment() shouldBe true
            deployedOnNamespace("true").requestsAgentDeployment() shouldBe true
        }

        "a deployedOnNamespace written as the string or the number the REST layer reads as true is a deployment too" {
            deployedOnNamespace("\"true\"").requestsAgentDeployment() shouldBe true
            deployedOnNamespace("1").requestsAgentDeployment() shouldBe true
            op(
                ConfigAction.CREATE,
                deployTo = ConfigDeployTarget.NONE,
                value = json("""{"name":"a","deployedOnNamespace":"true"}"""),
            ).requestsAgentDeployment() shouldBe true
        }

        "what only narrows or leaves access alone is not a deployment" {
            op(ConfigAction.UNDEPLOY).requestsAgentDeployment() shouldBe false
            op(ConfigAction.ENABLE).requestsAgentDeployment() shouldBe false
            op(ConfigAction.DISABLE).requestsAgentDeployment() shouldBe false
            op(ConfigAction.CREATE, deployTo = ConfigDeployTarget.NONE, value = json("""{"name":"a"}""")).requestsAgentDeployment() shouldBe false
            op(
                ConfigAction.CREATE,
                deployTo = ConfigDeployTarget.NONE,
                value = json("""{"name":"a","deployedOnNamespace":false}"""),
            ).requestsAgentDeployment() shouldBe false
            deployedOnNamespace("false").requestsAgentDeployment() shouldBe false
            deployedOnNamespace(null, remove = true).requestsAgentDeployment() shouldBe false
            op(
                ConfigAction.UPDATE,
                changes = listOf(PlannedChange(path = "/instructions", after = json(""""true""""))),
            ).requestsAgentDeployment() shouldBe false
        }

        "only an agent can be deployed" {
            ConfigKind.entries.filter { it != ConfigKind.AGENT }.forEach { kind ->
                op(ConfigAction.CREATE, kind = kind, deployTo = ConfigDeployTarget.NAMESPACE, value = json("""{"name":"a"}"""))
                    .requestsAgentDeployment() shouldBe false
                op(ConfigAction.CREATE, kind = kind, value = json("""{"name":"a","deployedOnNamespace":true}"""))
                    .requestsAgentDeployment() shouldBe false
                op(ConfigAction.DEPLOY, kind = kind).requestsAgentDeployment() shouldBe false
            }
        }

        "the rule is a function: a serialized operation carries no new key, so frozen plans keep their hash" {
            val tree = mapper.valueToTree<JsonNode>(op(ConfigAction.DEPLOY))

            tree.has("requestsAgentDeployment") shouldBe false
            tree.has("agentDeployment") shouldBe false
            tree.propertyNames().asSequence().toSet() shouldBe
                setOf("ref", "kind", "action", "target", "scope", "value", "changes", "secrets", "deployTo", "copyFrom", "dependsOn", "affects")
        }

        "when agents may not deploy, a proposal gets one reason per deploying operation, prefixed by its ref" {
            val policy = ConfigAgentDeploymentPolicy(ConfigAgentProperties(allowAgentDeployment = false))

            val reasons =
                policy.refusals(
                    listOf(
                        op(ConfigAction.DEPLOY, ref = "deploy"),
                        op(ConfigAction.UNDEPLOY, ref = "undeploy"),
                        deployedOnNamespace("true").copy(ref = "flag"),
                    ),
                    context,
                )

            reasons shouldHaveSize 2
            reasons[0] shouldStartWith "deploy: "
            reasons[1] shouldStartWith "flag: "
            reasons.forEach {
                it shouldContain "reserved to the namespace admin"
                it shouldContain "Do not propose it again"
            }
        }

        "when agents may deploy, nothing is refused at either checkpoint" {
            val policy = ConfigAgentDeploymentPolicy(ConfigAgentProperties(allowAgentDeployment = true))
            val deploy = op(ConfigAction.DEPLOY)

            policy.allowed shouldBe true
            policy.refusals(listOf(deploy), context).shouldBeEmpty()
            policy.refusal(deploy, plan(deploy)) shouldBe null
        }

        "at apply time a deploying operation is refused with the fixed message and an operation that does not deploy is not" {
            val policy = ConfigAgentDeploymentPolicy(ConfigAgentProperties(allowAgentDeployment = false))
            val deploy = op(ConfigAction.DEPLOY)
            val undeploy = op(ConfigAction.UNDEPLOY, ref = "op2")

            policy.refusal(deploy, plan(deploy, undeploy)) shouldBe ConfigAgentDeploymentPolicy.AGENT_DEPLOYMENT_RESERVED
            policy.refusal(undeploy, plan(deploy, undeploy)) shouldBe null
        }

        "each refusal is logged as a warning with the agent, the target and the scope" {
            val policyLogger = LoggerFactory.getLogger(ConfigAgentDeploymentPolicy::class.java) as Logger
            val logs = ListAppender<ILoggingEvent>().also { it.start() }
            policyLogger.addAppender(logs)
            try {
                val policy = ConfigAgentDeploymentPolicy(ConfigAgentProperties(allowAgentDeployment = false))
                val deploy = op(ConfigAction.DEPLOY)
                val create =
                    op(
                        ConfigAction.CREATE,
                        ref = "new",
                        deployTo = ConfigDeployTarget.NAMESPACE,
                        value = json("""{"name":"fresh"}"""),
                    )

                policy.refusals(listOf(deploy, create), context)
                policy.refusal(deploy, plan(deploy))

                val warnings = logs.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
                warnings shouldHaveSize 3
                warnings.forEach {
                    it shouldContain "agent=configurator"
                    it shouldContain "case=$caseId"
                    it shouldContain "scope=$namespaceId"
                }
                warnings[0] shouldContain "target=${target.id}"
                warnings[0] shouldContain "op=op1 action=DEPLOY"
                warnings[1] shouldContain "target=fresh"
            } finally {
                policyLogger.detachAppender(logs)
                logs.stop()
            }
        }
    })
