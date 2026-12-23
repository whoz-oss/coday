package io.whozoss.agentos.chatbridge

import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRuntime
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.usage.RunCostService
import io.whozoss.agentos.user.User
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.UUID

/** What became of one message: the case it went to, and what to say about it. */
internal class Delivery(
    val caseId: UUID,
    val outcome: Outcome,
)

/**
 * Sends a message of a bridge user to its case, and waits for the reply of the turn. An event with a conversation key
 * continues the case the key points to, else starts one; the messages of one key are sent one at a time under a striped
 * lock, never held while waiting for the reply. A message sent while the previous turn runs is dropped ([Outcome.Busy]).
 * Details: `agentos/docs/chat-bridge.md`.
 *
 * A cost hold keeps the case RUNNING and writes no event, so [RunCostService] is the only way to tell it from a busy run;
 * the watch asks after each 2 s slice. Log messages carry ids only: never message text, an email, a secret or a raw
 * tenant id.
 */
@Service
@ConditionalOnProperty(prefix = "agentos.chat-bridge", name = ["enabled"], havingValue = "true")
class ChatBridgeTurnService(
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
    private val conversations: ChatBridgeConversationRepository,
    private val runCostService: RunCostService,
    private val permissionService: PermissionService,
    private val properties: ChatBridgeProperties,
) {
    private val stripes = Array(STRIPES) { Mutex() }

    /**
     * Sends [text] as [user] to the case of [key], or to a new case without a key or a usable case, and returns what to
     * say. [eventId] is the id of the bridge event, which makes a replay of the latest event of a conversation a no-op (see
     * [send]). [known] is told the case id as soon as it is known, so that a failure after it can still name the case.
     */
    internal suspend fun deliver(
        user: User,
        namespaceId: UUID,
        text: String,
        sessionContext: Map<String, Any?>?,
        key: String?,
        eventId: String,
        known: (UUID) -> Unit,
    ): Delivery {
        val sent =
            if (key == null) {
                startCase(user, namespaceId, text, sessionContext, key = null, eventId)
            } else {
                stripes[Math.floorMod(key.hashCode(), STRIPES)].withLock {
                    send(user, namespaceId, text, sessionContext, key, eventId, known)
                }
            }
        known(sent.caseId)
        val outcome =
            sent.outcome
                ?: awaitOutcome(sent.caseId).let {
                    if (sent.reopened && it == Outcome.Failed) {
                        logger.warn { "[ChatBridge] event ${loggableId(eventId)}: case ${sent.caseId} failed right after its reopen, cannot continue" }
                        Outcome.CannotContinue
                    } else {
                        it
                    }
                }
        return Delivery(sent.caseId, outcome)
    }

    /** [outcome] is what to say right away; null when the reply of the turn is to be awaited. */
    private class Sent(
        val caseId: UUID,
        val outcome: Outcome? = null,
        val reopened: Boolean = false,
    )

    private fun send(
        user: User,
        namespaceId: UUID,
        text: String,
        sessionContext: Map<String, Any?>?,
        key: String,
        eventId: String,
        known: (UUID) -> Unit,
    ): Sent {
        val node = conversations.findById(key).orElse(null)
        val case =
            node
                ?.let { locate(UUID.fromString(it.caseId)) }
                ?.takeIf { it.namespaceId == namespaceId && canWrite(user, it.id) }
        case?.let { known(it.id) }
        // After the case is found alive: a case rolled back or deleted never matches. Nothing is claimed, added or reopened.
        if (case != null && node?.lastEventId == eventId) {
            logger.debug { "[ChatBridge] event ${loggableId(eventId)}: replay of the latest event of case ${case.id}, outcome only" }
            return Sent(case.id)
        }
        if (case == null && node != null) {
            logger.warn { "[ChatBridge] event ${loggableId(eventId)}: case ${node.caseId} not usable, conversation re-pointed to a new case" }
        }
        val sent =
            when {
                case == null -> startCase(user, namespaceId, text, sessionContext, key, eventId)
                // A rehydrated PENDING runtime refuses a claim and a rehydrated RUNNING one accepts it: decide before claiming.
                case.status in IN_FLIGHT && caseService.findActiveRuntime(case.id) == null -> {
                    logger.warn { "[ChatBridge] event ${loggableId(eventId)}: case ${case.id} is ${case.status} without a runtime, cannot continue" }
                    Sent(case.id, Outcome.CannotContinue)
                }
                case.status.isTerminal() -> reopenAndContinue(case, user, text, sessionContext, eventId)
                else -> continueCase(case, user, text, sessionContext, eventId)
            }
        if (sent.outcome == null) rememberEvent(key, sent.caseId, eventId)
        return sent
    }

    /**
     * Written only after the message was stored, so that a failed start or send never makes its replay a no-op. Best
     * effort: if it fails, or the process dies before it, a replay stores the message once more.
     */
    private fun rememberEvent(
        key: String,
        caseId: UUID,
        eventId: String,
    ) {
        try {
            conversations.save(ChatBridgeConversation(id = key, caseId = caseId.toString(), lastEventId = eventId))
        } catch (e: Exception) {
            logger.warn(e) { "[ChatBridge] event ${loggableId(eventId)}: case $caseId stored the message but the event could not be remembered" }
        }
    }

    /** What [send] needs of a case. */
    private class Located(
        val id: UUID,
        val namespaceId: UUID,
        val status: CaseStatus,
    )

    /**
     * A live runtime already knows the namespace and the status, ahead of the database: the persisted case is read only
     * without one. A runtime showing a terminal status is not trusted either: it is about to be evicted, or its status
     * write failed, and the persisted case then decides.
     */
    private fun locate(caseId: UUID): Located? {
        val live = caseService.findActiveRuntime(caseId)?.takeUnless { it.statusFlow.value.isTerminal() }
        if (live != null) return Located(caseId, live.namespaceId, live.statusFlow.value)
        return caseService.findById(caseId)?.let { Located(it.id, it.namespaceId, it.status) }
    }

    // hasPermission returns false on an exception without caching it but caches a real false: the re-check only helps a transient failure.
    private fun canWrite(
        user: User,
        caseId: UUID,
    ): Boolean = hasWrite(user, caseId) || hasWrite(user, caseId)

    private fun hasWrite(
        user: User,
        caseId: UUID,
    ): Boolean = permissionService.hasPermission(user.id.toString(), EntityType.CASE, caseId.toString(), Action.WRITE)

    private fun reopenAndContinue(
        case: Located,
        user: User,
        text: String,
        sessionContext: Map<String, Any?>?,
        eventId: String,
    ): Sent {
        try {
            caseService.reopenCase(case.id)
        } catch (e: Exception) {
            logger.warn(e) { "[ChatBridge] event ${loggableId(eventId)}: case ${case.id} could not be reopened, cannot continue" }
            return Sent(case.id, Outcome.CannotContinue)
        }
        return continueCase(case, user, text, sessionContext, eventId, reopened = true)
    }

    private fun continueCase(
        case: Located,
        user: User,
        text: String,
        sessionContext: Map<String, Any?>?,
        eventId: String,
        reopened: Boolean = false,
    ): Sent {
        // Asked only when the claim fails: isPaused holds the monitor of a global singleton.
        fun busy(): Sent {
            val outcome = if (runCostService.isPaused(case.id)) Outcome.CostLimit else Outcome.Busy
            logger.debug { "[ChatBridge] event ${loggableId(eventId)}: case ${case.id} has a turn running, message dropped ($outcome)" }
            return Sent(case.id, outcome)
        }
        var runtime: CaseRuntime
        var claimed: CaseStatus?
        var attempts = 0
        do {
            runtime = caseService.getCaseRuntime(case.id)
            claimed = runtime.claimPending() ?: return busy()
            // The runtime may have been evicted between the lookup and the claim: a claim on it protects nothing.
            if (caseService.findActiveRuntime(case.id) === runtime) break
            runtime.claimCancelPending()
            claimed = null
        } while (++attempts < 2)
        if (claimed == null) return busy()

        var published = false
        var handedOff = false
        try {
            val events = caseEventService.findByParent(case.id)
            val pending = classifyPendingInput(events, user.id)
            if (pending is PendingInput.Blocked) {
                logger.debug { "[ChatBridge] event ${loggableId(eventId)}: case ${case.id} waits for input on the web, message not sent" }
                return Sent(case.id, pending.question)
            }
            // PENDING must be published before addMessage, or a gated turn is dropped. Set first: a write that threw may
            // still have reached the database, and the release must then follow it.
            published = true
            runtime.publishStatus(claimed)
            caseService.addMessage(
                caseId = case.id,
                actor = actorOf(user),
                content = listOf(MessageContent.Text(text)),
                answerToEventId = (pending as? PendingInput.AnswerTo)?.question?.id,
                sessionContext = sessionContext,
            )
            handedOff = true
            return Sent(case.id, reopened = reopened)
        } finally {
            if (!handedOff) release(runtime, published, eventId)
        }
    }

    private fun release(
        runtime: CaseRuntime,
        published: Boolean,
        eventId: String,
    ) {
        val released = runtime.claimCancelPending()
        if (published && released != null) {
            runCatching { runtime.publishStatus(released) }
                .onFailure { logger.warn(it) { "[ChatBridge] event ${loggableId(eventId)}: case ${runtime.id} release not published" } }
        }
    }

    private fun actorOf(user: User) = Actor(id = user.id.toString(), displayName = user.displayName(), role = ActorRole.USER)

    /**
     * Creates the case, remembers it for [key], and sends the message. The node comes before the message, so that a failed
     * save fails the turn instead of forking the conversation at its next message. If the node, the grant or the message
     * fails, the case is soft-deleted, so that no empty conversation shows up.
     */
    private fun startCase(
        user: User,
        namespaceId: UUID,
        text: String,
        sessionContext: Map<String, Any?>?,
        key: String?,
        eventId: String,
    ): Sent {
        val case = caseService.create(Case(namespaceId = namespaceId, title = titleOf(text)))
        try {
            key?.let { conversations.save(ChatBridgeConversation(id = it, caseId = case.id.toString())) }
            permissionService.grantPermission(user.id.toString(), EntityType.CASE, case.id.toString(), PermissionRelation.ADMIN)
            caseService.addMessage(
                caseId = case.id,
                actor = actorOf(user),
                content = listOf(MessageContent.Text(text)),
                sessionContext = sessionContext,
            )
        } catch (e: Exception) {
            logger.warn(e) { "[ChatBridge] event ${loggableId(eventId)}: starting case ${case.id} failed, deleting it" }
            runCatching { caseService.delete(case.id) }
                .onFailure { logger.warn(it) { "[ChatBridge] event ${loggableId(eventId)}: could not delete the half-started case ${case.id}" } }
            throw e
        }
        logger.debug { "[ChatBridge] case ${case.id} started for user ${user.id}" }
        return Sent(case.id)
    }

    private fun titleOf(text: String): String = text.trim().replace(SEVERAL_WHITESPACES, " ").take(MAX_TITLE_LENGTH)

    /**
     * Waits for the turn of [caseId] to hand back, then decides what to say ([decideOutcome]). Only IDLE or a
     * terminal status ends the wait: CREATED and PENDING mean the run, launched asynchronously, has not started yet.
     */
    private suspend fun awaitOutcome(caseId: UUID): Outcome {
        val runtime = caseService.findActiveRuntime(caseId)
        val (status, costPaused) =
            when (runtime) {
                // No live runtime: it ended and was evicted, so the persisted status is final.
                null -> (caseService.findById(caseId)?.status ?: CaseStatus.ERROR) to false
                else -> waitForHandBack(caseId, runtime)
            }
        val events = if (status == CaseStatus.IDLE) caseEventService.findByParent(caseId) else emptyList()
        return decideOutcome(status, events, costPaused)
    }

    /** The status the turn ended in (the last seen if the budget ran out), and whether the run is cost-paused. */
    private suspend fun waitForHandBack(
        caseId: UUID,
        runtime: CaseRuntime,
    ): Pair<CaseStatus, Boolean> {
        var remainingMs = Duration.ofSeconds(properties.watchTimeoutSeconds).toMillis()
        var handedBack: CaseStatus? = null
        var costPaused = false
        while (handedBack == null && !costPaused && remainingMs > 0) {
            val slice = minOf(remainingMs, WATCH_SLICE_MS)
            handedBack = withTimeoutOrNull(slice) { runtime.statusFlow.first { it == CaseStatus.IDLE || it.isTerminal() } }
            remainingMs -= slice
            if (handedBack == null) costPaused = runCostService.isPaused(caseId)
        }
        return (handedBack ?: runtime.statusFlow.value) to costPaused
    }

    companion object : KLogging() {
        private const val MAX_TITLE_LENGTH = 80

        private const val STRIPES = 4096

        private val IN_FLIGHT = setOf(CaseStatus.RUNNING, CaseStatus.PENDING)

        /** The watch checks the cost pause this often. */
        private const val WATCH_SLICE_MS = 2_000L

        private val SEVERAL_WHITESPACES = Regex("\\s+")
    }
}
