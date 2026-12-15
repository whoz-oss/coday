package org.springframework.web.servlet.mvc.method.annotation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.caseEvent.ActiveCompanionSessionRegistry
import io.whozoss.agentos.caseEvent.GlobalCaseEventSseController
import io.whozoss.agentos.caseFlow.CaseConfigProperties
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.user.User
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.springframework.http.MediaType
import java.io.IOException
import java.util.UUID
import java.util.function.Consumer

/**
 * How [GlobalCaseEventSseController] counts a connection out of [ActiveCompanionSessionRegistry], however it ends.
 *
 * Lives in Spring's package solely to bind the emitter to a handler, as Spring does when the handler method returns:
 * that binding flushes the open frame, then registers the emitter callbacks, and only then.
 */
class GlobalCaseEventSseConnectionEndSpec : StringSpec() {
    private val controllers = mutableListOf<GlobalCaseEventSseController>()

    private fun controller(
        userId: UUID,
        registry: ActiveCompanionSessionRegistry,
        heartbeatIntervalMs: Long = Long.MAX_VALUE,
    ): GlobalCaseEventSseController =
        GlobalCaseEventSseController(
            caseService =
                mockk<CaseService> {
                    every { findConcerningUser(userId) } returns emptyList()
                    every { getAllActiveCases() } returns emptyList()
                },
            userService =
                mockk<UserService> {
                    every { getCurrentUser() } returns User(metadata = EntityMetadata(id = userId), externalId = "u1")
                },
            caseConfig =
                CaseConfigProperties(sseHeartbeatIntervalMs = heartbeatIntervalMs, globalEventsPollIntervalMs = 20L),
            activeCompanionSessionRegistry = registry,
            permissionService =
                mockk<PermissionService> { every { hasPermission(any(), any(), any(), any()) } returns false },
            caseListUpdateBroadcaster = NamespaceCaseListUpdateBroadcaster(),
        ).also { controllers += it }

    /** A response whose writes all fail, as one whose client is gone; it keeps the callbacks Spring registers. */
    private class Response(private val writable: Boolean = true) : ResponseBodyEmitter.Handler {
        var onError: Consumer<Throwable>? = null
        var onCompletion: Runnable? = null

        override fun send(data: Any, mediaType: MediaType?) {
            if (!writable) throw IOException("Broken pipe")
        }

        override fun send(items: Set<ResponseBodyEmitter.DataWithMediaType>) {
            if (!writable) throw IOException("Broken pipe")
        }

        override fun complete() = Unit

        override fun completeWithError(failure: Throwable) = Unit

        override fun onTimeout(callback: Runnable) = Unit

        override fun onError(callback: Consumer<Throwable>) {
            onError = callback
        }

        override fun onCompletion(callback: Runnable) {
            onCompletion = callback
        }
    }

    private suspend fun ActiveCompanionSessionRegistry.awaitInactive(userId: UUID) =
        withTimeout(2_000) { while (isActive(userId)) delay(10) }

    init {
        afterTest {
            controllers.forEach { it.shutdown() }
            controllers.clear()
        }

        "a client gone before the open frame is flushed is counted out when the heartbeat fails" {
            val userId = UUID.randomUUID()
            val registry = ActiveCompanionSessionRegistry()
            val emitter = controller(userId, registry, heartbeatIntervalMs = 50L).streamMyEvents()
            val response = Response(writable = false)
            // Unbound, the emitter buffers every write, the heartbeat's included: none can fail yet.
            registry.isActive(userId) shouldBe true

            // Spring stops at the failed flush: no callback is registered, none will ever fire.
            shouldThrow<IOException> { emitter.initialize(response) }
            response.onCompletion shouldBe null

            // The next heartbeat write fails, and that alone must count the connection out.
            registry.awaitInactive(userId)
        }

        "a connection that ends with an error is counted out once, not once per callback" {
            val userId = UUID.randomUUID()
            val registry = ActiveCompanionSessionRegistry()
            val first = Response()
            val second = Response()
            controller(userId, registry).streamMyEvents().initialize(first)
            controller(userId, registry).streamMyEvents().initialize(second)

            // A network error: Spring calls onError, then onCompletion, on the same connection.
            first.onError!!.accept(IOException("Connection reset"))
            first.onCompletion!!.run()
            delay(200)
            registry.isActive(userId) shouldBe true

            // Counted out once: closing the other tab brings the count to zero.
            second.onCompletion!!.run()
            registry.awaitInactive(userId)
        }
    }
}
