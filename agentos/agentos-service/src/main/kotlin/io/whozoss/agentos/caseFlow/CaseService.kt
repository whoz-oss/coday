package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.entity.EntityService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.api.case.CaseMessageMode
import java.util.UUID

/**
 * Service for managing cases and their runtime lifecycle.
 *
 * Extends [EntityService] for persistence operations on [Case] (the data model).
 * Adds runtime management for active [CaseRuntime] instances.
 *
 * Responsibilities:
 * - Persist case metadata via [EntityService] methods
 * - Build and manage active [CaseRuntime] instances
 * - Expose event streams from runtimes for consumption by controllers
 * - Coordinate case execution (stop, kill)
 *
 * This service acts as the bridge between the HTTP layer and the [CaseRuntime],
 * owning all business logic (persistence, status transitions, event storage).
 *
 * Parent type is UUID representing the namespaceId.
 */
interface CaseService : EntityService<Case, UUID> {

    /**
     * Override to give CGLIB a concrete virtual method to proxy.
     *
     * Kotlin interface default methods compile to static synthetic methods
     * (e.g. `EntityService.findById$default`) that CGLIB cannot intercept.
     * Without this override, calling `findById` through a Spring-proxied
     * `CaseService` falls through to the static default, which erases the
     * generic `T` to `Entity` and causes a `ClassCastException` at the call site.
     *
     * The concrete implementation is in [CaseServiceImpl] and delegates directly
     * to the repository, bypassing the interface default entirely.
     */
    override fun findById(id: UUID, withRemoved: Boolean): Case?

    /**
     * Creates [entity], letting the caller decline the worktree its namespace gives a new top-level case.
     *
     * [worktree] null leaves it to the namespace's settings, as [create] does. False creates an ordinary
     * case. True requires the worktree: the creation is refused when the namespace does not create one for
     * every case or this instance cannot.
     *
     * @throws io.whozoss.agentos.exception.BadRequestException if [worktree] is set for a sub-case, which
     *   shares its root case's worktree
     * @throws io.whozoss.agentos.exception.ConflictException if [worktree] is true and no worktree can be created
     */
    fun create(entity: Case, worktree: Boolean?): Case

    /**
     * Applies a user edit to case [id]. [change] returns the edited case; status and namespace are kept
     * as they are, since the runtime drives the status and the namespace carries the permissions.
     *
     * When a concurrent write wins, such as a status change or a generated title, the case is read again
     * and [change] applied to that copy, so [change] must be side-effect-free.
     *
     * @throws io.whozoss.agentos.exception.ResourceNotFoundException if the case does not exist
     * @throws io.whozoss.agentos.exception.ConflictException if concurrent writes keep winning
     */
    fun edit(id: UUID, change: (Case) -> Case): Case

    // ========================================
    // Permission-filtered listing
    // ========================================

    /**
     * List cases in [namespaceId] that [userId] is permitted to see.
     *
     * Delegates to [CaseRepository.findAccessibleByUserInNamespace]. Callers that
     * already know the user holds namespace ADMIN (or super-admin) should prefer
     * [findByParent] to skip the permission filter — the controller does this in
     * [io.whozoss.agentos.caseFlow.CaseController.listByParent].
     */
    fun findAccessibleByUserInNamespace(userId: UUID, namespaceId: UUID): List<Case>

    /**
     * List all cases concerning [userId] across every namespace.
     *
     * Delegates to [CaseRepository.findConcerningUser]. A case concerns a user
     * when they have a direct ADMIN or MEMBER relation on it. Namespace-level
     * ADMIN is intentionally excluded.
     */
    fun findConcerningUser(userId: UUID): List<Case>

    /**
     * List all cases concerning [userId] scoped to a single [namespaceId].
     *
     * Same permission rule as [findConcerningUser] but restricted to one namespace.
     */
    fun findConcerningUserInNamespace(userId: UUID, namespaceId: UUID): List<Case>

    /**
     * List every non-removed case of the project [projectId], sub-cases included. No permission logic here: the caller
     * checks that the user reads the project.
     */
    fun findByProject(projectId: UUID): List<Case>

    /**
     * The most recent modification of a case of each of [projectIds]; a project with no case is absent. No permission
     * logic here: the caller passes only the projects the user may read.
     */
    fun lastModifiedByProject(projectIds: Collection<UUID>): Map<UUID, java.time.Instant>

    // ========================================
    // Runtime Instance Management
    // ========================================

    /**
     * Retrieve an active [CaseRuntime] instance by ID.
     * Rehydrates from persistence if no live instance exists.
     * Use this only when you intend to interact with the case (send a message, stop it).
     *
     * @param caseId The unique identifier of the case
     * @return The active [CaseRuntime] instance
     * @throws ResourceNotFoundException if no persisted [Case] exists for [caseId]
     */
    fun getCaseRuntime(caseId: UUID): CaseRuntime

    /**
     * Return the live [CaseRuntime] for [caseId] if one exists in memory, or null.
     * Never rehydrates from persistence — safe to call for observation purposes
     * (e.g. SSE streaming) without creating unintended side effects.
     */
    fun findActiveRuntime(caseId: UUID): CaseRuntime?

    /** The live view of [caseId] if its runtime is in memory, or null. Never rehydrates: safe for pure observation. */
    fun findLiveView(caseId: UUID): CaseLiveView?

    /**
     * The live view of [caseId], rehydrating its runtime from persistence if needed.
     *
     * @throws ResourceNotFoundException if no persisted [Case] exists for [caseId]
     */
    fun getOrLoadLiveView(caseId: UUID): CaseLiveView

    /** The live views of every case whose runtime is in memory. */
    fun getAllLiveViews(): List<CaseLiveView>

    /** Whether any of [caseIds] has a run in progress or admitted and about to start. */
    fun hasRunningExecutions(caseIds: Collection<UUID>): Boolean = caseIds.any { findActiveRuntime(it)?.isRunning() == true }

    /**
     * Retrieve all active [CaseRuntime] instances for a given namespace.
     */
    fun getActiveCasesByNamespace(namespaceId: UUID): List<CaseRuntime>

    /**
     * Retrieve all active [CaseRuntime] instances.
     */
    fun getAllActiveCases(): List<CaseRuntime>

    // ========================================
    // Message handling
    // ========================================

    /**
     * Store a user message on the case. HUMAN mode is passive; AGENT requires an exact
     * authorized target. Without mode the legacy execution loop is launched in the background.
     * Returns immediately — the caller is never blocked by agent execution.
     *
     * [sessionContext] is an optional opaque map of application-level context at the time
     * the user sent the message (e.g. current page, entity type/id, edit mode). When present,
     * it is embedded directly on [io.whozoss.agentos.sdk.caseEvent.MessageEvent.sessionContext]
     * and persisted with the message. Only the last user message's context is injected into
     * the LLM prompt; earlier turns' context is ignored during message conversion.
     *
     * [rerunOf] re-runs a previous user message of the case: [content] takes its place and the conversation
     * restarts from just before it (see [io.whozoss.agentos.sdk.caseEvent.MessageEvent.rerunOf]). The non-text
     * parts of the replaced message are kept, only its text is replaced. Refused when:
     * - it comes with [answerToEventId] (`BadRequestException`) or the text is blank while the replaced message
     *   carries no comments on passages (`BadRequestException`)
     * - the target is not a user message of this case (`BadRequestException`)
     * - a run is in flight, or the target is no longer part of the conversation (`ConflictException`)
     * - [actor] is not the author of the target (`AccessDeniedException`)
     *
     * [origin] says why the turn this message starts runs (see [io.whozoss.agentos.sdk.run.RunOrigin]): a scheduled
     * prompt passes `SCHEDULED`, everything else keeps the default. It is carried by the run principal of the turn.
     */
    fun addMessage(
        caseId: UUID,
        actor: Actor,
        content: List<io.whozoss.agentos.sdk.caseEvent.MessageContent>,
        answerToEventId: UUID? = null,
        sessionContext: Map<String, Any?>? = null,
        rerunOf: UUID? = null,
        mode: CaseMessageMode? = null,
        agentName: String? = null,
        origin: io.whozoss.agentos.sdk.run.RunOrigin = io.whozoss.agentos.sdk.run.RunOrigin.INTERACTIVE,
    )

    // ========================================
    // Execution Control
    // ========================================

    /**
     * Interrupt the current agent turn and return the case to
     * [io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE].
     *
     * The runtime stays alive and the SSE connection stays open, so the user can
     * immediately send a corrective message. Use this when the agent is going in the
     * wrong direction and you want to redirect it without ending the conversation.
     *
     * Note: if the agent is mid-LLM-stream the interrupt takes effect after the
     * current stream completes. The next iteration of the run loop is what is
     * prevented.
     *
     * @param caseId The unique identifier of the case to interrupt
     * @throws ResourceNotFoundException if no active runtime exists for [caseId]
     */
    fun interruptCase(caseId: UUID)

    /**
     * Permanently terminate a case and clean up its runtime.
     * Sets the case status to [io.whozoss.agentos.sdk.caseFlow.CaseStatus.KILLED],
     * evicts the runtime from memory, and allows the SSE connection to close.
     *
     * Note: between agent turns the case is in [io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE]
     * with its runtime still alive — that is the normal resting state, not a stopped one.
     * Only call this when the conversation should be permanently ended.
     *
     * @param caseId The unique identifier of the case to kill
     */
    fun killCase(caseId: UUID)

    /**
     * Reopen a terminal case by transitioning it back to [io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE].
     *
     * The case must currently be in a terminal status ([io.whozoss.agentos.sdk.caseFlow.CaseStatus.KILLED]
     * or [io.whozoss.agentos.sdk.caseFlow.CaseStatus.ERROR]). Soft-deleted cases are excluded.
     *
     * The [io.whozoss.agentos.caseFlow.CaseLaunchGate] is consulted via
     * [CaseLaunchGate.requireReopenable] — a case whose underlying resource (e.g. Git worktree)
     * has been removed cannot be reopened.
     *
     * No runtime is created by this call. The frontend is expected to reconnect via SSE,
     * which will rehydrate the runtime on demand.
     *
     * @param caseId The unique identifier of the case to reopen
     * @return The updated case with status [io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE]
     * @throws [io.whozoss.agentos.exception.ResourceNotFoundException] if the case does not exist or is soft-deleted
     * @throws [io.whozoss.agentos.exception.ConflictException] if the case is not in a terminal status
     */
    fun reopenCase(caseId: UUID): Case

    /**
     * Rewind an idle case to the user message [eventId]: that message and every event after it are
     * soft-deleted, in persistence and in the live runtime's history if there is one, and the case
     * goes back to [io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE] with a fresh persisted status event.
     * Nothing is sent to an agent. Sub-cases, exchange files and usage records are left as they are.
     *
     * @return The updated case
     * @throws [io.whozoss.agentos.exception.ResourceNotFoundException] if the case does not exist, or the event
     *   is unknown, already removed or belongs to another case
     * @throws [io.whozoss.agentos.exception.ConflictException] if the case is RUNNING, PENDING or terminated
     * @throws [io.whozoss.agentos.exception.BadRequestException] if the event is not a user message
     */
    fun rewindCase(
        caseId: UUID,
        eventId: UUID,
    ): Case

    /**
     * Hard-delete the message [eventId] of [caseId] from an idle case, in persistence (the event node is physically
     * removed) and in the live runtime's history if there is one, and tell the connected clients with a transient
     * [io.whozoss.agentos.sdk.caseEvent.MessageDeletedEvent]. Nothing is sent to an agent, the status does not change.
     *
     * Only the one message goes, except when it is a re-run: the events it had cut out of the conversation are
     * deleted with it, since they would otherwise come back into it. Only a message of the effective conversation
     * can be targeted. A user message can only be deleted by its author [actorId]; an agent message by anyone who may
     * write the case (checked by the caller).
     *
     * @return The ids of every event removed, the message first
     * @throws [io.whozoss.agentos.exception.ResourceNotFoundException] if the case does not exist, or the event is
     *   unknown, belongs to another case or is no longer part of the conversation
     * @throws [io.whozoss.agentos.exception.BadRequestException] if the event is not a message
     * @throws org.springframework.security.access.AccessDeniedException if it is a user message of someone else
     * @throws [io.whozoss.agentos.exception.ConflictException] if the case is RUNNING, PENDING or terminated
     */
    fun deleteMessage(
        caseId: UUID,
        eventId: UUID,
        actorId: String,
    ): List<UUID>

    /**
     * Set the case-level reasoning effort ([Case.reasoningEffort]), or remove it with null.
     *
     * Goes through [edit], so only that field changes: the status stays as the runtime left it, and
     * the change is applied again to a fresh read when a concurrent write wins (a run ending, a
     * generated title).
     *
     * @throws [io.whozoss.agentos.exception.ResourceNotFoundException] if the case does not exist or is soft-deleted
     * @throws [io.whozoss.agentos.exception.ConflictException] if concurrent writes keep winning
     */
    fun setReasoningEffort(
        caseId: UUID,
        reasoningEffort: ReasoningEffort?,
    ): Case

    /**
     * Set the case-level AI model ([Case.modelName]), or remove it with null.
     *
     * [modelName] is an alias or an API model name, resolved among the models of the case's namespace and the
     * platform. A blank name is read as null. Goes through [edit], so only that field changes.
     *
     * @throws [io.whozoss.agentos.exception.BadRequestException] if no model answers to [modelName]
     * @throws [io.whozoss.agentos.exception.ResourceNotFoundException] if the case does not exist or is soft-deleted
     * @throws [io.whozoss.agentos.exception.ConflictException] if concurrent writes keep winning
     */
    fun setModel(
        caseId: UUID,
        modelName: String?,
    ): Case

    /**
     * Set the case-level confirmation delegation ([Case.confirmationDelegation]), or remove it with null.
     *
     * It is read only when the namespace setting is `PER_CASE`. A case only uses `ALLOW` or `DISALLOW`, and its tools
     * must be a subset of the tools the namespace allows: a case narrows and never widens. Goes through [edit].
     *
     * @throws [io.whozoss.agentos.exception.BadRequestException] if the setting is not valid for the case
     * @throws [io.whozoss.agentos.exception.ResourceNotFoundException] if the case does not exist or is soft-deleted
     * @throws [io.whozoss.agentos.exception.ConflictException] if concurrent writes keep winning
     */
    fun setConfirmationDelegation(
        caseId: UUID,
        delegation: io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegation?,
    ): Case

    /**
     * Replace the agents invited into the case as silent observers ([Case.invitedAgentNames]) with [agentNames].
     *
     * The names are stored as given: checking that they are agents the caller may use is the caller's job (see
     * [CaseAgentRoomController]). Goes through [edit], so only that field changes.
     *
     * @throws [io.whozoss.agentos.exception.ResourceNotFoundException] if the case does not exist or is soft-deleted
     * @throws [io.whozoss.agentos.exception.ConflictException] if concurrent writes keep winning
     */
    fun setInvitedAgents(
        caseId: UUID,
        agentNames: List<String>,
    ): Case

    /**
     * Give the floor to [agentName], which raised its hand in the case for [reason]: a normal agent turn starts, run
     * by [actor] and charged to their budget, exactly as if [actor] had addressed the agent by name.
     *
     * The turn opens with a message of [actor] that names the agent and the point it raised (plus [guidance] when it
     * is not blank), whose `sessionContext` carries a `handRaise` entry (`agentName`, `reason`, `invitedBy`, and the
     * `instructions` given to the agent), so that clients can show the floor was given. The hand of the agent, if
     * still up, is lowered once the turn is admitted, as answered rather than dismissed.
     *
     * @throws [io.whozoss.agentos.exception.ResourceNotFoundException] if the case does not exist
     * @throws [io.whozoss.agentos.exception.ConflictException] if the case is terminated
     * @throws [io.whozoss.agentos.exception.BadRequestException] if [agentName] is not an agent [actor] can use here
     * @throws org.springframework.web.server.ResponseStatusException (409) if a turn is already active
     */
    fun yieldFloorToAgent(
        caseId: UUID,
        actor: Actor,
        agentName: String,
        reason: String,
        guidance: String? = null,
    )

    /**
     * Start a turn that a [CaseLaunchGate] held back, if there is one to start.
     *
     * Resumes a `PENDING` case whose turn was deferred by this process and nothing else: a case
     * that was killed, errored or has already consumed its message is left alone, and nothing is
     * replayed after a restart.
     */
    fun resumeIfPending(caseId: UUID) = Unit
}
