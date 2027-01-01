package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseConfigProperties
import io.whozoss.agentos.caseFlow.CaseLiveView
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceCaseInvalidationBroadcaster
import io.whozoss.agentos.namespace.NamespaceCaseInvalidationSseController
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateSseController
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.bufferedFrames
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What the four server-sent streams do when the person who opened one loses the right to read what it carries: at the
 * next heartbeat they send one closing `access-revoked` frame and end, and nothing follows it. The same goes for a case
 * or a namespace that has been deleted.
 *
 * Each test opens a stream with a short heartbeat, takes the access away (or deletes the entity) in the fakes the
 * [SseAccessGuard] reads, and waits for the closing frame. The frames are read from the emitter's buffer: no client is
 * attached to it in a unit test, so Spring keeps everything written, in order.
 */
class SseAccessRevocationSpec : StringSpec() {
    private val userId: UUID = UUID.randomUUID()
    private val namespaceId: UUID = UUID.randomUUID()
    private val heartbeatMs = 30L
    private val config = CaseConfigProperties(sseHeartbeatIntervalMs = heartbeatMs, globalEventsPollIntervalMs = 20L)
    private val user = User(metadata = EntityMetadata(id = userId), externalId = "reader")

    /** The world the guard reads: what the user reads, and which cases and namespaces still exist. */
    private class World(
        caseId: UUID,
        namespaceId: UUID,
        userId: UUID,
    ) {
        val caseReadable = AtomicBoolean(true)
        val namespaceReadable = AtomicBoolean(true)
        val caseExists = AtomicBoolean(true)
        val namespaceExists = AtomicBoolean(true)
        val userExists = AtomicBoolean(true)

        val permissions =
            mockk<PermissionService> {
                every { hasPermission(userId.toString(), EntityType.CASE, caseId.toString(), Action.READ) } answers { caseReadable.get() }
                every { hasPermission(userId.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } answers {
                    namespaceReadable.get()
                }
                every { readableIds(userId.toString(), EntityType.CASE, any()) } answers {
                    if (caseReadable.get()) thirdArg<Collection<String>>().toSet() else emptySet()
                }
            }
        val cases =
            mockk<CaseRepository> {
                every { findByIds(any<Collection<UUID>>(), any()) } answers {
                    if (caseExists.get()) firstArg<Collection<UUID>>().map { Case(metadata = EntityMetadata(id = it), namespaceId = namespaceId) } else emptyList()
                }
            }
        val namespaces =
            mockk<NamespaceRepository> {
                every { findByIds(any<Collection<UUID>>(), any()) } answers {
                    if (namespaceExists.get()) listOf(Namespace(metadata = EntityMetadata(id = namespaceId), name = "n")) else emptyList()
                }
            }
        val users =
            mockk<UserService> {
                every { findById(userId, any()) } answers { if (userExists.get()) User(metadata = EntityMetadata(id = userId), externalId = "reader") else null }
            }
        val guard = SseAccessGuard(permissions, cases, namespaces, users)
    }

    private suspend fun SseEmitter.frames(condition: (String) -> Boolean): String =
        withTimeout(3_000) {
            var text = bufferedFrames()
            while (!condition(text)) {
                delay(10)
                text = bufferedFrames()
            }
            text
        }

    /** Lets several heartbeats pass, then reads what was written: nothing may follow the closing frame. */
    private suspend fun SseEmitter.settled(): String {
        delay(heartbeatMs * 6)
        return bufferedFrames()
    }

    private fun liveView(caseId: UUID) =
        mockk<CaseLiveView> {
            every { id } returns caseId
            every { events } returns MutableSharedFlow<CaseEvent>()
            every { deliveryFailureCount } returns MutableStateFlow(0L)
        }

    private val controllers = mutableListOf<GlobalCaseEventSseController>()
    private val scopes = mutableListOf<CoroutineScope>()

    init {
        afterTest {
            controllers.forEach { it.shutdown() }
            controllers.clear()
            scopes.forEach { it.cancel() }
            scopes.clear()
        }

        // ---------------------------------------------------------------------------------------------
        // One case
        // ---------------------------------------------------------------------------------------------

        fun caseController(
            caseId: UUID,
            world: World,
        ): CaseEventSseController {
            val service =
                mockk<CaseService> {
                    every { findById(caseId, any()) } returns Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
                    every { findLiveView(caseId) } returns liveView(caseId)
                }
            val events = mockk<CaseEventService> { every { findByParent(caseId) } returns emptyList() }
            return CaseEventSseController(
                caseService = service,
                caseEventService = events,
                caseConfig = config,
                userService = mockk<UserService> { every { getCurrentUser() } returns user },
                accessGuard = world.guard,
            )
        }

        "a case stream ends with access-revoked once the membership is revoked, and sends nothing after" {
            val caseId = UUID.randomUUID()
            val world = World(caseId, namespaceId, userId)
            val emitter = caseController(caseId, world).streamEvents(caseId)
            emitter.frames { it.contains(":keep-alive") }

            world.caseReadable.set(false)

            val text = emitter.frames { it.contains("event:access-revoked") }
            text shouldContain "event:access-revoked"
            val after = emitter.settled()
            after shouldBe text
            after.substringAfter("event:access-revoked") shouldNotContain "keep-alive"
        }

        "a case stream ends with access-revoked once the case is deleted" {
            val caseId = UUID.randomUUID()
            val world = World(caseId, namespaceId, userId)
            val emitter = caseController(caseId, world).streamEvents(caseId)

            world.caseExists.set(false)

            emitter.frames { it.contains("event:access-revoked") }.substringAfter("event:access-revoked") shouldNotContain "keep-alive"
        }

        "a case stream of a user who keeps the right goes on with its keep-alive and is not revoked" {
            val caseId = UUID.randomUUID()
            val world = World(caseId, namespaceId, userId)
            val emitter = caseController(caseId, world).streamEvents(caseId)

            emitter.frames { Regex(":keep-alive").findAll(it).count() >= 3 } shouldNotContain "access-revoked"
        }

        "a case stream built without the guard or the user service checks nothing and keeps its keep-alive" {
            val caseId = UUID.randomUUID()
            val service =
                mockk<CaseService> {
                    every { findById(caseId, any()) } returns Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
                    every { findLiveView(caseId) } returns liveView(caseId)
                }
            val events = mockk<CaseEventService> { every { findByParent(caseId) } returns emptyList() }

            val emitter = CaseEventSseController(service, events, config).streamEvents(caseId)

            emitter.frames { Regex(":keep-alive").findAll(it).count() >= 2 } shouldNotContain "access-revoked"
        }

        "a case stream fails closed: a permission store that throws ends it" {
            val caseId = UUID.randomUUID()
            val world = World(caseId, namespaceId, userId)
            val emitter = caseController(caseId, world).streamEvents(caseId)
            emitter.frames { it.contains(":keep-alive") }

            every { world.permissions.hasPermission(any(), any(), any(), any()) } throws IllegalStateException("store down")

            emitter.frames { it.contains("event:access-revoked") }
        }

        // ---------------------------------------------------------------------------------------------
        // All the cases of a user
        // ---------------------------------------------------------------------------------------------

        fun globalController(
            caseId: UUID,
            world: World,
        ): GlobalCaseEventSseController {
            val concerning = listOf(Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId))
            val views = listOf(liveView(caseId))
            val caseService =
                mockk<CaseService> {
                    every { findConcerningUser(userId) } returns concerning
                    every { getAllLiveViews() } returns views
                }
            return GlobalCaseEventSseController(
                caseService = caseService,
                userService = mockk<UserService> { every { getCurrentUser() } returns user },
                caseConfig = config,
                activeCompanionSessionRegistry = ActiveCompanionSessionRegistry(),
                permissionService = world.permissions,
                caseListUpdateBroadcaster = NamespaceCaseListUpdateBroadcaster(),
                accessGuard = world.guard,
            ).also { controllers += it }
        }

        "the stream of all my cases ends with access-revoked once the user no longer exists" {
            val caseId = UUID.randomUUID()
            val world = World(caseId, namespaceId, userId)
            val emitter = globalController(caseId, world).streamMyEvents()
            emitter.frames { it.contains(":keep-alive") }

            world.userExists.set(false)

            val text = emitter.frames { it.contains("event:access-revoked") }
            emitter.settled() shouldBe text
        }

        "the stream of all my cases stops following a case that was deleted, and keeps going" {
            val caseId = UUID.randomUUID()
            val world = World(caseId, namespaceId, userId)
            val controller = globalController(caseId, world)
            val emitter = controller.streamMyEvents()
            emitter.frames { it.contains(":keep-alive") }

            world.caseExists.set(false)
            val before = emitter.settled()
            val later = emitter.frames { Regex(":keep-alive").findAll(it).count() > Regex(":keep-alive").findAll(before).count() }

            later shouldNotContain "access-revoked"
        }

        "the stream of all my cases does not follow a case that the user no longer reads, even with a relation on it" {
            val caseId = UUID.randomUUID()
            val world = World(caseId, namespaceId, userId)
            world.caseReadable.set(false)
            val flow = MutableSharedFlow<CaseEvent>(extraBufferCapacity = 8)
            val view =
                mockk<CaseLiveView> {
                    every { id } returns caseId
                    every { events } returns flow
                }
            val caseService =
                mockk<CaseService> {
                    every { findConcerningUser(userId) } returns listOf(Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId))
                    every { getAllLiveViews() } returns listOf(view)
                }
            val controller =
                GlobalCaseEventSseController(
                    caseService = caseService,
                    userService = mockk<UserService> { every { getCurrentUser() } returns user },
                    caseConfig = config,
                    activeCompanionSessionRegistry = ActiveCompanionSessionRegistry(),
                    permissionService = world.permissions,
                    caseListUpdateBroadcaster = NamespaceCaseListUpdateBroadcaster(),
                    accessGuard = world.guard,
                ).also { controllers += it }

            controller.streamMyEvents()
            delay(heartbeatMs * 6)

            flow.subscriptionCount.value shouldBe 0
        }

        // ---------------------------------------------------------------------------------------------
        // The case list of a namespace, and its invalidations
        // ---------------------------------------------------------------------------------------------

        "the case list stream of a namespace ends with access-revoked once the membership is revoked, and after a deletion" {
            listOf("membership", "deletion").forEach { how ->
                val world = World(UUID.randomUUID(), namespaceId, userId)
                val connections = CoroutineScope(Dispatchers.IO + SupervisorJob()).also { scopes += it }
                val emitter =
                    NamespaceCaseListUpdateSseController(
                        NamespaceCaseListUpdateBroadcaster(),
                        config,
                        connections,
                        mockk<UserService> { every { getCurrentUser() } returns user },
                        world.guard,
                    ).streamCaseListUpdates(namespaceId)
                emitter.frames { it.contains(":keep-alive") }

                when (how) {
                    "membership" -> world.namespaceReadable.set(false)
                    else -> world.namespaceExists.set(false)
                }

                val text = emitter.frames { it.contains("event:access-revoked") }
                emitter.settled() shouldBe text
            }
        }

        "the case invalidation stream of a namespace ends with access-revoked once the membership is revoked, and after a deletion" {
            listOf("membership", "deletion").forEach { how ->
                val world = World(UUID.randomUUID(), namespaceId, userId)
                val emitter =
                    NamespaceCaseInvalidationSseController(
                        NamespaceCaseInvalidationBroadcaster(),
                        config,
                        mockk<UserService> { every { getCurrentUser() } returns user },
                        world.guard,
                    ).streamCaseInvalidations(namespaceId)
                emitter.frames { it.contains(":keep-alive") }

                when (how) {
                    "membership" -> world.namespaceReadable.set(false)
                    else -> world.namespaceExists.set(false)
                }

                val text = emitter.frames { it.contains("event:access-revoked") }
                emitter.settled() shouldBe text
            }
        }

        "the namespace streams of a user who keeps the right go on and are not revoked" {
            val world = World(UUID.randomUUID(), namespaceId, userId)
            val emitter =
                NamespaceCaseInvalidationSseController(
                    NamespaceCaseInvalidationBroadcaster(),
                    config,
                    mockk<UserService> { every { getCurrentUser() } returns user },
                    world.guard,
                ).streamCaseInvalidations(namespaceId)

            emitter.frames { Regex(":keep-alive").findAll(it).count() >= 3 } shouldNotContain "access-revoked"
        }

        "the closing frame is named access-revoked and carries no business data" {
            SseAccessGuard.ACCESS_REVOKED_EVENT shouldBe "access-revoked"
            SseAccessGuard.NEUTRAL_PAYLOAD shouldBe "{}"
        }
    }
}
