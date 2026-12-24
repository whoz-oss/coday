package io.whozoss.agentos.configAgent

import io.whozoss.agentos.sdk.api.configChange.ConfigAction
import io.whozoss.agentos.sdk.api.configChange.ConfigAffects
import io.whozoss.agentos.sdk.api.configChange.ConfigDeployTarget
import io.whozoss.agentos.sdk.api.configChange.ConfigKind
import tools.jackson.databind.JsonNode

/**
 * One frozen operation.
 *
 * - `CREATE`: [scope] and [value] (the DTO fields, `{"$op": "<ref>"}` standing for the id an
 *   earlier operation created), plus [deployTo] for an agent. A namespace has [value] only. An
 *   integration with [copyFrom] starts from that integration's real fields, read by the server at
 *   apply time and never shown to the agent, and [value] only overrides some of them.
 * - `UPDATE`: [target] and [changes], merged by the server onto the full DTO it re-reads.
 * - `ENABLE`, `DISABLE`: [target] only.
 * - `DEPLOY`, `UNDEPLOY`: [target], plus [scope] when the namespace is one the plan creates.
 *
 * [secrets] are paths whose values the user types into the card; they never come from the LLM.
 */
data class PlannedOperation(
    val ref: String,
    val kind: ConfigKind,
    val action: ConfigAction,
    val target: PlannedTarget? = null,
    val scope: PlannedScope? = null,
    val value: JsonNode? = null,
    val changes: List<PlannedChange> = emptyList(),
    val secrets: List<SecretSlot> = emptyList(),
    val deployTo: ConfigDeployTarget? = null,
    val copyFrom: PlannedTarget? = null,
    val dependsOn: List<String> = emptyList(),
    val affects: ConfigAffects,
) {
    /**
     * Whether applying this operation changes where an agent is deployed or takes it away from its users: DEPLOY,
     * UNDEPLOY, DISABLE (it undeploys), an agent created deployed, an update of /deployedOnNamespace to any value
     * (true deploys, false undeploys), or an update that disables the agent (a save that leaves it disabled undeploys
     * it). ENABLE never deploys (WZ-36848) and is not covered, by decision of the product owner.
     *
     * A function and not a property on purpose: this class is serialized into the frozen plan and hashed, so a new
     * serialized field would change the hash of every plan already stored.
     */
    fun changesAgentDeployment(): Boolean =
        kind == ConfigKind.AGENT &&
            when (action) {
                ConfigAction.DEPLOY, ConfigAction.UNDEPLOY, ConfigAction.DISABLE -> true
                ConfigAction.ENABLE -> false
                ConfigAction.CREATE -> deployTo == ConfigDeployTarget.NAMESPACE || isTrueNode(value?.get(DEPLOYED_ON_NAMESPACE))
                ConfigAction.UPDATE -> changes.any { it.setsDeployment() || it.disablesAgent() }
            }

    private companion object {
        const val DEPLOYED_ON_NAMESPACE = "deployedOnNamespace"
        const val ENABLED = "enabled"

        /** Any value at /deployedOnNamespace: true deploys, false undeploys. A JSON null or a removal keeps the state. */
        fun PlannedChange.setsDeployment(): Boolean =
            path == "/$DEPLOYED_ON_NAMESPACE" && !remove && after != null && !after.isNull

        /** /enabled read as false: the save leaves the agent disabled, which undeploys it. A null keeps `enabled`. */
        fun PlannedChange.disablesAgent(): Boolean = path == "/$ENABLED" && !remove && isFalseNode(after)

        /**
         * Whether the REST layer would read [node] as true. Jackson coerces the strings "true" and the non-zero
         * numbers to a boolean, so a guard on the boolean node alone would let `"true"` or `1` through.
         */
        fun isTrueNode(node: JsonNode?): Boolean =
            when {
                node == null -> false
                node.isBoolean -> node.booleanValue()
                node.isString -> node.stringValue().trim().equals("true", ignoreCase = true)
                node.isNumber -> node.asDouble() != 0.0
                else -> false
            }

        /** Whether the REST layer would read [node] as false: the mirror of [isTrueNode]. Null or absent is not false. */
        fun isFalseNode(node: JsonNode?): Boolean =
            when {
                node == null -> false
                node.isBoolean -> !node.booleanValue()
                node.isString -> node.stringValue().trim().equals("false", ignoreCase = true)
                node.isNumber -> node.asDouble() == 0.0
                else -> false
            }
    }
}
