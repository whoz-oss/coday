package io.whozoss.agentos.caseEvent

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseConfigProperties
import io.whozoss.agentos.caseFlow.CaseLiveView
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.logging.errorSafe
import io.whozoss.agentos.logging.warnSafe
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateSseController
import io.whozoss.agentos.notification.NotificationBroadcaster
import io.whozoss.agentos.notification.NotificationSignalKind
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.security.declarative.AgentOsAuthentication
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.sendOpenFrame
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import mu.KLogging
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.Authentication
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
/**
 * SSE endpoint fanning in events from every active case belonging to the current user
 * into a single stream, filtered to the event types a notification client cares about.
 *
 * Tagged "sse" to be excluded from OpenAPI generation (ng-openapi-gen.json).
 * Clients should use the browser EventSource API, not a regular HTTP client.
 *
 * Deliberately separate from [CaseEventSseController]: no history replay, N concurrent
 * per-case collectors instead of one, a periodic reconciliation loop with no equivalent
 * in the per-case stream, and an extra [UserService] dependency the per-case controller
 * has no other reason to take on.
 */
@Tag(name = "sse", description = "Server-Sent Events endpoints — use EventSource API, not HTTP client")
@RestController
@RequestMapping("/api/cases")
class GlobalCaseEventSseController(
    private val caseService: CaseService,
    private val userService: UserService,
    private val caseConfig: CaseConfigProperties,
    private val activeCompanionSessionRegistry: ActiveCompanionSessionRegistry,
    private val permissionService: PermissionService,
    private val caseListUpdateBroadcaster: NamespaceCaseListUpdateBroadcaster,
    /** The wake-up hints of new or changed inbox notifications. Optional: without it the stream carries none. */
    private val notificationBroadcaster: NotificationBroadcaster? = null,
    /**
     * Re-checks, at each heartbeat and at each reconciliation, what the user of a stream still reads. Optional: a
     * controller built without it checks the rights at connection only.
     */
    private val accessGuard: SseAccessGuard? = null,
) {
    private val heartbeatIntervalMs get() = caseConfig.sseHeartbeatIntervalMs
    private val pollIntervalMs get() = caseConfig.globalEventsPollIntervalMs

    /**
     * Parent of every connection's scope, owned by this controller.
     *
     * A connection's scope is otherwise cancelled only by the emitter callbacks (onCompletion, onTimeout,
     * onError), and Spring fires those only for an emitter bound to a live async request. An emitter that
     * never reached one (an aborted dispatch, a unit test calling [streamMyEvents] directly) would leave its
     * reconciliation loop polling forever. Parenting the scopes here gives them an owner that always ends:
     * [shutdown], on context close.
     */
    private val streamsJob = SupervisorJob()

    /** Stops every stream this controller started, whatever state their emitter is in. */
    @PreDestroy
    fun shutdown() {
        streamsJob.cancel()
    }

    /**
     * Stream notifiable events across all of the current user's active cases via SSE.
     *
     * GET /api/cases/events/mine
     *
     * No history replay — a fresh connection only sees events from the moment it
     * connects onward. Each frame carries the same shape as the per-case stream
     * ([CaseEventSseController]); every [CaseEvent] already carries its own `caseId`,
     * so a consumer can always tell which case an event belongs to.
     */
    @Operation(
        tags = ["sse"],
        summary = "Stream notifiable events across all of my active cases via SSE",
        description =
            "Server-Sent Events stream fanning in PendingConfirmationEvent, ConfirmationResolvedEvent, " +
                "QuestionEvent, AnswerEvent, AgentFinishedEvent and ErrorEvent across every case the current " +
                "user is directly related to and that is currently active. " +
                "It also carries a 'namespace-case-list-updated' event, payload '{\"namespaceId\":\"...\"}', " +
                "for every namespace the user can read: reload GET /api/cases/by-parentId/{namespaceId}/mine " +
                "when it arrives, instead of opening a stream per namespace. " +
                "It also carries a 'notification-created' event, payload '{\"id\":\"...\"}', each time a notification " +
                "is added to the inbox of the current user: refetch GET /api/notifications/inbox/unread-count. " +
                "The frame is a wake-up hint only, the inbox is the record. " +
                "Use the browser EventSource API to consume this endpoint, not a regular HTTP client.",
        responses = [
            ApiResponse(
                responseCode = "200",
                description =
                    "SSE stream — each event is a JSON-serialized CaseEvent subtype " +
                        "(PendingConfirmationEvent, QuestionEvent, AgentFinishedEvent, etc.) " +
                        "with a \"type\" discriminant field and its own \"caseId\".",
                content = [Content(mediaType = "text/event-stream")],
            ),
        ],
    )
    @GetMapping("/events/mine", produces = ["text/event-stream"])
    @PreAuthorize("isAuthenticated()")
    fun streamMyEvents(): SseEmitter {
        val user = userService.getCurrentUser()
        val userId = user.id
        val authentication = AgentOsAuthentication(user)
        logger.debug { "Client connecting to global event stream for user: $userId" }

        val emitter = SseEmitter(0L) // Infinite timeout
        // Nothing else is sent before an event or the first heartbeat: the headers would wait as long (sendOpenFrame).
        emitter.sendOpenFrame()
        // Child of streamsJob: cancelling this scope ends only this connection, cancelling streamsJob ends them all.
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob(streamsJob))
        // Read by the reconciliation loop and by the heartbeat, which drops the collectors of cases that are gone.
        val childJobs = ConcurrentHashMap<UUID, Job>()

        // While this connection is open the user is counted as connected: the presence count stays accurate.
        // Counted out when the scope ends, once, however it ends: an emitter callback, a failed write or a shutdown.
        // The emitter callbacks alone do not cover every end: Spring wires them only after it has flushed the open
        // frame, so a client already gone by then leaves none of them registered. And onError is followed by
        // onCompletion, which would count the same connection out twice.
        activeCompanionSessionRegistry.markConnected(userId)
        scope.coroutineContext[Job]?.invokeOnCompletion { activeCompanionSessionRegistry.markDisconnected(userId) }

        startCaseListUpdateJob(scope, userId, authentication, emitter)
        startNotificationJob(scope, userId, emitter)
        startReconciliationJob(scope, userId, authentication, emitter, childJobs)
        startHeartbeatJob(scope, emitter, userId, childJobs)

        emitter.onCompletion {
            logger.debug { "Global SSE emitter completed for user $userId" }
            scope.cancel()
        }

        emitter.onTimeout {
            logger.debug { "Global SSE emitter timed out for user $userId" }
            scope.cancel()
        }

        emitter.onError { throwable ->
            logger.debug { "Global SSE emitter error for user $userId: ${throwable.message}" }
            scope.cancel()
        }

        logger.debug { "Global SSE connection established for user: $userId" }
        return emitter
    }

    /**
     * Periodically re-scans the user's visible+active case set and reconciles child
     * collector jobs: starts one for each newly-appeared case, cancels one for each case
     * that dropped out (ended, evicted, or no longer accessible). Cases present in both
     * the previous and new set are left completely untouched.
     *
     * Runs as a single sequential coroutine per connection. [childJobs] is shared with the heartbeat, which may only
     * cancel and remove the collector of a case that is no longer readable, so the map is concurrent.
     */
    private fun startReconciliationJob(
        scope: CoroutineScope,
        userId: UUID,
        authentication: Authentication,
        emitter: SseEmitter,
        childJobs: MutableMap<UUID, Job>,
    ) {
        scope.launch {
            while (isActive) {
                try {
                    val concerningCases =
                        withAuthentication(authentication) {
                            caseService.findConcerningUser(userId)
                        }
                    val active =
                        resolveVisibleActiveCases(
                            concerningCases,
                            caseService.getAllLiveViews(),
                        )
                    // A direct relation is not always a right to read: a project case is readable only while its
                    // holder is still in the project. What the user can no longer read is not followed.
                    val readable = accessGuard?.readableCases(userId, active.map { it.id })
                    val visibleCases = if (readable == null) active else active.filter { it.id in readable }
                    val visibleIds = visibleCases.map { it.id }.toSet()

                    // Dropped out: cancel only that case's collector, nothing else.
                    (childJobs.keys - visibleIds).forEach { staleId ->
                        childJobs.remove(staleId)?.cancel()
                    }

                    // Newly appeared: launch a collector. Already-tracked ids are untouched.
                    visibleCases.forEach { liveView ->
                        if (liveView.id !in childJobs) {
                            childJobs[liveView.id] = startCaseCollectorJob(scope, liveView, emitter)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.errorSafe(e) { "Error reconciling active case set for user $userId" }
                }
                // Work runs before the delay so the initial set is live immediately on connect.
                delay(pollIntervalMs)
            }
        }
    }

    /**
     * Carries the "reload your case list" signal of [NamespaceCaseListUpdateSseController] for every
     * namespace the user can read, so that no tab needs a stream per namespace.
     *
     * A browser allows 6 HTTP/1.1 connections per origin, shared by every tab, and a per-namespace
     * stream spent one of them in each open tab (#1616). Carrying the signal here costs nothing on
     * the wire: this stream is already open, and one tab holds it for the whole browser.
     *
     * Subscribed before this handler returns (UNDISPATCHED), hence before the client's `onopen` and
     * the reload it triggers: the broadcaster replays nothing, so an update published between that
     * reload and a later subscription would be lost for good.
     *
     * The permission is checked per update rather than resolved once at connect: a namespace created
     * or shared after the stream opened is followed at once, and a failing permission store costs
     * that one update, not every update for the life of the connection.
     */
    private fun startCaseListUpdateJob(
        scope: CoroutineScope,
        userId: UUID,
        authentication: Authentication,
        emitter: SseEmitter,
    ): Job =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                caseListUpdateBroadcaster.allEvents().collect { namespaceId ->
                    if (!canReadNamespace(userId, namespaceId, authentication)) return@collect
                    // The namespace travels in the payload: on this stream, unlike the per-namespace
                    // one, the URL does not say which list went stale.
                    emitter.send(
                        SseEmitter
                            .event()
                            .name(CASE_LIST_UPDATED_CHANNEL)
                            .data(mapOf("namespaceId" to namespaceId.toString())),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Completing the emitter is what ends the response: cancelling the scope alone kills
                // the heartbeat too, so nothing would ever write to the socket again and the request
                // would stay open. Cancelling the scope stops the other writers and counts the user out.
                logger.debug { "Failed to send a case-list update for user $userId: ${e.message}" }
                emitter.completeWithError(e)
                scope.cancel()
            }
        }

    /**
     * Same check as the per-namespace endpoint's `hasPermission(#namespaceId, 'Namespace', 'READ')`:
     * cached, bypassed for super-admins (who hold no MEMBER edge), and failing closed. A failure is
     * caught here all the same, so that it skips this update instead of ending the stream.
     */
    private fun canReadNamespace(
        userId: UUID,
        namespaceId: UUID,
        authentication: Authentication,
    ): Boolean =
        try {
            withAuthentication(authentication) {
                permissionService.hasPermission(
                    userId = userId.toString(),
                    entityType = EntityType.NAMESPACE,
                    entityId = namespaceId.toString(),
                    action = Action.READ,
                )
            }
        } catch (e: Exception) {
            logger.warnSafe(e) { "Could not check READ on namespace $namespaceId for user $userId; update skipped" }
            false
        }

    /**
     * Carries a `notification-created` frame each time a notification is added to this user's inbox, and a
     * `notification-updated` frame each time one of their notifications changes (for example it was resolved): `{id}`
     * only, in both cases.
     *
     * A wake-up hint, never the notification itself: the client refetches it (`GET /api/notifications/inbox/{id}`) or its
     * inbox, which is the record. Subscribed before the handler returns (UNDISPATCHED), like the other frames: nothing
     * is replayed, and a client that was not connected fetches its inbox when it connects.
     */
    private fun startNotificationJob(
        scope: CoroutineScope,
        userId: UUID,
        emitter: SseEmitter,
    ): Job? =
        notificationBroadcaster?.let { broadcaster ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    broadcaster
                        .events()
                        .filter { it.userId == userId }
                        .collect { signal ->
                            emitter.send(
                                SseEmitter
                                    .event()
                                    .id(signal.notificationId.toString())
                                    .name(
                                        when (signal.kind) {
                                            NotificationSignalKind.CREATED -> NOTIFICATION_CREATED_CHANNEL
                                            NotificationSignalKind.UPDATED -> NOTIFICATION_UPDATED_CHANNEL
                                        },
                                    ).data(mapOf("id" to signal.notificationId.toString())),
                            )
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.debug { "Failed to send a notification signal for user $userId: ${e.message}" }
                    emitter.completeWithError(e)
                    scope.cancel()
                }
            }
        }

    private fun startCaseCollectorJob(
        scope: CoroutineScope,
        liveView: CaseLiveView,
        emitter: SseEmitter,
    ): Job =
        scope.launch {
            try {
                liveView.events.collect { event ->
                    if (event.isNotifiable()) sendEvent(event, emitter)
                }
            } catch (e: CancellationException) {
                // Normal path: reconciliation cancelled this specific case's collector
                // (case ended/no longer visible), or the client disconnected. Must be
                // rethrown, never treated as a write failure below — otherwise a routine
                // per-case cancel would tear down the whole multi-case stream.
                throw e
            } catch (e: Exception) {
                // Write failed — socket is dead. Complete the emitter so that the response ends, then
                // tear down the whole connection (all collectors + poll loop + heartbeat share this
                // scope), which also counts the user out.
                logger.debug { "Failed to send event for case ${liveView.id}: ${e.message}" }
                emitter.completeWithError(e)
                scope.cancel()
            }
        }

    private fun sendEvent(
        event: CaseEvent,
        emitter: SseEmitter,
    ) = emitter.send(
        SseEmitter
            .event()
            .id(event.id.toString())
            .name(event.type.value)
            .data(event),
    )

    private fun startHeartbeatJob(
        scope: CoroutineScope,
        emitter: SseEmitter,
        userId: UUID,
        childJobs: MutableMap<UUID, Job>,
    ): Job =
        scope.launch {
            while (isActive) {
                delay(heartbeatIntervalMs)
                // The stream belongs to a user: one that no longer exists ends it. A case the user can no longer read,
                // or that was deleted, stops being followed, and the others go on.
                if (accessGuard != null) {
                    if (!accessGuard.isActiveUser(userId)) {
                        accessGuard.revoke(emitter)
                        scope.cancel()
                        return@launch
                    }
                    val followed = childJobs.keys.toList()
                    val readable = accessGuard.readableCases(userId, followed)
                    followed.filter { it !in readable }.forEach { childJobs.remove(it)?.cancel() }
                }
                try {
                    // SSE comment — ignored by EventSource but forces a socket write.
                    emitter.send(
                        SseEmitter
                            .event()
                            .comment("keep-alive"),
                    )
                } catch (e: Exception) {
                    // Same as the collectors: the emitter is completed so that the response ends, and
                    // the scope cancelled so that an idle user, whose only writer is this heartbeat,
                    // is counted out.
                    logger.debug { "Heartbeat write failed for user $userId — client likely disconnected" }
                    emitter.completeWithError(e)
                    scope.cancel()
                }
            }
        }

    companion object : KLogging() {
        /** The per-namespace stream's event name, so a client reads one protocol, not two. */
        const val CASE_LIST_UPDATED_CHANNEL = NamespaceCaseListUpdateSseController.NAMESPACE_CASE_LIST_UPDATED_EVENT

        /** The frame telling a user that a notification reached their inbox: a hint to refetch it. */
        const val NOTIFICATION_CREATED_CHANNEL = "notification-created"

        /** The frame telling a user that a notification of theirs changed, for example was resolved: refetch it. */
        const val NOTIFICATION_UPDATED_CHANNEL = "notification-updated"
    }
}

/**
 * Installs [authentication] into [SecurityContextHolder] on the current background thread
 * for the duration of [block], restoring the previous authentication in `finally` so
 * `@PreAuthorize` on [CaseService.findConcerningUser] remains enforced without thread-local leaks.
 */
internal inline fun <T> withAuthentication(
    authentication: Authentication,
    block: () -> T,
): T {
    val previous = SecurityContextHolder.getContext().authentication
    SecurityContextHolder.getContext().authentication = authentication
    return try {
        block()
    } finally {
        if (previous == null) {
            SecurityContextHolder.clearContext()
        } else {
            SecurityContextHolder.getContext().authentication = previous
        }
    }
}

/** Cases that both concern the owner of [concerningCases] and have a live view in memory. */
internal fun resolveVisibleActiveCases(
    concerningCases: List<Case>,
    liveViews: List<CaseLiveView>,
): List<CaseLiveView> {
    val concerningIds = concerningCases.map { it.id }.toSet()
    return liveViews.filter { it.id in concerningIds }
}
