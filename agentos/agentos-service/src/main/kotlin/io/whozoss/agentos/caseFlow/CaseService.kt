package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.entity.EntityService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.caseEvent.MessageContent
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

    /** See [CaseRepository.findLatestByExternalThreadId]. */
    fun findLatestByExternalThreadId(
        namespaceId: UUID,
        creatorId: UUID,
        externalThreadId: String,
    ): Case?

    /** See [CaseRepository.findLatestByExternalReplyThreadId]. */
    fun findLatestByExternalReplyThreadId(
        namespaceId: UUID,
        creatorId: UUID,
        externalReplyThreadId: String,
    ): Case?

    /** See [CaseRepository.findReplyCandidates]. */
    fun findReplyCandidates(
        namespaceId: UUID,
        creatorId: UUID,
        keyPrefix: String,
        limit: Int,
    ): List<Case>

    /** See [CaseRepository.setExternalReplyThreadId]. */
    fun setExternalReplyThreadId(
        caseId: UUID,
        externalReplyThreadId: String,
    )

    // ========================================
    // Message handling
    // ========================================

    /**
     * Store a user message on the case and launch the execution loop in the background.
     * Returns immediately — the caller is never blocked by agent execution.
     *
     * [sessionContext] is an optional opaque map of application-level context at the time
     * the user sent the message (e.g. current page, entity type/id, edit mode). When present,
     * it is embedded directly on [io.whozoss.agentos.sdk.caseEvent.MessageEvent.sessionContext]
     * and persisted with the message. Only the last user message's context is injected into
     * the LLM prompt; earlier turns' context is ignored during message conversion.
     */
    fun addMessage(
        caseId: UUID,
        actor: Actor,
        content: List<io.whozoss.agentos.sdk.caseEvent.MessageContent>,
        answerToEventId: UUID? = null,
        sessionContext: Map<String, Any?>? = null,
    )

    /**
     * Sends a message from the chat bridge, which cannot show buttons or confirmations, to an EXISTING case, as [actor]. Unlike
     * [addMessage] it admits the turn atomically, refuses to pile onto a busy case and answers an unanswered free-text question. The
     * caller serialises calls per conversation. [eventId] is the id of the first stored message or answer (the anchor, and the
     * duplicate guard); see [ChatBridgeSendResult] for the outcomes. Stop and Kill landing between the claim and the launch
     * behave as for [addMessage] (documented in `agentos/docs/chat-bridge.md`); a cost pause is not decided here.
     */
    fun sendChatBridgeMessage(
        caseId: UUID,
        actor: Actor,
        content: List<MessageContent>,
        eventId: UUID,
        sessionContext: Map<String, Any?>? = null,
    ): ChatBridgeSendResult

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
     * Start a turn that a [CaseLaunchGate] held back, if there is one to start.
     *
     * Resumes a `PENDING` case whose turn was deferred by this process and nothing else: a case
     * that was killed, errored or has already consumed its message is left alone, and nothing is
     * replayed after a restart.
     */
    fun resumeIfPending(caseId: UUID) = Unit
}

/** What [CaseService.sendChatBridgeMessage] did with a message; everything but [Accepted] and [Duplicate] added nothing. */
sealed interface ChatBridgeSendResult {
    /** Stored and launched; [anchorEventId] is the stored message (or answer): what the reply is read after. */
    data class Accepted(
        val anchorEventId: UUID,
    ) : ChatBridgeSendResult

    /** The event already exists, in [caseId]: it was sent before. Nothing was added or claimed. */
    data class Duplicate(
        val caseId: UUID,
        val eventId: UUID,
    ) : ChatBridgeSendResult

    /** A turn is running, or about to. Nothing was added. */
    data object Busy : ChatBridgeSendResult

    /** The case claims to be running but nothing runs it (e.g. after a restart). Nothing was added. */
    data object Stuck : ChatBridgeSendResult

    /**
     * The case waits for something only the web can settle. [text] is what it waits for, when known, and [agentName] the author
     * of that text. Nothing was added.
     */
    data class Blocked(
        val reason: TurnGuard.Reason,
        val text: String?,
        val agentName: String? = null,
    ) : ChatBridgeSendResult

    /** The case cannot take a message ([reason] is for logs only). Nothing was added. */
    data class Refused(
        val reason: String,
    ) : ChatBridgeSendResult
}
