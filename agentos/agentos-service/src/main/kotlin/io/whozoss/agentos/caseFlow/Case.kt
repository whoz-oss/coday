package io.whozoss.agentos.caseFlow

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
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
     * Per-case override of the run cost threshold, expressed in the platform's currency unit.
     *
     * **`null` means "inherit from the namespace or platform default", never "no limit" or "zero".**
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
     * INTERNAL key of the chat conversation this case continues (`chat-bridge:<CHANNEL>[:<thread>]`, see
     * [io.whozoss.agentos.chatbridge.ChatBridgeThreadKey]). Null for every other case. Never part of
     * [io.whozoss.agentos.sdk.api.case.CaseDto]: the web can neither read nor set it, and a web edit keeps it because it
     * copies the stored case.
     */
    val externalThreadId: String? = null,
    /**
     * INTERNAL key (`chat-bridge:SLACK:<ts>`) of the message the BOT posted for this case, so that a thread reply under that message
     * finds the case again. Null when unknown. Same isolation and same copy rules as [externalThreadId]; never in
     * [io.whozoss.agentos.sdk.api.case.CaseDto].
     *
     * It is WRITTEN by [CaseRepository.setExternalReplyThreadId], a narrow `SET` of this property only, and PRESERVED by the full saves
     * of an up-to-date object (a web edit, a status change). One window exists: a full save of a case that was read BEFORE the narrow
     * write and saved AFTER it (a status change or the case naming, a few milliseconds between a read and its save) writes the old null
     * back. Accepted: the lazy search of a reply can heal it when the case is among its 5 candidates, else a reply under the bot message
     * starts a new case.
     */
    val externalReplyThreadId: String? = null,
) : Entity
