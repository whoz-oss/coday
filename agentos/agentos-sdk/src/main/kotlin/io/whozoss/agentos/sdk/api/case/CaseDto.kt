package io.whozoss.agentos.sdk.api.case

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegation
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import java.time.Instant
import java.util.UUID

/**
 * HTTP DTO for Case entities — used as both request body and response body on
 * the `/api/cases` endpoints.
 *
 * This is the canonical type shared between agentos-service and external consumers
 * (e.g. the Copilot module in the whoz repo). Validation annotations (`@NotNull`) are
 * `compileOnly` in the SDK — they are only active when jakarta.validation-api is on
 * the classpath at runtime (which it is in agentos-service via Spring Boot).
 *
 * @property id Server-assigned UUID. Null on create requests; always present in responses.
 * @property namespaceId The namespace this case belongs to. Required on create.
 * @property status Current lifecycle status. Defaults to [CaseStatus.CREATED] on create.
 * @property title Optional human-readable title.
 * @property created Server-set creation timestamp. Present in responses only.
 * @property modified Server-set last-modification timestamp. Present in responses only.
 * @property lastMessageAt Timestamp of the most recent message in this case. Present in responses only.
 *   Null for cases that have never received a message. Used as the primary sort key in conversation lists.
 * @property removed Soft-delete flag. False by default.
 * @property favorite Per-user favorite flag. Populated by all read endpoints except `listByUser` and
 *   `listByUserExternalId` where the target user may differ from the caller. Defaults to false on create.
 * @property role The caller's direct relation on this case (`ADMIN` or `MEMBER`), or null when the
 *   caller has no direct edge (e.g. transitive namespace-admin access). Same population rules as `favorite`.
 * @property readAt Timestamp of the caller's last read of this case, or null when the case has never
 *   been opened by this user (meaning it is unread). Same population rules as `favorite`.
 * @property invitedAgentNames Names of the agents invited into the case as silent observers. Read-only: ignored on
 *   create and update, changed through `PUT /api/cases/{caseId}/agents` only.
 * @property scheduledPromptId Id of the ScheduledPrompt this case is attributed to, or null when the
 *   case was started by a human user or a delegation tool. Set on the case of the scheduled run itself,
 *   and inherited by any case started from it via a `FreeCaseStarter` tool (one level only: the direct
 *   caller's value is copied). This covers the AgentLoop pattern — scheduler → loop case → one case per
 *   entity — where each leaf case is correctly attributed to the scheduled prompt. There is no risk of
 *   unintended multi-level propagation: the start depth rule prevents a started case from starting
 *   another one, so only a top-level case can carry a non-null `scheduledPromptId` when calling the
 *   service.
 * @property runCostThreshold Per-case override of the run cost threshold, in the platform currency
 *   unit. On a root case, null means "inherit from the namespace or platform default", never "no limit" or
 *   "zero". A sub-case does not inherit: its root case's threshold covers the whole tree, and null means it
 *   has no threshold of its own. Can be set upfront when the caller anticipates a costly run, or written
 *   by the cost-enforcement mechanism when the user chooses to continue after a breach. A stored value is
 *   always absolute and independent of platform or namespace config changes.
 * @property worktree Create only, null in responses. Whether a new top-level case gets the worktree its
 *   namespace creates for every case: null leaves it to the namespace's settings, false creates an ordinary
 *   case, true requires it and refuses the creation when the namespace does not create one or cannot. Must be
 *   null for a sub-case, which shares its root case's worktree.
 * @property delegation Whether the agents of the case may delegate to sub-agents. Accepted on create only; null on
 *   create means true. With false, no agent of the case gets the delegation tool, whatever its `subAgents`; true
 *   grants nothing beyond each agent's own `subAgents`. Always present in responses. Sub-cases do not inherit it.
 */
@Schema(name = "Case")
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseDto(
    val id: UUID? = null,
    @field:NotNull(message = "namespaceId must not be null")
    val namespaceId: UUID,
    val status: CaseStatus = CaseStatus.CREATED,
    val title: String? = null,
    val parentCaseId: UUID? = null,
    val scheduledPromptId: UUID? = null,
    @field:Schema(
        description =
            "Per-case override of the run cost threshold, in the platform currency unit. " +
                "On a root case, null means inherit from the namespace or platform default (never \"no limit\" or " +
                "\"zero\"). A sub-case does not inherit: its root case's threshold covers the whole tree, and null " +
                "means it has no threshold of its own. " +
                "Set upfront for costly runs, or written by the enforcement mechanism on continuation.",
    )
    @field:Min(value = 0, message = "runCostThreshold must be zero or positive")
    val runCostThreshold: Double? = null,
    /**
     * Per-case override of the reasoning effort of the agents running in the case. Null means each
     * agent uses the effort of its model. Replaces the effort of every agent's model, whatever it has
     * configured; not sent to Anthropic and Gemini providers. Accepted on create; changed afterwards
     * through `PUT /api/cases/{id}/reasoning-effort` only (`PUT /api/cases/{id}` ignores it).
     */
    @field:Schema(
        description =
            "Per-case override of the reasoning effort of the agents running in the case. " +
                "Null means each agent uses the effort of its model. Replaces the model effort of every agent, " +
                "whatever the model has configured; not sent to Anthropic and Gemini providers.",
    )
    val reasoningEffort: ReasoningEffort? = null,
    /**
     * Per-case override of the AI model of the agents running in the case (an alias or an API model name). Null
     * means each agent uses its own model. Replaces the model of every agent of the case; sub-cases do not inherit
     * it. Accepted on create, where an unknown name is refused; changed afterwards through
     * `PUT /api/cases/{id}/model` only (`PUT /api/cases/{id}` ignores it).
     */
    @field:Schema(
        description =
            "Per-case override of the AI model of the agents running in the case (an alias or an API model name). " +
                "Null means each agent uses its own model. Replaces the model of every agent of the case; " +
                "sub-cases do not inherit it.",
    )
    val modelName: String? = null,
    /**
     * Short summary of the case (what it is about, where it stands), generated and refreshed by the
     * server after agent turns. Null until the first one. Read-only: ignored on create and update.
     */
    @field:Schema(
        description =
            "Short server-generated summary of the case, refreshed after agent turns and matched by the case " +
                "search. Null until the first one. Read-only: ignored on create and update.",
    )
    val summary: String? = null,
    val created: Instant? = null,
    val modified: Instant? = null,
    /**
     * Timestamp of the most recent message in this case, or null when no message has been sent yet.
     * List endpoints sort by this field descending (most recently active first).
     */
    val lastMessageAt: Instant? = null,
    val removed: Boolean = false,
    /**
     * Per-user favorite flag. Populated by all read endpoints (list, getById, getByIds, update);
     * create returns the default `false`.
     */
    val favorite: Boolean = false,
    /**
     * The caller's direct relation on this case (`ADMIN` or `MEMBER`), or `null` when the
     * caller has no direct edge (e.g. transitive namespace-admin access). Populated by all
     * read endpoints; null on create and on "list by target user" endpoints.
     */
    @field:Schema(description = "The caller's direct relation on this case", allowableValues = ["ADMIN", "MEMBER"])
    val role: String? = null,
    /**
     * Timestamp of the caller's last read of this case. Null means the case has never been
     * opened by this user (i.e. it is unread). Populated by all read endpoints that include
     * caller metadata (same rules as `favorite`). Not populated on create or on "list by
     * target user" endpoints where the target may differ from the caller.
     */
    @field:Schema(description = "Timestamp of the caller's last read. Null = never read (unread).")
    val readAt: Instant? = null,
    @field:Schema(
        description =
            "Create only. Whether a new top-level case gets the worktree its namespace creates for every case. " +
                "Null leaves it to the namespace's settings, false creates an ordinary case, true requires it " +
                "and refuses the creation when the namespace does not create one or cannot. " +
                "Must be null for a sub-case.",
    )
    val worktree: Boolean? = null,
    @field:Schema(
        description =
            "Whether the agents of the case may delegate to sub-agents. Accepted on create only (null means true); " +
                "ignored on update. With false, no agent of the case gets the delegation tool, whatever its " +
                "subAgents; true grants nothing beyond each agent's own subAgents. Sub-cases do not inherit it.",
    )
    val delegation: Boolean? = null,
    @field:Schema(
        description =
            "Names of the agents invited into the case as silent observers, who raise their hand when they spot " +
                "a risk. Empty when nobody is invited. Read-only: ignored on create and update, changed through " +
                "PUT /api/cases/{caseId}/agents only.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val invitedAgentNames: List<String> = emptyList(),
    @field:Schema(
        description =
            "Project the case belongs to, null for a namespace-level case. Accepted on create only (a sub-case " +
                "takes its parent's); changed afterwards through POST /api/cases/{id}/move only.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val projectId: UUID? = null,
    @field:Schema(
        description =
            "Case-level confirmation delegation, read only when the namespace setting is PER_CASE: whether a case " +
                "administrator may approve or reject the tool confirmations of the user a run acts for. Null reads as " +
                "DISALLOW. Read-only here: changed through PUT /api/cases/{id}/confirmation-delegation only.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val confirmationDelegation: ConfirmationDelegation? = null,
)
