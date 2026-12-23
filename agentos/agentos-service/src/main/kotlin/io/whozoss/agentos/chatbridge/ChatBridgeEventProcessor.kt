package io.whozoss.agentos.chatbridge

import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.cache.Cache
import org.springframework.cache.CacheManager
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Turns a chat bridge event into a message of a case as the user found by email, in the namespace whose external id is the
 * signed `tenant.id`, and posts the outcome back. Nobody is ever created. Every refusal or failure ends in a posted message.
 *
 * An event with a conversation goes to the case its [conversationKey] points to: [ChatBridgeTurnService] sends the
 * message there and waits for the reply. Details: `agentos/docs/chat-bridge.md`.
 *
 * Refusals come in this order: tenant id, user, namespace, READ, usable default agent. An unknown tenant and a missing
 * READ share one text on purpose (no namespace enumeration); the agent check comes last, so its own text reveals nothing.
 *
 * Known limits: `agentos/docs/chat-bridge.md`. Log messages carry ids only: never message text, an email, a secret or a
 * raw tenant id. A failed event is logged at ERROR with its stack trace.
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
    private val turns: ChatBridgeTurnService,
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
        val thread = true.takeIf { event.conversation?.opensThread() == true }
        var startedCaseId: UUID? = null
        var startedLink: String? = null
        try {
            // Before any lookup: it keeps a personal namespace ("user:<id>") out of reach and spares the database.
            val tenantId = event.tenant?.id?.takeIf { TENANT_ID.matches(it) }
            if (tenantId == null) {
                logger.warn { "[ChatBridge] event $id refused: tenant" }
                return post(eventId, null, texts.bridgeMisconfigured, thread)
            }
            val user = findUsers(event).singleOrNull()
            if (user == null) {
                logger.debug { "[ChatBridge] event $id refused: user" }
                return post(eventId, null, texts.accountNotFound, thread)
            }
            val namespace = namespaceService.findByExternalId(tenantId)
            if (namespace == null) {
                logger.warn { "[ChatBridge] event $id refused: unknown namespace" }
                return post(eventId, null, texts.accessDenied, thread)
            }
            if (!readsNamespace(user, namespace)) {
                logger.debug { "[ChatBridge] event $id refused: no read access" }
                return post(eventId, null, texts.accessDenied, thread)
            }
            if (!hasUsableDefaultAgent(namespace, user)) {
                logger.warn { "[ChatBridge] event $id refused: no usable agent" }
                return post(eventId, null, texts.noAgent, thread)
            }
            val context = resolveContext(user, namespace.id, id) ?: return post(eventId, null, texts.error, thread)
            val text = event.input?.text.orEmpty()
            val key = event.conversation?.keyParts()?.let { conversationKey(namespace.id, user.id, it) }
            val known = { caseId: UUID ->
                startedCaseId = caseId
                startedLink = linkTo(namespace, caseId)
            }
            val delivery = turns.deliver(user, namespace.id, text, context.sessionContext, key, eventId, known)
            post(eventId, delivery.caseId, texts.render(delivery.outcome, startedLink), thread)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(e) { "[ChatBridge] event $id failed (${e::class.java.simpleName}), case=$startedCaseId" }
            post(eventId, startedCaseId, texts.withLink(texts.error, startedLink), thread)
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
        eventLogId: String,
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
                logger.warn { "[ChatBridge] event $eventLogId: the context of user ${user.id} could not be resolved, no case created" }
                null
            }
        }

    private data class ResolvedContext(
        val sessionContext: Map<String, Any?>?,
    )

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
        thread: Boolean?,
    ) {
        try {
            answerClient.post(
                AnswerCallback(
                    eventId = eventId,
                    answers = listOf(AnswerCallback.Answer(answerId = caseId?.toString(), markdown = markdown)),
                    thread = thread,
                ),
            )
        } catch (e: Exception) {
            logger.warn { "[ChatBridge] answer for event ${loggableId(eventId)} not delivered: ${e::class.java.simpleName}" }
            logger.debug(e) { "[ChatBridge] stack trace of the undelivered answer for event ${loggableId(eventId)}" }
        }
    }

    companion object : KLogging() {
        /** The tenant id of the bridge contract, matched whole and as received. */
        private val TENANT_ID = Regex("^[A-Za-z0-9._-]{1,64}$")
    }
}
