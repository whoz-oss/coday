package io.whozoss.agentos.sdk.api.case

import io.swagger.v3.oas.annotations.Operation
import io.whozoss.agentos.sdk.api.common.EntityCrudApi
import java.util.UUID

/**
 * HTTP API contract for Case entities.
 *
 * Implemented by `CaseController` in agentos-service. External consumers (e.g. the whoz
 * Copilot module) implement this interface as a Feign client, adding their own
 * `@FeignClient` and routing annotations. AgentOS does not prescribe the client
 * technology or configuration.
 *
 * Authorization annotations (`@PreAuthorize`) and request-validation annotations
 * (`@Valid`) are service-layer concerns and are intentionally absent here.
 */
interface CaseApi : EntityCrudApi<CaseDto> {
    @Operation(
        summary = "List cases by namespace",
        description = "GET /api/cases/by-parentId/{parentId} — list all cases belonging to a namespace.",
    )
    fun listByParent(parentId: UUID): List<CaseDto>

    @Operation(
        summary = "List my cases by namespace",
        description =
            "GET /api/cases/by-parentId/{parentId}/mine — list only the cases in the namespace the " +
                "current user has a direct relation with. Unlike listByParent, admin transitivity is excluded: " +
                "every returned case is one the caller can star.",
    )
    fun listMineByParent(parentId: UUID): List<CaseDto>

    @Operation(
        summary = "List cases by user",
        description = "GET /api/cases/by-user/{userId} — list all cases concerning a specific user.",
    )
    fun listByUser(userId: UUID): List<CaseDto>

    @Operation(
        summary = "List cases by user external ID",
        description = "GET /api/cases/by-user/external/{externalId} — list cases for a user identified by their IdP key.",
    )
    fun listByUserExternalId(externalId: String): List<CaseDto>

    @Operation(
        summary = "List cases by user and namespace (external IDs)",
        description = "POST /api/cases/by-user/in-namespace — list cases for a user scoped to a namespace, both identified by their external IDs.",
    )
    fun listByUserInNamespace(request: ListByUserInNamespaceRequest): List<CaseDto>

    @Operation(
        summary = "Add a message",
        description = "POST /api/cases/{caseId}/messages — add a user message to a running case.",
    )
    fun addMessage(
        caseId: UUID,
        request: AddMessageRequest,
    )

    @Operation(
        summary = "Interrupt a case",
        description = "POST /api/cases/{caseId}/interrupt — interrupt the current agent turn gracefully.",
    )
    fun interruptCase(caseId: UUID)

    @Operation(summary = "Kill a case", description = "POST /api/cases/{caseId}/kill — permanently terminate a case.")
    fun killCase(caseId: UUID)

    @Operation(
        summary = "Reopen a case",
        description =
            "POST /api/cases/{caseId}/reopen — reopen a terminated case by transitioning it back to IDLE. " +
                "Only cases in a terminal status (KILLED or ERROR) can be reopened. " +
                "Returns the updated Case DTO.",
    )
    fun reopenCase(caseId: UUID): CaseDto

    @Operation(
        summary = "Rewind a case to a user message",
        description =
            "POST /api/cases/{caseId}/rewind — soft-delete the user message identified by eventId and every " +
                "event after it, and put the case back to IDLE. The case must be IDLE (or CREATED): it is refused " +
                "with 409 while the case is RUNNING or PENDING, or terminated (KILLED or ERROR). " +
                "404 when the event is unknown, already removed or belongs to another case; 400 when it is not " +
                "a user message. Sub-cases, exchange files and usage records are left as they are. " +
                "Returns the updated Case DTO.",
    )
    fun rewindCase(
        caseId: UUID,
        request: RewindCaseRequest,
    ): CaseDto

    @Operation(
        summary = "Mark case as read",
        description =
            "POST /api/cases/{caseId}/read — record that the current user has read this case. " +
                "Sets readAt on the User\u2194Case relation. Idempotent. " +
                "Returns 200 with the updated Case DTO.",
    )
    fun markCaseRead(caseId: UUID): CaseDto

    @Operation(
        summary = "Count unread cases",
        description =
            "GET /api/cases/unread-count?namespaceId= — number of unread cases in the namespace " +
                "for the current user. A case is unread when no readAt relation exists or the most recent " +
                "event timestamp is after the user's readAt.",
    )
    fun countUnread(namespaceId: UUID): UnreadCountResponse

    @Operation(
        summary = "Star a case",
        description =
            "PUT /api/cases/{id}/star — mark the case as favorite for the current user. " +
                "Requires a direct user↔case relation, otherwise the call is rejected.",
    )
    fun starCase(id: UUID)

    @Operation(
        summary = "Unstar a case",
        description =
            "DELETE /api/cases/{id}/star — remove the case from the current user's favorites. " +
                "Requires a direct user↔case relation, otherwise the call is rejected.",
    )
    fun unstarCase(id: UUID)

    @Operation(
        summary = "Set the reasoning effort of a case",
        description =
            "PUT /api/cases/{id}/reasoning-effort — set the case-level override of the reasoning effort " +
                "of the agents running in the case, or remove it with a null value so each agent uses the " +
                "effort of its model again. Read at the start of each agent run. Replaces the model effort " +
                "of every agent; not sent to Anthropic and Gemini providers, whose agent messages show " +
                "it as not applied. Returns the updated Case DTO.",
    )
    fun setReasoningEffort(
        id: UUID,
        request: CaseReasoningEffortRequest,
    ): CaseDto

    @Operation(
        summary = "Set the AI model of a case",
        description =
            "PUT /api/cases/{id}/model — set the case-level override of the AI model (an alias or an API model " +
                "name) of the agents running in the case, or remove it with a null value so each agent uses its own " +
                "model again. An unknown name is refused with 400. Read at the start of each agent run. Replaces the " +
                "model of every agent of the case; sub-cases do not inherit it. Returns the updated Case DTO.",
    )
    fun setModel(
        id: UUID,
        request: CaseModelRequest,
    ): CaseDto

    @Operation(
        summary = "Set the confirmation delegation of a case",
        description =
            "PUT /api/cases/{id}/confirmation-delegation — set the case-level setting that says whether a case " +
                "administrator may approve or reject the tool confirmations of the user a run acts for. It is read only " +
                "when the namespace setting is PER_CASE. Only ALLOW and DISALLOW are valid, and the listed tools must be " +
                "a subset of the tools the namespace allows (400 otherwise): a case narrows and never widens. A null " +
                "value removes the setting, which reads as DISALLOW. Returns the updated Case DTO.",
    )
    fun setConfirmationDelegation(
        id: UUID,
        request: CaseConfirmationDelegationRequest,
    ): CaseDto
}
