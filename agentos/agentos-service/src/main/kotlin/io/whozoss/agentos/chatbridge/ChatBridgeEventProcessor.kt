package io.whozoss.agentos.chatbridge

import io.whozoss.agentos.agent.DefaultAgentResolver
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRuntime
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.logging.errorSafe
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextResult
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

/**
 * Turns a chat bridge event into a new case as the user found by email, in the namespace whose external id is the signed
 * `tenant.id`, and posts the outcome back. Nobody is ever created. Every refusal or failure ends in a posted message.
 *
 * Refusals come in this order: tenant id, user, namespace, READ, usable default agent. An unknown tenant and a missing
 * READ share one text on purpose (no namespace enumeration); the agent check comes last, so its own text reveals nothing.
 *
 * A cost hold keeps the case RUNNING and writes no event, so [RunCostService] is the only way to tell it from a busy run;
 * the watch asks after each 2 s slice. Known limits: `agentos/docs/chat-bridge.md`. Log messages carry ids only: never
 * message text, an email, a secret or a raw tenant id. A failed event is logged at ERROR with its stack trace.
 */
@Service
@ConditionalOnProperty(prefix = "agentos.chat-bridge", name = ["enabled"], havingValue = "true")
class ChatBridgeEventProcessor(
    private val userService: UserService,
    private val permissionService: PermissionService,
    private val namespaceService: NamespaceService,
    private val defaultAgentResolver: DefaultAgentResolver,
    private val userSessionContextResolver: UserSessionContextResolver,
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
    private val runCostService: RunCostService,
    private val caseListUpdateBroadcaster: NamespaceCaseListUpdateBroadcaster,
    private val answerClient: ChatBridgeAnswerClient,
    private val properties: ChatBridgeProperties,
    cacheManager: CacheManager,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val texts = ChatBridgeTexts(properties.productName, properties.assistantName)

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
            if (defaultAgentResolver.resolve(namespace.id, user.id).agentName == null) {
                logger.warn { "[ChatBridge] event $id refused: no usable agent" }
                return post(eventId, null, texts.noAgent)
            }
            val context = resolveContext(user, namespace.id) ?: return post(eventId, null, texts.error)
            val case = createAndSend(user, namespace.id, event.input?.text.orEmpty(), context.sessionContext)
            startedCaseId = case.id
            startedLink = linkTo(namespace, case.id)
            post(eventId, case.id, texts.render(awaitOutcome(case.id), startedLink))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The exception is that of a case run (a provider, a tool) or of the bridge answer (its URL): its message
            // and causes stay at DEBUG, the chat message and the user email never reach the log.
            logger.errorSafe(e) { "[ChatBridge] event $id failed, case=$startedCaseId" }
            post(eventId, startedCaseId, texts.withLink(texts.error, startedLink))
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
     * Creates the case and sends the message. If the grant or the message fails the case is soft-deleted, so that no
     * empty conversation shows up.
     */
    private fun createAndSend(
        user: User,
        namespaceId: UUID,
        text: String,
        sessionContext: Map<String, Any?>?,
    ): Case {
        // Explicit: null would inherit the namespace's worktree automation, which a chat message must not.
        val case = caseService.create(Case(namespaceId = namespaceId, title = titleOf(text)), worktree = false)
        try {
            permissionService.grantPermission(user.id.toString(), EntityType.CASE, case.id.toString(), PermissionRelation.ADMIN)
            caseListUpdateBroadcaster.publishCaseCreated(case.namespaceId)
            caseService.addMessage(
                caseId = case.id,
                actor = Actor(id = user.id.toString(), displayName = user.displayName(), role = ActorRole.USER),
                content = listOf(MessageContent.Text(text)),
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
        logger.debug { "[ChatBridge] case ${case.id} started for user ${user.id}" }
        return case
    }

    private fun titleOf(text: String): String = text.trim().replace(SEVERAL_WHITESPACES, " ").take(MAX_TITLE_LENGTH)

    /**
     * Waits for the first turn of [caseId] to hand back, then decides what to say ([decideOutcome]). Only IDLE or a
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
        private const val MAX_TITLE_LENGTH = 80

        /** The watch checks the cost pause this often. */
        private const val WATCH_SLICE_MS = 2_000L

        private val SEVERAL_WHITESPACES = Regex("\\s+")

        /** The tenant id of the bridge contract, matched whole and as received. */
        private val TENANT_ID = Regex("^[A-Za-z0-9._-]{1,64}$")
    }
}
