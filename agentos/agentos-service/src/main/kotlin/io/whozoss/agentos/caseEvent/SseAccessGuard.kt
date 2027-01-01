package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.stereotype.Component
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.UUID

/**
 * Re-checks, while a server-sent stream is open, that the person who opened it still has the right to read what it
 * carries. The right is checked when the stream is opened (`@PreAuthorize`), and the streams last for hours: a
 * membership removed, a case deleted or a user deactivated in the meantime must end the stream, not wait for the
 * browser to reconnect.
 *
 * The four SSE controllers (one case, all the cases of a user, the case list of a namespace, its case invalidations)
 * share this one class, each calling it from its keep-alive loop. It never reads the security context, which is cleared
 * once the request that opened the stream has returned: the caller captures the user id at connection and passes it.
 * A check that fails, for any reason, counts as a loss of access: the stream closes and the client reconnects, which
 * either succeeds or gets a 404.
 *
 * It injects repositories and the permission service, never `CaseService`, so that the controllers can share it without
 * closing a dependency cycle.
 */
@Component
class SseAccessGuard(
    private val permissionService: PermissionService,
    private val caseRepository: CaseRepository,
    private val namespaceRepository: NamespaceRepository,
    private val userService: UserService,
) {
    /** Whether [userId] still holds Case READ on [caseId] and the case still exists (is not deleted). */
    fun canReadCase(
        userId: UUID,
        caseId: UUID,
    ): Boolean =
        guarded {
            caseRepository.findByIds(listOf(caseId)).isNotEmpty() &&
                permissionService.hasPermission(userId.toString(), EntityType.CASE, caseId.toString(), Action.READ)
        }

    /** The ids among [caseIds] that [userId] still reads and that still exist, in one batch. */
    fun readableCases(
        userId: UUID,
        caseIds: Collection<UUID>,
    ): Set<UUID> =
        guarded(emptySet()) {
            val readable = permissionService.readableIds(userId.toString(), EntityType.CASE, caseIds.map { it.toString() })
            caseRepository
                .findByIds(caseIds.filter { it.toString() in readable })
                .map { it.id }
                .toSet()
        }

    /** Whether [userId] still holds Namespace READ on [namespaceId] and the namespace still exists. */
    fun canReadNamespace(
        userId: UUID,
        namespaceId: UUID,
    ): Boolean =
        guarded {
            namespaceRepository.findByIds(listOf(namespaceId)).isNotEmpty() &&
                permissionService.hasPermission(userId.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.READ)
        }

    /** Whether [userId] is still an existing, not deleted user. */
    fun isActiveUser(userId: UUID): Boolean = guarded { userService.findById(userId) != null }

    /**
     * Ends [emitter] for a lost access: one last `access-revoked` event, so that a client can tell it from a network
     * failure and stop reconnecting to a stream it has no right to, then completion. The caller cancels the coroutine
     * scope of the connection. Writing to a connection that is already gone is not an error.
     */
    fun revoke(emitter: SseEmitter) {
        runCatching { emitter.send(SseEmitter.event().name(ACCESS_REVOKED_EVENT).data(NEUTRAL_PAYLOAD)) }
            .onFailure { logger.debug { "Could not send the access-revoked event (${it::class.simpleName})" } }
        runCatching { emitter.complete() }
        logger.debug { "SSE stream closed: the access of its user was lost" }
    }

    /** A failing lookup is a lost access: fail-closed. Only the class of the error is logged, never a message. */
    private fun <T> guarded(
        onFailure: T,
        check: () -> T,
    ): T =
        try {
            check()
        } catch (e: Exception) {
            logger.debug { "SSE access check failed (${e::class.simpleName}), treated as a loss of access" }
            onFailure
        }

    private fun guarded(check: () -> Boolean): Boolean = guarded(false, check)

    companion object : KLogging() {
        /** The last frame of a stream whose user lost access: the client must not reconnect to it. */
        const val ACCESS_REVOKED_EVENT = "access-revoked"

        /** SSE requires a data field for browsers to dispatch the event; this carries no business data. */
        const val NEUTRAL_PAYLOAD = "{}"
    }
}
