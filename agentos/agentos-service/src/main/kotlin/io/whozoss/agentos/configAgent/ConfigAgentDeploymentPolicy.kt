package io.whozoss.agentos.configAgent

import io.whozoss.agentos.sdk.api.configChange.ConfigAction
import mu.KLogging
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Decides whether a plan of the config agent may deploy, undeploy or disable an agent, words the refusal and logs it.
 *
 * Whether an operation changes a deployment is a fact of the operation ([PlannedOperation.changesAgentDeployment]);
 * whether the platform lets an agent do it is [ConfigAgentProperties.allowAgentDeployment]. This policy joins the two
 * for the two checkpoints: [refusals] when the agent proposes, [refusal] when the user applies a plan frozen earlier,
 * possibly while the setting was still on. The manual changes of an admin never go through here.
 */
@Component
class ConfigAgentDeploymentPolicy(
    properties: ConfigAgentProperties,
) {
    /** Whether the platform lets the config agent deploy, undeploy or disable agents. */
    val allowed: Boolean = properties.allowAgentDeployment

    /** One refusal reason per operation that changes a deployment, prefixed by its ref; empty when allowed. Logs each one. */
    fun refusals(
        operations: List<PlannedOperation>,
        context: ProposalContext,
    ): List<String> =
        operations.filter { refused(it) }.map { op ->
            logRefusal(
                op = op,
                agentName = context.agentName,
                caseId = context.caseId,
                userId = context.callerId,
                scope = proposalScopeOf(op, context),
            )
            "${op.ref}: deploying, undeploying or disabling an agent is reserved to the namespace admin, who does it manually. " +
                "Do not propose it again: remove this operation (for a new agent, use deployTo NONE) and tell the user " +
                "to make the change from the agent's configuration or from a user group."
        }

    /** The refusal message for one operation of a frozen plan at apply time, or null when it may run. Logs it. */
    fun refusal(
        op: PlannedOperation,
        plan: ConfigChangePlan,
    ): String? =
        AGENT_DEPLOYMENT_RESERVED.takeIf { refused(op) }?.also {
            logRefusal(
                op = op,
                agentName = plan.agentName,
                caseId = plan.caseId,
                userId = plan.recipientUserId,
                scope = appliedScopeOf(op, plan),
            )
        }

    private fun refused(op: PlannedOperation): Boolean = !allowed && op.changesAgentDeployment()

    private fun proposalScopeOf(
        op: PlannedOperation,
        context: ProposalContext,
    ): String =
        when (op.action) {
            ConfigAction.UPDATE, ConfigAction.DISABLE -> (op.target?.namespaceId ?: context.namespaceId).toString()
            else -> op.scope?.namespaceRef?.let { "\$op:$it" } ?: (op.scope?.namespaceId ?: context.namespaceId).toString()
        }

    private fun appliedScopeOf(
        op: PlannedOperation,
        plan: ConfigChangePlan,
    ): String =
        when (op.action) {
            ConfigAction.UPDATE, ConfigAction.DISABLE -> (op.target?.namespaceId ?: plan.namespaceId).toString()
            else -> op.scope?.namespaceRef?.let { "\$op:$it" } ?: plan.deploymentNamespaceOf(op, emptyMap()).toString()
        }

    private fun logRefusal(
        op: PlannedOperation,
        agentName: String,
        caseId: UUID,
        userId: UUID,
        scope: String,
    ) {
        val target = op.target?.id?.toString() ?: ConfigJson.nameOf(op.kind, op.value)
        logger.warn {
            "[ConfigAgent] refused agent deployment change (allowAgentDeployment=false): agent=$agentName case=$caseId user=$userId " +
                "op=${op.ref} action=${op.action} target=$target scope=$scope"
        }
    }

    companion object : KLogging() {
        /** Fixed text: the apply answer is replayed to the LLM and must stay a template. */
        const val AGENT_DEPLOYMENT_RESERVED =
            "Deploying, undeploying or disabling an agent is reserved to the namespace admin, who does it manually."
    }
}
