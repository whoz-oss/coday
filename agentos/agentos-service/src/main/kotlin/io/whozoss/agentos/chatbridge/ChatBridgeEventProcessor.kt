package io.whozoss.agentos.chatbridge

import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRuntime
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.caseFlow.ChannelSendResult
import io.whozoss.agentos.caseFlow.TurnGuard
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextResult
import io.micrometer.core.instrument.MeterRegistry
import io.whozoss.agentos.usage.RunCostService
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.cache.Cache
import org.springframework.cache.CacheManager
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Turns a chat bridge event into a message of the Astra conversation of that user, in the namespace whose external id is the
 * signed `tenant.id`, and posts the outcome back. The conversation is one case per (user, namespace, channel[, thread]),
 * found by [ChatBridgeThreadKey] and created on the first message; nobody is ever created. Every refusal or failure ends in a
 * posted message.
 *
 * Refusals come in this order, all before any case is looked up: tenant id, user, namespace, READ, usable default agent,
 * context, thread id. An unknown tenant and a missing READ share one text on purpose (no namespace enumeration); the agent
 * check comes last of the access checks, so its own text reveals nothing.
 *
 * Finding or creating the case and sending the message are serialised per conversation by a striped lock held until the turn
 * is claimed, never while the reply is awaited: two messages with no case yet create one case. A replay of an event is told
 * by its deterministic message id, which survives a restart; its reply is read from the log, not produced again.
 *
 * A cost hold keeps the case RUNNING and writes no event, so [RunCostService] is the only way to tell it from a busy run;
 * the watch asks after each 2 s slice. Known limits: `agentos/docs/chat-bridge.md`. Log messages carry ids only: never
 * message text, an email, a secret, a thread id or a raw tenant id. A failed event is logged at ERROR with its stack trace.
 */
@Service
@ConditionalOnProperty(prefix = "agentos.chat-bridge", name = ["enabled"], havingValue = "true")
class ChatBridgeEventProcessor(
    private val userService: UserService,
    private val permissionService: PermissionService,
    private val namespaceService: NamespaceService,
    private val agentService: AgentService,
    private val agentConfigProperties: AgentConfigProperties,
    private val userSessionContextResolver: UserSessionContextResolver,
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
    private val runCostService: RunCostService,
    private val answerClient: ChatBridgeAnswerClient,
    private val properties: ChatBridgeProperties,
    cacheManager: CacheManager,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Only used with [ChatBridgeProperties.slackConversationPerMessage]. */
    private val messageClient: ChatBridgeMessageClient = NO_MESSAGE_CLIENT,
    /** Absent in a spec without a registry: nothing is counted then. */
    private val meterRegistry: MeterRegistry? = null,
    /** Pause between two polls of the status of a proactive message; a spec shortens it. */
    private val statusPollIntervalMs: Long = STATUS_POLL_INTERVAL_MS,
    /** How long the lazy search of a reply key may ask the bridge in all; a spec shortens it. */
    private val lazyBudgetMs: Long = LAZY_BUDGET_MS,
) {
    private val texts = ChatBridgeTexts(properties.productName, properties.assistantName)

    private val conversationLocks = Array(LOCK_STRIPES) { ReentrantLock() }

    /**
     * Event ids already accepted, in the cache [ChatBridgeCacheConfiguration.DEDUP_CACHE] of the cache manager: bounded and
     * expiring there, and emptied with `clear()`. `internal` for the tests.
     */
    internal val seen: Cache =
        requireNotNull(cacheManager.getCache(ChatBridgeCacheConfiguration.DEDUP_CACHE)) {
            "cache ${ChatBridgeCacheConfiguration.DEDUP_CACHE} is not defined by the cache manager"
        }

    /** Fails the startup, naming what is missing, when the bridge is enabled without its configuration. */
    @PostConstruct
    fun validateConfiguration() {
        properties.requireConfigured()
        logger.info { "[ChatBridge] bridge enabled: $properties" }
    }

    @PreDestroy
    fun stop() {
        scope.cancel()
    }

    /**
     * Claims [event] and starts its processing in the background.
     *
     * @return false when the id was already accepted: a repeat is not processed again
     */
    fun accept(event: ChatBridgeEvent): Boolean {
        val eventId = event.eventId?.takeIf { it.isNotBlank() } ?: return false
        val isNew = seen.putIfAbsent(eventId, true) == null
        if (isNew) {
            scope.launch { process(event) }
        } else {
            logger.debug { "[ChatBridge] event ${loggableId(eventId)} already accepted, skipped" }
        }
        return isNew
    }

    /** Does the work of one accepted event and posts exactly one answer. `internal` so that tests skip the launch. */
    internal suspend fun process(event: ChatBridgeEvent) {
        val eventId = event.eventId.orEmpty()
        val id = loggableId(eventId)
        var startedCaseId: UUID? = null
        var startedLink: String? = null
        try {
            // Before any lookup: it keeps a personal namespace ("user:<id>") out of reach and spares the database.
            val tenantId = event.tenant?.id?.takeIf { TENANT_ID.matches(it) }
            if (tenantId == null) {
                logger.warn { "[ChatBridge] event $id refused: tenant" }
                return post(eventId, null, texts.bridgeMisconfigured)
            }
            val user = findUsers(event).singleOrNull()
            if (user == null) {
                logger.debug { "[ChatBridge] event $id refused: user" }
                return post(eventId, null, texts.accountNotFound)
            }
            val namespace = namespaceService.findByExternalId(tenantId)
            if (namespace == null) {
                logger.warn { "[ChatBridge] event $id refused: unknown namespace" }
                return post(eventId, null, texts.accessDenied)
            }
            if (!readsNamespace(user, namespace)) {
                logger.debug { "[ChatBridge] event $id refused: no read access" }
                return post(eventId, null, texts.accessDenied)
            }
            if (!hasUsableDefaultAgent(namespace, user)) {
                logger.warn { "[ChatBridge] event $id refused: no usable agent" }
                return post(eventId, null, texts.noAgent)
            }
            val context = resolveContext(user, namespace.id) ?: return post(eventId, null, texts.error)
            val base =
                ChatBridgeThreadKey.of(event.conversation?.channel, event.conversation?.threadId) as? ChatBridgeThreadKey.Key
            if (base == null) {
                logger.warn { "[ChatBridge] event $id refused: thread id" }
                return post(eventId, null, texts.error)
            }
            val perMessage = perMessageKeyOf(event, base, id)
            val key = perMessage ?: base
            val mode =
                when {
                    perMessage != null -> Mode.PER_MESSAGE
                    isSlackWithFlag(base) && base.hasThread -> Mode.THREAD_REPLY
                    else -> Mode.CHANNEL
                }
            val sent =
                sendInConversation(
                    SendRequest(user, namespace, tenantId, key, eventId, event.input?.text.orEmpty(), context.sessionContext, mode),
                    onCase = { case ->
                        startedCaseId = case.id
                        startedLink = linkTo(namespace, case.id)
                    },
                    // A discarded case is deleted: the answer must neither point to it nor link it.
                    onDiscarded = {
                        startedCaseId = null
                        startedLink = null
                    },
                )
            if (sent is Sent.Turn) {
                startedCaseId = sent.caseId
                startedLink = linkTo(namespace, sent.caseId)
            }
            val outcome =
                when (sent) {
                    is Sent.Said -> sent.outcome
                    is Sent.Turn -> awaitOutcome(sent)
                }
            val markdown = texts.render(outcome, startedLink)
            when {
                perMessage != null && startedCaseId != null ->
                    deliverProactively(event, eventId, tenantId, startedCaseId!!, markdown)
                else -> post(eventId, startedCaseId, markdown)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(e) { "[ChatBridge] event $id failed (${e::class.java.simpleName}), case=$startedCaseId" }
            post(eventId, startedCaseId, texts.withLink(texts.error, startedLink))
        }
    }

    /** What [sendInConversation] decided: a turn to wait for, or an outcome that needs no waiting. */
    private sealed interface Sent {
        /** [anchor] is the stored message (or answer) of the turn; [replay] when it already existed; [reopened] after a terminal status. */
        data class Turn(
            val caseId: UUID,
            val anchor: UUID,
            val replay: Boolean = false,
            val reopened: Boolean = false,
        ) : Sent

        data class Said(
            val outcome: Outcome,
        ) : Sent
    }

    /** How the conversation of an event is found: by its key alone, or, for Slack with the flag on, as the case of one message. */
    private enum class Mode {
        /** Phase 1: the case of the key. */
        CHANNEL,

        /** A top-level Slack message that is its own conversation (`chat-bridge:SLACK:<ts>`). */
        PER_MESSAGE,

        /** A Slack thread reply: its thread is the message of the user, or the message of the bot. */
        THREAD_REPLY,
    }

    private class SendRequest(
        val user: User,
        val namespace: Namespace,
        val tenantId: String,
        val key: ChatBridgeThreadKey.Key,
        val eventId: String,
        val text: String,
        val sessionContext: Map<String, Any?>?,
        val mode: Mode = Mode.CHANNEL,
    )

    /**
     * Finds or creates the case of the conversation and sends the message, under the stripe lock of the conversation. Not a
     * suspend function on purpose: the lock must never be held across a suspension, and it ends before the reply is awaited.
     * [onCase] is told the case as soon as it is known, so that a later failure can still link it, and [onDiscarded] when a case
     * created for this message was deleted again, so that nothing points to it.
     */
    private fun sendInConversation(
        request: SendRequest,
        onCase: (Case) -> Unit,
        onDiscarded: () -> Unit,
    ): Sent =
        lockOf(request).withLock {
            val messageId = ChatBridgeThreadKey.messageEventId(request.tenantId, request.eventId)
            // Global and first: a replay must not create, claim or add anything, whichever case its message lives in.
            val replayed = caseEventService.findById(messageId)
            when {
                replayed != null -> Sent.Turn(replayed.caseId, replayed.id, replay = true)
                else -> findOrCreateAndSend(request, messageId, onCase, onDiscarded)
            }
        }

    private fun lockOf(request: SendRequest): ReentrantLock =
        conversationLocks[Math.floorMod("${request.user.id}|${request.namespace.id}|${request.key.value}".hashCode(), LOCK_STRIPES)]

    private fun findOrCreateAndSend(
        request: SendRequest,
        messageId: UUID,
        onCase: (Case) -> Unit,
        onDiscarded: () -> Unit,
    ): Sent {
        val found = findCase(request)
        val case = found ?: createCase(request).also { if (request.mode == Mode.THREAD_REPLY) count(RESOLUTION, "kind", "new") }
        onCase(case)
        val reopened = found != null && case.status.isTerminal()
        val said =
            when {
                reopened && !reopen(case) -> Sent.Said(Outcome.ConversationEnded)
                // A new case cannot be paused: only a found one is asked, before anything is added to it.
                found != null && runCostService.isPaused(case.id) -> Sent.Said(Outcome.CostLimit)
                else -> null
            }
        return said ?: send(request, case, messageId, reopened, discardable = found == null, onDiscarded)
    }

    /**
     * Sends the message. [discardable]: the case was created for this message, so it is deleted again, with [onDiscarded], if
     * the message did not get in AND the case still holds nothing: never one that received a message, or whose turn was
     * launched, whoever sent it (a web message can land in a new case between its grant and the send).
     */
    /**
     * The case an event continues. By its key, always first. For a Slack thread reply, by exact ids only, in this order: the case
     * whose own message is the thread, the case whose bot message is the thread, then the cases whose bot message is not known yet,
     * asked about one by one. Nothing is inferred: no time window, no order, no guess.
     */
    private fun findCase(request: SendRequest): Case? {
        val byKey = caseService.findLatestByExternalThreadId(request.namespace.id, request.user.id, request.key.value)
        return when {
            byKey != null -> byKey.also { if (request.mode == Mode.THREAD_REPLY) count(RESOLUTION, "kind", "exact") }
            request.mode != Mode.THREAD_REPLY -> null
            else -> findByReplyKey(request)
        }
    }

    private fun findByReplyKey(request: SendRequest): Case? {
        val byReply = caseService.findLatestByExternalReplyThreadId(request.namespace.id, request.user.id, request.key.value)
        return when {
            byReply != null -> byReply.also { count(RESOLUTION, "kind", "reply") }
            else -> findByAskingBridge(request)?.also { count(RESOLUTION, "kind", "lazy") }
        }
    }

    /**
     * The bot message of a case is learned by asking the bridge, which answers with the thread id of the message it posted. At most
     * [LAZY_CANDIDATES] cases are asked: their order only bounds the number of questions, the case is the one the bridge says has
     * EXACTLY this thread id. Whatever else comes back (unknown, failed, another thread id, an error) skips that case.
     */
    private fun findByAskingBridge(request: SendRequest): Case? {
        val threadId = request.key.value.removePrefix(ChatBridgeThreadKey.SLACK_MESSAGE_KEY_PREFIX)
        val candidates =
            runCatching {
                caseService.findReplyCandidates(
                    request.namespace.id,
                    request.user.id,
                    ChatBridgeThreadKey.SLACK_MESSAGE_KEY_PREFIX,
                    ChatBridgeThreadKey.SLACK_MESSAGE_KEY_PATTERN,
                    LAZY_CANDIDATES,
                )
            }.getOrDefault(emptyList())
        // The stripe lock of the key is held here: a degraded bridge must not hold it for long. When the budget is spent, the
        // candidates not asked yet are skipped, that is not matched, and the reply starts a new case: fail open, never block.
        val deadline = System.nanoTime() + lazyBudgetMs * 1_000_000
        var exhausted = false
        val match =
            candidates.firstOrNull { candidate ->
                when {
                    exhausted -> false
                    System.nanoTime() >= deadline -> {
                        exhausted = true
                        false
                    }
                    else -> bridgeSaysThreadOf(candidate) == threadId
                }
            }
        match?.let { found ->
            runCatching { caseService.setExternalReplyThreadId(found.id, request.key.value) }
                .onFailure { logger.warn { "[ChatBridge] could not store the reply key of case ${found.id} (${it::class.java.simpleName})" } }
        }
        val result = if (match != null) "matched" else if (exhausted) "budget_exhausted" else "none"
        count(LAZY, "result", result)
        if (exhausted) logger.warn { "[ChatBridge] the lazy search of a reply key used its time budget: a new conversation is started" }
        return match
    }

    /** The thread id the bridge reports for the proactive message of [case], or null: unknown, not sent, failed, or any error. */
    private fun bridgeSaysThreadOf(case: Case): String? =
        try {
            val result = messageClient.status(proactiveMessageId(case.id))
            (result as? ProactiveResult.Accepted)?.status?.takeIf { it.status == STATUS_SENT }?.threadId
        } catch (e: Exception) {
            logger.warn { "[ChatBridge] the status of the message of case ${case.id} could not be read (${e::class.java.simpleName})" }
            null
        }

    private fun send(
        request: SendRequest,
        case: Case,
        messageId: UUID,
        reopened: Boolean,
        discardable: Boolean,
        onDiscarded: () -> Unit,
    ): Sent {
        val actor = Actor(id = request.user.id.toString(), displayName = request.user.displayName(), role = ActorRole.USER)
        val result =
            try {
                caseService.sendChannelMessage(case.id, actor, listOf(MessageContent.Text(request.text)), messageId, request.sessionContext)
            } catch (e: Exception) {
                if (discardable && discardIfEmpty(case)) onDiscarded()
                throw e
            }
        if (discardable && result !is ChannelSendResult.Accepted && discardIfEmpty(case)) onDiscarded()
        logger.debug { "[ChatBridge] message for case ${case.id} sent: ${result::class.java.simpleName}" }
        return when (result) {
            is ChannelSendResult.Accepted -> Sent.Turn(case.id, result.anchorEventId, reopened = reopened)
            is ChannelSendResult.Duplicate -> Sent.Turn(result.caseId, result.eventId, replay = true)
            ChannelSendResult.Busy -> Sent.Said(Outcome.StillRunning)
            ChannelSendResult.Stuck -> Sent.Said(Outcome.Stuck)
            is ChannelSendResult.Blocked ->
                Sent.Said(if (result.reason == TurnGuard.Reason.OAUTH) Outcome.Authorization else Outcome.Question(result.text, result.agentName))
            // A refusal is permanent for this case (closed, gone, workspace being removed): a retry is refused again, so "try
            // again" would be false and "did not finish" would be wrong. The only way on is a new conversation.
            is ChannelSendResult.Refused -> Sent.Said(Outcome.ConversationEnded)
        }
    }

    /** Reopens an ended case; false when it cannot be, so that the user is told to start a new conversation. */
    private fun reopen(case: Case): Boolean =
        try {
            caseService.reopenCase(case.id)
            true
        } catch (e: Exception) {
            logger.warn { "[ChatBridge] case ${case.id} could not be reopened (${e::class.java.simpleName})" }
            false
        }

    /**
     * Creates the case of a conversation, owned by the user (`createdBy`, which the lookup requires) and with an ADMIN
     * relation, so that it is listed on the web. If the grant fails the case is soft-deleted, so that no empty conversation
     * shows up.
     */
    private fun createCase(request: SendRequest): Case {
        val metadata = EntityMetadata(createdBy = request.user.id.toString())
        val draft = Case(metadata = metadata, namespaceId = request.namespace.id, externalThreadId = request.key.value)
        val case =
            caseService.create(
                when {
                    request.key.hasThread -> draft
                    else -> draft.copy(title = "${properties.assistantName} on ${ChatBridgeThreadKey.displayName(request.key.channel)}")
                },
            )
        try {
            permissionService.grantPermission(request.user.id.toString(), EntityType.CASE, case.id.toString(), PermissionRelation.ADMIN)
        } catch (e: Exception) {
            logger.warn { "[ChatBridge] granting case ${case.id} failed (${e::class.java.simpleName}), deleting it" }
            discardIfEmpty(case)
            throw e
        }
        logger.debug { "[ChatBridge] case ${case.id} started for user ${request.user.id}" }
        return case
    }

    /**
     * Soft-deletes a case that was created for a message that did not get in, but only while it holds no message or answer of a
     * person and no turn: whatever landed in it meanwhile (a web message, a launched turn) is kept, and so is the running turn.
     * A case whose content cannot be read is kept too: a stray empty conversation costs less than a lost one.
     *
     * @return true when the case was deleted
     */
    private fun discardIfEmpty(case: Case): Boolean {
        val deleted =
            try {
                val log = caseService.findActiveRuntime(case.id)?.loggedEvents() ?: caseEventService.findByParent(case.id)
                log.none { it is MessageEvent || it is AnswerEvent || it is AgentSelectedEvent } && caseService.delete(case.id)
            } catch (e: Exception) {
                logger.warn { "[ChatBridge] could not check or delete the half-started case ${case.id}" }
                logger.debug(e) { "[ChatBridge] stack trace of the failed deletion of case ${case.id}" }
                false
            }
        if (!deleted) logger.debug { "[ChatBridge] case ${case.id} kept: it holds a message" }
        return deleted
    }

    /** The users the email of [event] designates: none without an email. Never creates one. */
    private fun findUsers(event: ChatBridgeEvent): List<User> =
        event.identity
            ?.email
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { userService.findActiveByEmail(it) }
            .orEmpty()

    /** Same rule as the case runtime: the namespace default agent, else the platform one, resolved for [user]. */
    private fun hasUsableDefaultAgent(
        namespace: Namespace,
        user: User,
    ): Boolean =
        (namespace.defaultAgentName ?: agentConfigProperties.agentName)
            ?.let { agentService.resolveAgentName(namePart = it, namespaceId = namespace.id, userId = user.id) } != null

    private fun readsNamespace(
        user: User,
        namespace: Namespace,
    ): Boolean =
        permissionService.hasPermission(
            userId = user.id.toString(),
            entityType = EntityType.NAMESPACE,
            entityId = namespace.id.toString(),
            action = Action.READ,
        )

    /** The session context of the user, or null on failure: no case is created then. */
    private fun resolveContext(
        user: User,
        namespaceId: UUID,
    ): ResolvedContext? =
        when (val result = userSessionContextResolver.resolve(user.externalId, namespaceId)) {
            is UserContextResult.Success ->
                ResolvedContext(
                    userSessionContextResolver.mergePreferredLanguage(
                        result.sessionContext,
                        user.preferredLanguage?.takeIf { it.isNotBlank() },
                    ),
                )

            // The reason stays out of the log: it may quote an upstream error body.
            is UserContextResult.PermanentFailure,
            is UserContextResult.TransientFailure,
            -> {
                logger.warn { "[ChatBridge] the context of user ${user.id} could not be resolved, no case created" }
                null
            }
        }

    private data class ResolvedContext(
        val sessionContext: Map<String, Any?>?,
    )

    /**
     * Waits for the turn of [turn] to hand back, then decides what to say ([decideOutcome]). PENDING is set before the send
     * returns, so only IDLE or a terminal status ends the wait, and no IDLE of an earlier turn can be taken for this one.
     *
     * A replay reads what is already logged instead: a turn that handed back is read, one still running is waited for as
     * usual, and one that is neither (the process died with it) is a failure now, not after the watch.
     */
    private suspend fun awaitOutcome(turn: Sent.Turn): Outcome {
        val runtime = caseService.findActiveRuntime(turn.caseId)
        val (status, costPaused) =
            when {
                // No live runtime: it ended and was evicted, so the persisted status is final.
                runtime == null -> persistedStatus(turn) to false
                isDead(turn, runtime) -> return Outcome.Stuck
                else -> waitForHandBack(turn.caseId, runtime)
            }
        // A replay whose case is persisted in-flight with no runtime in memory: the process that ran it is gone.
        if (turn.replay && runtime == null && status in setOf(CaseStatus.PENDING, CaseStatus.RUNNING)) return Outcome.Stuck
        val events = if (status == CaseStatus.IDLE) runtime?.loggedEvents() ?: caseEventService.findByParent(turn.caseId) else emptyList()
        return when {
            turn.reopened && status.isTerminal() -> Outcome.ConversationEnded
            else -> decideOutcome(status, events, turn.anchor, costPaused)
        }
    }

    private fun persistedStatus(turn: Sent.Turn): CaseStatus = caseService.findById(turn.caseId)?.status ?: CaseStatus.ERROR

    /**
     * A replayed turn whose runtime was rehydrated into RUNNING or PENDING and that nothing of this process runs: the run died
     * with the process that had it. A runtime this process launched is not dead, nor is a turn a launch gate holds.
     */
    private fun isDead(
        turn: Sent.Turn,
        runtime: CaseRuntime,
    ): Boolean = turn.replay && runtime.rehydratedInFlight && !caseService.hasRunningExecutions(listOf(turn.caseId))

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

    /** The link of the case on the web, or null without a configured template. */
    private fun linkTo(
        namespace: Namespace,
        caseId: UUID,
    ): String? =
        properties.caseLinkTemplate
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.replace(ChatBridgeProperties.CASE_ID_PLACEHOLDER, caseId.toString())
            ?.replace(ChatBridgeProperties.NAMESPACE_ID_PLACEHOLDER, namespace.id.toString())
            ?.replace(ChatBridgeProperties.NAMESPACE_EXTERNAL_ID_PLACEHOLDER, namespace.externalId.orEmpty())

    /** Slack with the flag on: the only channel whose conversations are per message. */
    private fun isSlackWithFlag(base: ChatBridgeThreadKey.Key): Boolean = properties.slackConversationPerMessage && base.channel == "SLACK"

    /**
     * The key of the conversation of a top-level Slack message, when there is one; null for everything else. A top-level event whose
     * message id has no well-formed timestamp keeps the channel conversation of Phase 1: counted and logged, with no id and no text.
     */
    private fun perMessageKeyOf(
        event: ChatBridgeEvent,
        base: ChatBridgeThreadKey.Key,
        id: String,
    ): ChatBridgeThreadKey.Key? =
        when {
            !isSlackWithFlag(base) || base.hasThread -> null
            else ->
                ChatBridgeThreadKey.slackMessage(event.input?.messageId).also {
                    if (it == null) {
                        logger.info { "[ChatBridge] event $id: no usable message id, the channel conversation is used" }
                        count(RESOLUTION, "kind", "fallback")
                    }
                }
        }

    /**
     * Delivers what was to be posted for [eventId] as a message to the user through the proactive API, so that the bridge tells us the
     * thread of the message it posts.
     *
     * A `202` only says the bridge QUEUED the message: it can still fail (no installation, unknown user, missing scope, user not
     * reachable). So the status is read BEFORE the event is closed:
     * - `SENT` with a thread id: the thread is stored as the reply key, then the event is closed with an EMPTY answer (the message went
     *   out on its own);
     * - `FAILED`: the answer was NOT delivered: it goes by the callback, as in Phase 1 (the failure is counted, and logged by its code
     *   class only);
     * - anything else (`QUEUED`, `RETRYING`, an unknown message, an error, polls used up): the bridge retries by itself, so the event is
     *   closed empty rather than risk the user getting the answer twice; the reply key stays unset and a later reply finds the case
     *   lazily;
     * and a `409` (the message exists) is read the same way. Other failures retry the POST once (idempotent by its id) and then fall back
     * to the callback: the user loses only the thread link. The event is closed exactly once, empty or full.
     */
    private suspend fun deliverProactively(
        event: ChatBridgeEvent,
        eventId: String,
        tenantId: String,
        caseId: UUID,
        markdown: String,
    ) {
        // Trimmed, not lower-cased: the user was found by the trimmed email, and the bridge is told what it sent.
        val email = event.identity?.email?.trim()?.takeIf { it.isNotEmpty() }
        val messageId = proactiveMessageId(caseId)
        val result =
            when {
                // Nobody to address: the callback is the only way left.
                email == null -> ProactiveResult.Rejected("no email")
                else ->
                    sendProactively(messageId, tenantId, email, caseId, markdown).let { first ->
                        when {
                            isDelivered(first) -> first
                            // The same request again: it is idempotent by its message id.
                            else -> sendProactively(messageId, tenantId, email, caseId, markdown).also { if (!isDelivered(it)) count(PROACTIVE, "result", "retry_failed") }
                        }
                    }
            }
        when {
            !isDelivered(result) -> {
                logger.warn { "[ChatBridge] proactive message for case $caseId not delivered (${(result as? ProactiveResult.Rejected)?.reason}), answering by callback" }
                count(PROACTIVE, "result", "callback_fallback")
                post(eventId, caseId, markdown)
            }

            else -> {
                count(PROACTIVE, "result", if (result == ProactiveResult.Conflict) "conflict" else "sent")
                when (val learned = learnBotMessage(caseId, messageId)) {
                    is Learned.Failed -> {
                        logger.warn { "[ChatBridge] proactive message for case $caseId failed after being accepted (${learned.code}), answering by callback" }
                        count(PROACTIVE, "result", "failed_delivery")
                        post(eventId, caseId, markdown)
                    }

                    is Learned.Thread -> {
                        storeReplyKey(caseId, learned.threadId)
                        closeEvent(eventId)
                    }

                    Learned.Pending -> {
                        count(PROACTIVE, "result", "pending")
                        closeEvent(eventId)
                    }
                }
            }
        }
    }

    private fun isDelivered(result: ProactiveResult): Boolean = result is ProactiveResult.Accepted || result == ProactiveResult.Conflict

    private fun sendProactively(
        messageId: String,
        tenantId: String,
        email: String,
        caseId: UUID,
        markdown: String,
    ): ProactiveResult =
        try {
            messageClient.send(messageId, tenantId, email, caseId.toString(), markdown)
        } catch (e: Exception) {
            ProactiveResult.Rejected(e::class.java.simpleName)
        }

    /**
     * Closes the event without a visible message: the answer went out as a message of its own. One more attempt on failure (the same
     * event id and sequence: the bridge deduplicates); the final failure is counted and logged by class only. Never throws.
     */
    private fun closeEvent(eventId: String) {
        val callback = AnswerCallback(eventId = eventId, answers = emptyList())
        val delivered = deliverClosing(callback) || deliverClosing(callback)
        if (!delivered) {
            count(PROACTIVE, "result", "close_failed")
            logger.warn { "[ChatBridge] event ${loggableId(eventId)} could not be closed after two attempts" }
        }
    }

    private fun deliverClosing(callback: AnswerCallback): Boolean =
        try {
            answerClient.postDelivered(callback)
        } catch (e: Exception) {
            logger.warn { "[ChatBridge] event ${loggableId(callback.eventId)} could not be closed: ${e::class.java.simpleName}" }
            false
        }

    /** What the status of the message of a case says, once polled. */
    private sealed interface Learned {
        /** `SENT`: the bridge posted it, in this thread. */
        data class Thread(
            val threadId: String,
        ) : Learned

        /** `FAILED`: it will not be delivered. [code] is the class of the reason the bridge gave. */
        data class Failed(
            val code: String,
        ) : Learned

        /** Not known to be sent or failed: the bridge is still on it, or did not answer. */
        data object Pending : Learned
    }

    /**
     * Asks the bridge up to [STATUS_POLLS] times, [statusPollIntervalMs] apart, what became of the message, and stops at the first
     * terminal state. The whole step is bounded ([STATUS_POLLS] short calls), well inside the 5 minutes the bridge keeps an event open.
     * An error counts as "not known yet". Never throws, apart from a cancellation.
     */
    private suspend fun learnBotMessage(
        caseId: UUID,
        messageId: String,
    ): Learned {
        var attempt = 0
        var learned: Learned = Learned.Pending
        try {
            while (learned == Learned.Pending && attempt < STATUS_POLLS) {
                if (attempt > 0) delay(statusPollIntervalMs)
                attempt++
                val status = (messageClient.status(messageId) as? ProactiveResult.Accepted)?.status
                learned =
                    when {
                        status?.status == STATUS_FAILED -> Learned.Failed(status.code?.let { codeClass(it) } ?: "unknown")
                        status?.status == STATUS_SENT && !status.threadId.isNullOrEmpty() -> Learned.Thread(status.threadId)
                        else -> Learned.Pending
                    }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "[ChatBridge] the status of the message of case $caseId could not be read (${e::class.java.simpleName})" }
        }
        return learned
    }

    /** The reason of a failure as the bridge names it, kept to a short constant-like token: a code, never free text. */
    private fun codeClass(code: String): String = code.takeIf { it.length <= 32 && it.all { c -> c.isUpperCase() || c == '_' || c.isDigit() } } ?: "other"

    private fun storeReplyKey(
        caseId: UUID,
        threadId: String,
    ) {
        val key = ChatBridgeThreadKey.of("SLACK", threadId) as? ChatBridgeThreadKey.Key
        if (key != null) {
            runCatching { caseService.setExternalReplyThreadId(caseId, key.value) }
                .onFailure { logger.warn { "[ChatBridge] could not store the reply key of case $caseId (${it::class.java.simpleName})" } }
        }
    }

    private fun proactiveMessageId(caseId: UUID): String = "agentos-case-$caseId"

    private fun count(
        name: String,
        tagName: String,
        tagValue: String,
    ) {
        meterRegistry?.counter(name, tagName, tagValue)?.increment()
        // One line per resolution, with the kind only: the case id is logged where the case is known, never a thread id or a text.
        if (name == RESOLUTION) logger.debug { "[ChatBridge] thread resolution: $tagValue" }
    }

    /** Posts one answer. Never throws: a failure of the bridge never reaches the case. */
    private fun post(
        eventId: String,
        caseId: UUID?,
        markdown: String,
    ) {
        try {
            answerClient.post(
                AnswerCallback(eventId = eventId, answers = listOf(AnswerCallback.Answer(answerId = caseId?.toString(), markdown = markdown))),
            )
        } catch (e: Exception) {
            logger.warn { "[ChatBridge] answer for event ${loggableId(eventId)} not delivered: ${e::class.java.simpleName}" }
            logger.debug(e) { "[ChatBridge] stack trace of the undelivered answer for event ${loggableId(eventId)}" }
        }
    }

    companion object : KLogging() {
        private const val RESOLUTION = "agentos.chatbridge.thread.resolution"
        private const val PROACTIVE = "agentos.chatbridge.proactive"
        private const val LAZY = "agentos.chatbridge.thread.lazy"
        private const val STATUS_SENT = "SENT"
        private const val STATUS_FAILED = "FAILED"

        /** How many cases a reply under a bot message of unknown id may ask the bridge about. */
        internal const val LAZY_CANDIDATES = 5

        /** The longest the lazy search may take in all, whatever the number of candidates: 5 calls of at most 2 s would be 10 s. */
        internal const val LAZY_BUDGET_MS = 4_000L

        /** How often, and how far apart, the status of a message is polled to learn its thread. */
        private const val STATUS_POLLS = 5
        internal const val STATUS_POLL_INTERVAL_MS = 300L

        private val NO_MESSAGE_CLIENT =
            object : ChatBridgeMessageClient {
                override fun send(
                    messageId: String,
                    tenantId: String,
                    email: String,
                    answerId: String,
                    markdown: String,
                ): ProactiveResult = ProactiveResult.Rejected("no client")

                override fun status(messageId: String): ProactiveResult = ProactiveResult.Rejected("no client")
            }

        /** Fixed number of lock stripes: nothing to create or clean up per conversation. */
        private const val LOCK_STRIPES = 64

        /** The watch checks the cost pause this often. */
        private const val WATCH_SLICE_MS = 2_000L

        /** The tenant id of the bridge contract, matched whole and as received. */
        private val TENANT_ID = Regex("^[A-Za-z0-9._-]{1,64}$")
    }
}
