package io.whozoss.agentos.configAgent

import io.whozoss.agentos.agent.AgentInterrupt
import io.whozoss.agentos.git.GitRepositoryIntegration
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * `AGENTOS_CONFIG__propose`: freezes a configuration change and asks the user to apply it.
 *
 * Writes nothing. A valid plan suspends the run on a question addressed to the user the agent runs
 * for; the plan itself rides on this call's `ToolResponseEvent` (`structuredOutput`), and the card
 * applies it through `ConfigChangeController` when that user clicks Apply. The answer the server
 * posts then resumes the agent.
 */
class ConfigProposeTool(
    private val callerId: UUID?,
    private val namespaceId: UUID,
    private val caseId: UUID?,
    private val agentName: String,
    private val allowAgentDeployment: Boolean,
    private val configPlanner: ConfigPlanner,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) : StandardTool<ProposeInput> {
    override val name: String = ConfigAgentIntegration.PROPOSE_TOOL_NAME
    override val version: String = "1.0.0"

    /** Only freezes a plan: the user applies it from a card, with their own rights. */
    override fun getEffect(argsJson: String?, context: ToolContext?): ToolEffect = ToolEffect.READ
    override val paramType: Class<ProposeInput> = ProposeInput::class.java

    override val description: String =
        """
        Propose a change to the AgentOS configuration. Nothing is written: the user reviews the exact plan
        in a card and clicks Apply or Reject; you then receive the result as their answer.
        Read the current state first with ${ConfigAgentIntegration.READ_TOOL_NAME}: UPDATE, ENABLE, DISABLE, DEPLOY
        and UNDEPLOY target an existing 'id'; CREATE carries a 'scope' and a 'value' with the fields of the new entity
        (the same fields as the AgentOS REST API: e.g. an agent has name, modelName (required: the model alias or name it runs on), description, instructions, enabled,
        integrations {"INTEGRATION_NAME": null or ["tool"]}, subAgents (the names of the agents it may delegate to, or
        glob patterns over those names, such as ["*"] for all of them: never an id, which matches no agent and leaves
        it unable to delegate); a prompt has name, content [..], agentConfigId;
        an integration has name, integrationType, description, parameters, authSettingName; a skill has name, description,
        body; a namespace has name, description, defaultAgentName (the agent that answers a message without @mention),
        runCostThreshold, maxToolRounds (cap on the tool rounds of one agent run; absent inherits the platform default),
        adminCaseListing (OWN, SWITCH or ALL: which cases the namespace's administrators see in their list, their own, their own with a switch to all, or all; absent inherits the platform default);
        an auth setting has name, description, authType and the fields of that type:
        ${ConfigAuthSettingTypes.description}, where * marks a secret).
        An AI provider (kind AI_PROVIDER) has name, description, apiType (OpenAI, Anthropic, Gemini, vLLM or Ollama: fixed once created),
        baseUrl, apiKey* and headers {"Name": "value"}: declare /apiKey as a secret, and /headers/<name> too for a header that
        carries a credential (Authorization, X-Api-Key...). An AI model (kind AI_MODEL) has aiProviderId (required: the id of its
        provider, or {"${'$'}op": "<ref>"} of a provider created earlier in the plan), apiModelName (required), alias (e.g. BIG,
        SMALL: what an agent's modelName refers to), description, priority, temperature, maxCompletionTokens, contextWindow,
        pricing, reasoningEffort, supportsAdvancedExecution. A model has no scope of its own: it takes its provider's, so give
        it no 'scope', namespaceId or userId.
        A namespace's Git repository, which gives each case its worktree, is an integration of type
        ${GitRepositoryIntegration.TYPE} (one per namespace, shared) with parameters ${GitRepositoryIntegration.PARAM_REPOSITORY_URL},
        ${GitRepositoryIntegration.PARAM_MAIN_BRANCH}, ${GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME} (name of an auth setting, resolved like an integration's authSettingName), ${GitRepositoryIntegration.PARAM_AUTO_WORKTREE}, ${GitRepositoryIntegration.PARAM_SETUP_COMMAND}.
        To copy an integration exactly, give 'copyFrom' its id: the server copies its real parameters, which you never
        see, and 'value' only overrides some fields (e.g. {"parameters": {"${GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME}": "<auth setting name>"}}).
        To use the id of an entity created earlier in the same plan, write {"${'$'}op": "<ref>"}.
        Never write a secret (API key, token, password, client secret): declare its path in 'secrets' and the user types it in the card.
        A new agent needs 'enabled' (true, or false for a draft nobody can use) and 'deployTo': NAMESPACE so members can
        use it, or NONE. A new namespace should name its defaultAgentName.
        Entities live on the platform, in this namespace, in a namespace the user administers (scope.namespaceId = its id,
        listed by ${ConfigAgentIntegration.READ_TOOL_NAME} kind 'namespace'), or in a namespace the same plan creates
        (CREATE NAMESPACE, then scope.namespaceId {"${'$'}op": "<its ref>"}). DEPLOY and UNDEPLOY take the same scope for
        the namespace to deploy on (default: this one). UPDATE NAMESPACE changes a namespace's settings.
        Configure and diagnose AgentOS only with these tools, never through its REST API, a shell or a browser: if a change
        is out of their reach, tell the user what is missing instead.
        """.trimIndent().let { text ->
            when {
                allowAgentDeployment -> text
                else -> text.replace(NEW_AGENT_DEPLOYMENT, NEW_AGENT_NOT_DEPLOYED).replace(DEPLOY_SCOPE, "")
            }
        }

    override val inputSchema: String =
        """
        {
          "type": "object",
          "properties": {
            "summary": { "type": "string", "description": "One sentence the user reads first." },
            "operations": {
              "type": "array",
              "minItems": 1,
              "maxItems": ${ConfigAgentLimits.MAX_OPERATIONS},
              "items": {
                "type": "object",
                "properties": {
                  "ref": { "type": "string", "description": "Short unique name of this operation, used by {\"${'$'}op\": ref}." },
                  "kind": { "type": "string", "enum": ["AGENT", "SKILL", "PROMPT", "INTEGRATION", "AUTH_SETTING", "AI_PROVIDER", "AI_MODEL", "NAMESPACE"], "description": "NAMESPACE, AI_PROVIDER and AI_MODEL: CREATE and UPDATE only." },
                  "action": { "type": "string", "enum": ["CREATE", "UPDATE", "ENABLE", "DISABLE", "DEPLOY", "UNDEPLOY"] },
                  "id": { "type": "string", "description": "Target id, for every action but CREATE." },
                  "scope": {
                    "type": "object",
                    "description": "CREATE (but not of a NAMESPACE or an AI_MODEL, which takes its provider's scope), and DEPLOY or UNDEPLOY on another namespace. namespaceId: \"current\" for this namespace, the id of a namespace the user administers, {\"${'$'}op\": \"<ref>\"} for a namespace created by this plan, null for platform. userId: \"me\" for a personal entity, null for a shared one.",
                    "properties": {
                      "namespaceId": { "type": ["string", "object", "null"] },
                      "userId": { "type": ["string", "null"] }
                    }
                  },
                  "value": { "type": "object", "description": "CREATE only: the fields of the new entity, without id, namespaceId or userId." },
                  "changes": {
                    "type": "array",
                    "description": "UPDATE only: fields to set or remove, by JSON Pointer path (e.g. /instructions, /integrations/MY_API).",
                    "items": {
                      "type": "object",
                      "properties": {
                        "path": { "type": "string" },
                        "value": {},
                        "remove": { "type": "boolean" }
                      },
                      "required": ["path"]
                    }
                  },
                  "secrets": {
                    "type": "array",
                    "description": "Paths the user fills in the card, e.g. /apiKey.",
                    "items": {
                      "type": "object",
                      "properties": { "path": { "type": "string" }, "label": { "type": "string" } },
                      "required": ["path"]
                    }
                  },
                  "deployTo": { "type": "string", "enum": ["NAMESPACE", "NONE"], "description": "CREATE of an AGENT only." },
                  "copyFrom": { "type": "string", "description": "CREATE of an INTEGRATION only: id of the integration whose fields the server copies; 'value' overrides some of them." }
                },
                "required": ["kind", "action"]
              }
            }
          },
          "required": ["operations"]
        }
        """.trimIndent()

    override suspend fun execute(
        input: ProposeInput?,
        context: ToolContext,
    ): ToolExecutionResult =
        when {
            callerId == null -> {
                ToolExecutionResult.error("Proposing a change needs a user: this run has none.", errorType = "NO_USER")
            }

            // The definition preview resolves the tools without a case: there is nobody to ask there.
            caseId == null -> {
                ToolExecutionResult.error(
                    "Proposing a change needs a conversation (case) to ask the user in.",
                    errorType = "NO_CASE",
                )
            }

            else -> {
                propose(input ?: ProposeInput(), callerId, caseId)
            }
        }

    /** Returns the planner's errors, or suspends the run on the question when the plan is valid. */
    private fun propose(
        input: ProposeInput,
        userId: UUID,
        case: UUID,
    ): ToolExecutionResult {
        val proposal =
            ProposalContext(
                callerId = userId,
                namespaceId = namespaceId,
                caseId = case,
                agentName = agentName,
                questionId = UUID.randomUUID(),
                now = Instant.now(clock),
            )
        return when (val result = configPlanner.plan(input, proposal)) {
            is PlanningResult.Invalid -> {
                ToolExecutionResult.error(
                    "The proposal is invalid, nothing was submitted to the user. Fix these points and call again:\n" +
                        result.errors.joinToString("\n") { "- $it" },
                    errorType = "INVALID_PROPOSAL",
                )
            }

            is PlanningResult.Refused -> {
                ToolExecutionResult.error(
                    "Changing the deployment of an agent is not allowed for agents on this platform, nothing was submitted to the user:\n" +
                        result.reasons.joinToString("\n") { "- $it" } +
                        result.errors.takeIf { it.isNotEmpty() }?.let { "\nAlso fix:\n" + it.joinToString("\n") { e -> "- $e" } }.orEmpty(),
                    errorType = AGENT_DEPLOYMENT_NOT_ALLOWED,
                )
            }

            is PlanningResult.Planned -> {
                throw AgentInterrupt.AwaitAnswer(
                    question = questionText(result.plan),
                    userId = userId,
                    questionId = proposal.questionId,
                    structuredOutput = objectMapper.valueToTree(result.plan),
                )
            }
        }
    }

    private fun questionText(plan: ConfigChangePlan): String =
        buildString {
            append(plan.summary)
            append("\n\n")
            plan.order.mapNotNull(plan::operation).forEach { append("- ").append(describe(it)).append('\n') }
            plan.warnings.forEach { append("\nWarning: ").append(it) }
            append("\n\nReview the plan in the AgentOS card, then apply or reject it.")
        }

    companion object {
        /** Non-retryable `errorType` of a proposal that deploys, undeploys or disables an agent while the platform does not allow it. */
        const val AGENT_DEPLOYMENT_NOT_ALLOWED = "AGENT_DEPLOYMENT_NOT_ALLOWED"

        /** The sentences of [description] that assume an agent can change deployments (as trimmed), and their replacement. */
        private const val NEW_AGENT_DEPLOYMENT = "'deployTo': NAMESPACE so members can\nuse it, or NONE."
        private const val NEW_AGENT_NOT_DEPLOYED =
            "'deployTo': NONE. Deploying, undeploying or disabling an agent (DEPLOY, UNDEPLOY, DISABLE, deployTo NAMESPACE, " +
                "a change of deployedOnNamespace, enabled false) is reserved to the namespace admin on this platform: never " +
                "propose it, tell the user to make the change manually."

        /** Removed when agents cannot change deployments: no deployment operation is left to take a scope. */
        private const val DEPLOY_SCOPE = "DEPLOY and UNDEPLOY take the same scope for\nthe namespace to deploy on (default: this one). "
        fun describe(op: PlannedOperation): String {
            val subject = op.target?.name ?: ConfigJson.nameOf(op.kind, op.value)
            return "${op.ref}: ${op.action} ${op.kind} $subject".trimEnd()
        }
    }
}
