package io.whozoss.environments

import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class EnvironmentManagerTest {
    private val alice = Principal(UUID.randomUUID(), UUID.randomUUID())
    private var state = ActivityState.UNKNOWN
    private var starts = 0
    private val stops = mutableListOf<EnvironmentKey>()
    private val manager = EnvironmentManager(UUID.randomUUID(), object : EnvironmentBackend {
        override fun runningKeys() = emptySet<EnvironmentKey>()
        override fun ensureReady(key: EnvironmentKey) { starts++ }
        override fun activity(key: EnvironmentKey) = state
        override fun stopKeepingVolume(key: EnvironmentKey, grace: Duration) {
            assertEquals(Duration.ofSeconds(30), grace)
            stops.add(key)
        }
    })
    private fun stop(key: EnvironmentKey) = manager.stopIfIdle(key, Duration.ZERO, Duration.ofSeconds(30))

    @Test fun `isolate namespace user and profile`() {
        val key = manager.use("one", alice) { it }
        assertEquals(key, manager.use("one", alice) { it })
        assertNotEquals(key, manager.use("two", alice) { it })
        assertNotEquals(key, manager.use("one", alice.copy(userId = UUID.randomUUID())) { it })
        assertNotEquals(key, manager.use("one", alice.copy(namespaceId = UUID.randomUUID())) { it })
    }

    @Test fun `only explicitly idle services allow stop`() {
        val key = manager.use("one", alice) { it }
        assertFalse(stop(key))
        state = ActivityState.BUSY
        assertFalse(stop(key))
        state = ActivityState.IDLE
        assertFalse(manager.stopIfIdle(key, Duration.ofDays(1), Duration.ofSeconds(30)))
        assertTrue(stop(key))
        assertFalse(stop(key))
        assertEquals(listOf(key), stops)
    }

    @Test fun `overlapping requests share startup and prevent idle stop`() {
        state = ActivityState.IDLE
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val first = executor.submit<EnvironmentKey> {
                manager.use("one", alice) { key ->
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    key
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = manager.use("one", alice) { it }
            assertFalse(stop(second))
            release.countDown()
            assertEquals(second, first.get(5, TimeUnit.SECONDS))
            assertEquals(1, starts)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
}
