package io.whozoss.agentos.chatbridge

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRuntime
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Turns an event of the chat bridge into a new case as the user found by email, and posts the outcome back. Nobody is
 * ever created: the email must match exactly one user. Every refusal or failure ends in a message, never in silence.
 *
 * Known limits: see `agentos/docs/chat-bridge.md` (Known limits) for deduplication. A case still running when the watch
 * ends gets the still-running text; its real answer is never posted (the bridge closes the event after 5 minutes) and
 * stays on the web. Logs carry ids only: never message text, an email or a secret.
 */
@Service
@ConditionalOnProperty(prefix = "agentos.chat-bridge", name = ["enabled"], havingValue = "true")
class ChatBridgeEventProcessor(
    private val userService: UserService,
    private val permissionService: PermissionService,
    private val agentConfigService: AgentConfigService,
    private val userSessionContextResolver: UserSessionContextResolver,
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
    private val caseListUpdateBroadcaster: NamespaceCaseListUpdateBroadcaster,
    private val answerClient: ChatBridgeAnswerClient,
    private val properties: ChatBridgeProperties,
    private val clock: Clock,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /**
     * Event ids already accepted. Time comes from [clock], so that tests can move it. `internal` for the tests, which
     * call `cleanUp()` to run the pending maintenance in their own thread.
     */
    internal val seen: Cache<String, Boolean> =
        Caffeine
            .newBuilder()
            .maximumSize(properties.dedupMaxEntries.toLong())
            .expireAfterWrite(Duration.ofMinutes(properties.dedupTtlMinutes))
            .ticker { TimeUnit.MILLISECONDS.toNanos(clock.millis()) }
            .build()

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
        val isNew = seen.asMap().putIfAbsent(eventId, true) == null
        if (isNew) {
            scope.launch { process(event) }
        } else {
            logger.info { "[ChatBridge] event ${loggableId(eventId)} already accepted, skipped" }
        }
        return isNew
    }

    /** Does the work of one accepted event and posts exactly one answer. `internal` so that tests skip the launch. */
    internal suspend fun process(event: ChatBridgeEvent) {
        val eventId = event.eventId.orEmpty()
        var startedCaseId: UUID? = null
        try {
            val user = findUsers(event).singleOrNull()
            val agentName = user?.takeIf { readsNamespace(it) }?.let { deployedAgentName(it) }
            when {
                user == null -> post(eventId, null, ChatBridgeTexts.ACCOUNT_NOT_FOUND)
                agentName == null -> post(eventId, null, ChatBridgeTexts.ACCESS_DENIED)
                else -> {
                    val context = resolveContext(user)
                    when {
                        context == null -> post(eventId, null, ChatBridgeTexts.ERROR)
                        else -> {
                            val case = createAndSend(user, agentName, event.input?.text.orEmpty(), context.sessionContext)
                            startedCaseId = case.id
                            post(eventId, case.id, ChatBridgeTexts.render(awaitOutcome(case.id), linkTo(case.id)))
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error { "[ChatBridge] event ${loggableId(eventId)} failed (${e::class.java.simpleName}), case=$startedCaseId" }
            logger.debug(e) { "[ChatBridge] stack trace of the failure of event ${loggableId(eventId)}" }
            post(eventId, startedCaseId, ChatBridgeTexts.withLink(ChatBridgeTexts.ERROR, startedCaseId?.let { linkTo(it) }))
        }
    }

    /** The users the email of [event] designates: none without an email. Never creates one. */
    private fun findUsers(event: ChatBridgeEvent): List<User> =
        event.identity
            ?.email
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { userService.findActiveByEmail(it) }
            .orEmpty()

    private fun readsNamespace(user: User): Boolean =
        permissionService.hasPermission(
            userId = user.id.toString(),
            entityType = EntityType.NAMESPACE,
            entityId = namespaceId().toString(),
            action = Action.READ,
        )

    /**
     * The canonical name of the configured agent when it is deployed to [user]. The lookup is a prefix match, hence the
     * exact filter.
     */
    private fun deployedAgentName(user: User): String? =
        agentConfigService
            .findDeployedByNamespaceIdAndUserIdAndName(
                namespaceId = namespaceId(),
                userId = user.id,
                agentName = properties.agentName,
            ).firstOrNull { it.name.equals(properties.agentName, ignoreCase = true) }
            ?.name

    /** The session context of the user, or null on failure: no case is created then. */
    private fun resolveContext(user: User): ResolvedContext? =
        when (val result = userSessionContextResolver.resolve(user.externalId, namespaceId())) {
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
     * Creates the case and sends the message. If the grant or the message fails the case is soft-deleted, so that no
     * empty conversation shows up.
     */
    private fun createAndSend(
        user: User,
        agentName: String,
        text: String,
        sessionContext: Map<String, Any?>?,
    ): Case {
        // Explicit: null would inherit the namespace's worktree automation, which a chat message must not.
        val case = caseService.create(Case(namespaceId = namespaceId(), title = titleOf(text)), worktree = false)
        try {
            permissionService.grantPermission(user.id.toString(), EntityType.CASE, case.id.toString(), PermissionRelation.ADMIN)
            caseListUpdateBroadcaster.publishCaseCreated(case.namespaceId)
            caseService.addMessage(
                caseId = case.id,
                actor = Actor(id = user.id.toString(), displayName = user.displayName(), role = ActorRole.USER),
                content = listOf(MessageContent.Text("@$agentName $text")),
                sessionContext = sessionContext,
            )
        } catch (e: Exception) {
            logger.warn { "[ChatBridge] starting case ${case.id} failed (${e::class.java.simpleName}), deleting it" }
            runCatching { caseService.delete(case.id) }
                .onFailure { e ->
                    logger.warn { "[ChatBridge] could not delete the half-started case ${case.id}" }
                    logger.debug(e) { "[ChatBridge] stack trace of the failed deletion of case ${case.id}" }
                }
            throw e
        }
        logger.info { "[ChatBridge] case ${case.id} started for user ${user.id}" }
        return case
    }

    private fun titleOf(text: String): String = text.trim().replace(WHITESPACE, " ").take(MAX_TITLE_LENGTH)

    /**
     * Waits for the first turn of [caseId] to hand back, then decides what to say ([decideOutcome]).
     *
     * Only IDLE or a terminal status ends the wait: CREATED and PENDING mean the turn has not started yet, since the
     * run is launched asynchronously. A run held at its cost threshold ends the wait at once.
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
            if (handedBack == null) costPaused = caseService.isCostPaused(caseId)
        }
        return (handedBack ?: runtime.statusFlow.value) to costPaused
    }

    /** The link of the case on the web, or null without a web base URL. */
    private fun linkTo(caseId: UUID): String? =
        properties.webBaseUrl
            .trim()
            .trimEnd('/')
            .takeIf { it.isNotEmpty() }
            ?.let { "$it/agentos/home?ns=${namespaceId()}&case=$caseId" }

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

    /** Validated at startup: an enabled bridge always has one. */
    private fun namespaceId(): UUID = checkNotNull(properties.namespaceId) { "agentos.chat-bridge.namespace-id is not set" }

    companion object : KLogging() {
        private const val MAX_TITLE_LENGTH = 80

        /** The watch checks the cost pause this often. */
        private const val WATCH_SLICE_MS = 2_000L

        private val WHITESPACE = Regex("\\s+")
    }
}
