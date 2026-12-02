package io.whozoss.agentos.lumisdata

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
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns an event of the Lumisdata bridge into a new case and posts its outcome back to the bridge.
 *
 * [accept] is what the controller calls once the request is authenticated: it claims the event id and launches the
 * work in a scope of its own, so the bridge gets its acknowledgement at once. [process] is that work:
 *
 * 1. find the user **by email only**, among the users that exist: nobody is ever created here, and an email that
 *    matches no user or several is refused;
 * 2. check that the user reads the configured namespace and has the configured agent deployed;
 * 3. resolve the usual context of the user ([UserSessionContextResolver]);
 * 4. create the case in the configured namespace, give the user ADMIN on it (so that it is listed in their
 *    conversations on the web), and send their message addressed to the agent, as the same user: the pattern of
 *    [io.whozoss.agentos.scheduledPrompt.ScheduledPromptExecutor];
 * 5. watch the case, bounded by [LumisdataProperties.watchTimeoutSeconds], then post one [Outcome].
 *
 * Every refusal and every failure ends in a message to the user, never in silence, and none of them leaves this class:
 * the scope is supervised, so one event cannot affect another, and a bridge that is down never affects a case.
 *
 * **Deduplication.** The bridge may send an event again (and says so: same `eventId`). The ids are remembered in
 * memory for [LumisdataProperties.dedupTtlMinutes], at most [LumisdataProperties.dedupMaxEntries] of them, and a
 * repeat is acknowledged and dropped. Known limit: the memory is lost on restart and not shared between instances, so a
 * repeat that crosses a restart, or reaches another instance, starts another case. A durable store is a follow-up.
 *
 * **Privacy.** Logs carry event ids and case ids only: never the text of a message, an email, an answer, or the reason
 * a collaborator failed with, which may quote one.
 */
@Service
@ConditionalOnProperty(prefix = "agentos.lumisdata", name = ["enabled"], havingValue = "true")
class LumisdataEventProcessor(
    private val userService: UserService,
    private val permissionService: PermissionService,
    private val agentConfigService: AgentConfigService,
    private val userSessionContextResolver: UserSessionContextResolver,
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
    private val caseListUpdateBroadcaster: NamespaceCaseListUpdateBroadcaster,
    private val answerClient: LumisdataAnswerClient,
    private val properties: LumisdataProperties,
    private val clock: Clock,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** Event ids already accepted, with the moment they were. */
    private val seen = ConcurrentHashMap<String, Instant>()

    /** Fails the startup, naming what is missing, when the bridge is enabled without its configuration. */
    @PostConstruct
    fun validateConfiguration() {
        properties.requireConfigured()
        logger.info { "[Lumisdata] bridge enabled: $properties" }
    }

    @PreDestroy
    fun stop() {
        scope.cancel()
    }

    /**
     * Claims [event] and starts its processing in the background.
     *
     * @return true when the event is new, false when its id was already accepted (a repeat, which is not processed again)
     */
    fun accept(event: LumisdataEvent): Boolean {
        val eventId = event.eventId?.takeIf { it.isNotBlank() }
        val isNew = eventId != null && claim(eventId)
        if (isNew) {
            scope.launch { process(event) }
        }
        return isNew
    }

    /**
     * Remembers [eventId] and tells whether it was new. What is too old is dropped first, and when the bound is exceeded
     * the oldest ids go, never the one just remembered. A repeat changes nothing.
     */
    private fun claim(eventId: String): Boolean {
        val now = Instant.now(clock)
        forgetExpired(now)
        val isNew = seen.putIfAbsent(eventId, now) == null
        if (isNew) forgetOverflow(keep = eventId)
        return isNew
    }

    private fun forgetExpired(now: Instant) {
        val oldest = now.minus(Duration.ofMinutes(properties.dedupTtlMinutes))
        seen.values.removeIf { it.isBefore(oldest) }
    }

    private fun forgetOverflow(keep: String) {
        val overflow = seen.size - properties.dedupMaxEntries
        if (overflow > 0) {
            seen.entries
                .filter { it.key != keep }
                .sortedBy { it.value }
                .take(overflow)
                .forEach { seen.remove(it.key, it.value) }
        }
    }

    /**
     * Does the work of one accepted event, and posts exactly one answer for it.
     *
     * Exposed as `internal` so that unit tests drive it directly, without the launch.
     */
    internal suspend fun process(event: LumisdataEvent) {
        val eventId = event.eventId.orEmpty()
        var startedCaseId: UUID? = null
        try {
            val user = findUsers(event).singleOrNull()
            val agentName = user?.takeIf { readsNamespace(it) }?.let { deployedAgentName(it) }
            when {
                user == null -> post(eventId, null, LumisdataTexts.ACCOUNT_NOT_FOUND)
                agentName == null -> post(eventId, null, LumisdataTexts.ACCESS_DENIED)
                else -> {
                    val context = resolveContext(user)
                    when {
                        context == null -> post(eventId, null, LumisdataTexts.error(null))
                        else -> {
                            val case = createAndSend(user, agentName, event.input?.text.orEmpty(), context.sessionContext)
                            startedCaseId = case.id
                            post(eventId, case.id, LumisdataTexts.render(awaitOutcome(case.id), linkTo(case.id)))
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error { "[Lumisdata] event ${loggableId(eventId)} failed (${e::class.java.simpleName}), case=$startedCaseId" }
            post(eventId, startedCaseId, LumisdataTexts.error(startedCaseId?.let { linkTo(it) }))
        }
    }

    /** The users the email of [event] designates: none when it has no email. Never creates one. */
    private fun findUsers(event: LumisdataEvent): List<User> =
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
     * The canonical name of the configured agent when it is deployed to [user] in the namespace, null otherwise. The
     * lookup is a prefix match, so the result is narrowed to the agent whose name is the configured one in full.
     */
    private fun deployedAgentName(user: User): String? =
        agentConfigService
            .findDeployedByNamespaceIdAndUserIdAndName(
                namespaceId = namespaceId(),
                userId = user.id,
                agentName = properties.agentName,
            ).firstOrNull { it.name.equals(properties.agentName, ignoreCase = true) }
            ?.name

    /** What [UserSessionContextResolver] gives for the user, or null when it failed: no case is created then. */
    private fun resolveContext(user: User): ResolvedContext? =
        when (val result = userSessionContextResolver.resolve(user.externalId, namespaceId())) {
            is UserContextResult.Success ->
                ResolvedContext(
                    userSessionContextResolver.mergePreferredLanguage(
                        result.sessionContext,
                        user.preferredLanguage?.takeIf { it.isNotBlank() },
                    ),
                )

            // The reason is kept out of the log: it may carry the body of an upstream error.
            is UserContextResult.PermanentFailure,
            is UserContextResult.TransientFailure,
            -> {
                logger.warn { "[Lumisdata] the context of user ${user.id} could not be resolved, no case created" }
                null
            }
        }

    private data class ResolvedContext(
        val sessionContext: Map<String, Any?>?,
    )

    /**
     * Creates the case and sends the message.
     *
     * The case exists before its ADMIN grant and its first message: a failure of either soft-deletes it, so that no empty
     * conversation shows up, and is rethrown for [process] to report.
     */
    private fun createAndSend(
        user: User,
        agentName: String,
        text: String,
        sessionContext: Map<String, Any?>?,
    ): Case {
        // Always explicit: null would leave it to the namespace's automation, which a chat message must not inherit.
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
            logger.warn { "[Lumisdata] starting case ${case.id} failed (${e::class.java.simpleName}), deleting it" }
            runCatching { caseService.delete(case.id) }
                .onFailure { logger.warn { "[Lumisdata] could not delete the half-started case ${case.id}" } }
            throw e
        }
        logger.info { "[Lumisdata] case ${case.id} started for user ${user.id}" }
        return case
    }

    private fun titleOf(text: String): String = text.trim().replace(WHITESPACE, " ").take(MAX_TITLE_LENGTH)

    // -------------------------------------------------------------------------
    // Watching the case
    // -------------------------------------------------------------------------

    /**
     * Waits for the first turn of [caseId] to hand back, for at most [LumisdataProperties.watchTimeoutSeconds], then
     * decides what to say ([decideOutcome]).
     *
     * Only IDLE or a terminal status ends the wait: a case that is still CREATED or PENDING has not started its turn
     * yet, since the run is launched asynchronously. A turn already IDLE when the wait begins is a turn that finished
     * fast: the message was sent first. While the wait lasts, a run held at its cost threshold ends it at once.
     */
    private suspend fun awaitOutcome(caseId: UUID): Outcome {
        val runtime = caseService.findActiveRuntime(caseId)
        val (status, costPaused) =
            when (runtime) {
                // No live runtime: it ended and was evicted, so the persisted status is the last word.
                null -> (caseService.findById(caseId)?.status ?: CaseStatus.ERROR) to false
                else -> waitForHandBack(caseId, runtime)
            }
        val events = if (status == CaseStatus.IDLE) caseEventService.findByParent(caseId) else emptyList()
        return decideOutcome(status, events, costPaused)
    }

    /** The status the turn ended in (or the last one seen when the budget ran out), and whether the run is cost-paused. */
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

    // -------------------------------------------------------------------------
    // Posting
    // -------------------------------------------------------------------------

    /** The link of the case on the web, or null when no web base URL is configured. */
    private fun linkTo(caseId: UUID): String? =
        properties.webBaseUrl
            .trim()
            .trimEnd('/')
            .takeIf { it.isNotEmpty() }
            ?.let { "$it/agentos/home?ns=${namespaceId()}&case=$caseId" }

    /** Posts one answer. Never throws: the client logs a failure, and a failure never reaches the case. */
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
            logger.warn { "[Lumisdata] answer for event ${loggableId(eventId)} not delivered: ${e::class.java.simpleName}" }
        }
    }

    /** Validated at startup: an enabled bridge always has one. */
    private fun namespaceId(): UUID = checkNotNull(properties.namespaceId) { "agentos.lumisdata.namespace-id is not set" }

    companion object : KLogging() {
        private const val MAX_TITLE_LENGTH = 80

        /** The watch looks at the cost pause this often while the case runs. */
        private const val WATCH_SLICE_MS = 2_000L

        private val WHITESPACE = Regex("\\s+")
    }
}
