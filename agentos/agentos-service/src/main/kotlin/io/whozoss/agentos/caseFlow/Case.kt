package io.whozoss.agentos.caseFlow

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.Entity
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID

/**
 * Persistent data model representing a case.
 *
 * Implements [Entity] for standard CRUD operations.
 *
 * @JsonIgnoreProperties(ignoreUnknown = true) is required because the [Entity]
 * interface exposes a computed `id` property (delegating to metadata.id) which
 * Jackson serialises into the JSON but is not a constructor parameter — so
 * deserialisation must silently skip it.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class Case(
    override val metadata: EntityMetadata = EntityMetadata(),
    val namespaceId: UUID,
    val status: CaseStatus = CaseStatus.CREATED,
    val title: String = "Case ${metadata.id}",
    /**
     * Id of the parent case when this case was created by a delegation tool.
     * Null for top-level cases created directly by a user.
     */
    val parentCaseId: UUID? = null,
    /**
     * Id of the [io.whozoss.agentos.scheduledPrompt.ScheduledPrompt] that triggered this case: the case of a
     * scheduled run, or a case started from it with a `FreeCaseStarter` tool, which inherits it
     * ([io.whozoss.agentos.casePlugin.CaseStarterService]). Null for cases started by a human user or a
     * delegation tool.
     */
    val scheduledPromptId: UUID? = null,
    /**
     * Id of the case whose agent started this one with the `FreeCaseStarter` tool
     * ([io.whozoss.agentos.casePlugin.CaseStarterService]). Null for cases started otherwise.
     *
     * A trace of provenance, unlike [parentCaseId]: a started case is a top-level case in every other
     * respect (own lifecycle, workspace, cost and delegation depth). The only thing that reads it is the rule
     * that keeps a started case, and the cases delegated from it, from starting another one.
     */
    val originCaseId: UUID? = null,
    /**
     * Id of the case this one continues ("Continue in...", [CaseContinuationService]): the conversation of that case
     * was handed over to this one, in another namespace. Null for cases created otherwise.
     *
     * A trace of provenance only. Unlike [originCaseId] it is read by no rule: a continued case is a top-level case
     * in every respect, and its agents may still start cases.
     */
    val continuedFromCaseId: UUID? = null,
    /**
     * Per-case override of the run cost threshold, expressed in the platform's currency unit.
     *
     * **On a root case, `null` means "inherit from the namespace or platform default", never "no limit" or
     * "zero".** A sub-case does not inherit: its usage counts toward its root case's threshold, which covers the
     * whole tree, and `null` means it has no threshold of its own.
     *
     * This field serves two purposes:
     * - **Upfront configuration**: set before a run when the caller knows the work ahead will
     *   be costly (e.g. a large refactoring session). Lets the user pre-authorise a higher spend
     *   without being interrupted mid-run.
     * - **Negotiation materialisation**: written by the cost-enforcement mechanism when the user chooses to continue after a threshold breach. A new absolute
     *   value is persisted, never a delta or a multiplier, so the stored fact is independent of
     *   any platform or namespace configuration that may change later.
     */
    val runCostThreshold: Double? = null,
    /**
     * Per-case override of the reasoning effort of the agents that run in this case.
     *
     * **`null` means "use the effort of each agent's model"** ([io.whozoss.agentos.sdk.aiProvider.AiModel.reasoningEffort]).
     * Read at the start of each agent run (each step of a message, redirects included), never during one.
     * Replaces the effort of every agent's model, whatever it has configured; the provider's API type then
     * decides what is sent (nothing for Anthropic and Gemini). Sub-cases do not inherit it.
     */
    val reasoningEffort: ReasoningEffort? = null,
    /**
     * Per-case override of the AI model of the agents that run in this case: an alias or an API model name,
     * resolved like [io.whozoss.agentos.agentConfig.AgentConfig.modelName] (alias first, then API name).
     *
     * **`null` means "use the model of each agent"** ([io.whozoss.agentos.agentConfig.AgentConfig.modelName], else the
     * namespace default). Read at the start of each agent run, never during one. Replaces the model of every agent
     * that runs in the case; a name that no longer resolves falls back to the agent's own model. The reasoning effort
     * of the case, when set, still applies on top of the chosen model. Sub-cases do not inherit it: a sub-case gets a
     * model only when the delegating agent passes one explicitly.
     */
    val modelName: String? = null,
    /**
     * Whether the agents of this case may delegate to sub-agents.
     *
     * **`false` takes the delegation tool away from every agent of the case**, whatever its
     * [io.whozoss.agentos.agentConfig.AgentConfig.subAgents]; `true` grants nothing beyond them. Set at creation only
     * and read at the start of each agent run. Sub-cases do not inherit it: a case without delegation starts none
     * through the delegation tool. A caller that only follows the events of one case (the Factory) sets it to
     * `false`, so no work happens out of its sight, without stripping `subAgents` from agents that are shared.
     */
    val delegation: Boolean = true,
    /**
     * Short LLM-written summary of what the case is about and where it stands, kept up to date by
     * [CaseSummaryService] and used by the case search. Null until the first summary is generated.
     *
     * Written by the service only: REST clients cannot set it (create and update ignore it).
     */
    val summary: String? = null,
    /**
     * Number of user messages the case had when [summary] was last generated. Drives the refresh
     * rule (a new summary once enough user messages have followed). Null when there is no summary yet.
     */
    val summaryMessageCount: Int? = null,
    /**
     * Names of the agents invited into the case as silent observers (the "room"): they watch the discussion and
     * raise their hand ([CaseRoomObserverService]) when they spot a risk, a contradiction or a blind spot. A name is
     * the exact [io.whozoss.agentos.agentConfig.AgentConfig.name] of an agent deployed in the namespace of the case.
     * Empty means nobody observes, which is the default.
     *
     * Written by [CaseService.setInvitedAgents] only: REST clients cannot set it through create and update, nor
     * through `PUT /api/cases/{id}` (which keeps it as it is).
     */
    val invitedAgentNames: List<String> = emptyList(),
    /**
     * Id of the [io.whozoss.agentos.project.Project] the case belongs to, null for a namespace-level case (every
     * case created before projects existed).
     *
     * A property only, no edge: moving a case is one property write per case of its tree. A sub-case always shares
     * the project of its parent. Set on creation, then changed by [CaseService.moveCase] only. The permission rule
     * of a case with a project is documented on [io.whozoss.agentos.permissions.Neo4jPermissionRepository].
     */
    val projectId: UUID? = null,
    /**
     * The work environment the case works in ([io.whozoss.agentos.git.WorkEnvironment]); null = the namespace root.
     * Set at creation, `PUT /api/cases/{id}` ignores it.
     *
     * A top-level case takes the environment allocated for it, if any ([CaseWorkspaceProvisioning.allocateEnvironment]);
     * a sub-case copies its parent's. Like [projectId] a property only, no edge, and the environment is looked up by
     * id: nothing walks the case hierarchy to find it.
     *
     * **Named debt:** `null` stands for the namespace root, which is **not modelled as an environment** (it has no
     * row and no id). Step 4b of #2242 (`WorkEnvironmentChangedEvent`) will need an explicit target "root" for a
     * change to or from it; until then, `null` is the only way to say it.
     */
    val environmentId: UUID? = null,
) : Entity
