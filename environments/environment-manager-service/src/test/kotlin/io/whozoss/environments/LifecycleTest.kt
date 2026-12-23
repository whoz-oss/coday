package io.whozoss.environments

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class LifecycleTest {
    private val installation = UUID.randomUUID()
    private val alice = Principal(UUID.randomUUID(), UUID.randomUUID())
    private val bob = alice.copy(userId = UUID.randomUUID())
    private val first = EnvironmentKey(installation, "example", alice)
    private val second = first.copy(principal = bob)
    private val definition = EnvironmentDefinition(8080, "/status", idleWhenNull = "task", idleMinutes = 1)
    private val catalogue = mapOf("example" to definition)
    private val clock = object : Clock() {
        var now = Instant.EPOCH
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId): Clock = Clock.fixed(now, zone)
    }
    private val running = linkedSetOf<EnvironmentKey>()
    private var beforeStart: () -> Unit = {}
    private var state: (EnvironmentKey) -> ActivityState = { ActivityState.IDLE }
    private val backend = object : EnvironmentBackend {
        override fun runningKeys() = running.toSet()
        override fun ensureReady(key: EnvironmentKey) {
            beforeStart()
            running.add(key)
        }
        override fun activity(key: EnvironmentKey) = state(key)
        override fun stopKeepingVolume(key: EnvironmentKey, grace: Duration) {
            assertEquals(Duration.ofSeconds(30), grace)
            running.remove(key)
        }
    }
    private val manager = EnvironmentManager(installation, backend, clock, maxRunning = 2, maxPerUser = 1)

    @Test fun `one job per owner counts against HTTP quotas and releases on failure`() {
        val cmd = WorkspaceCommand("pwd", "/workspace", 2)
        val provider = object : ExecutionProvider {
            override fun execute(key: EnvironmentKey, command: WorkspaceCommand): WorkspaceOutput {
                assertEquals(first, key)
                assertFailsWith<CapacityExceeded> { manager.execute("example", alice, cmd, this) }
                assertFailsWith<CapacityExceeded> { manager.use("other", alice) {} }
                error("job failed")
            }
        }
        assertFailsWith<IllegalStateException> { manager.execute("example", alice, cmd, provider) }
        manager.use("other", alice) {}
        assertFailsWith<IllegalArgumentException> { WorkspaceCommand("pwd", "/workspace/../root", 1) }
        assertFailsWith<IllegalArgumentException> { WorkspaceCommand("pwd", "/workspace", 61) }
        assertFailsWith<IllegalArgumentException> { EnvironmentDefinition(port = null, capability = Capability.EXECUTION, httpBasePath = "/") }
    }

    @Test fun `recovered owners count toward both quotas without blocking reuse`() {
        running.add(first)
        manager.use("example", alice) { assertEquals(first, it) }
        assertFailsWith<CapacityExceeded> { manager.use("example", alice.copy(namespaceId = UUID.randomUUID())) {} }
        manager.use("example", bob) {}
        assertFailsWith<CapacityExceeded> { manager.use("example", alice.copy(userId = UUID.randomUUID())) {} }
        assertEquals(setOf(first, second), running.toSet())
    }

    @Test fun `reserve during concurrent startup and release on failure`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val single = EnvironmentManager(installation, backend, clock, maxRunning = 1)
        beforeStart = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            throw ReadinessTimeout()
        }
        try {
            val attempt = executor.submit { assertFailsWith<ReadinessTimeout> { single.use("example", alice) {} } }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFailsWith<CapacityExceeded> { single.use("example", bob) {} }
            release.countDown()
            attempt.get(5, TimeUnit.SECONDS)
            beforeStart = {}
            single.use("example", bob) {}
            assertEquals(setOf(second), running.toSet())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun `long jobs retain their owner until explicitly idle and restart reuses the same key`() {
        manager.use("example", alice) {}
        manager.use("example", bob) {}
        state = { if (it == first) ActivityState.BUSY else ActivityState.IDLE }
        repeat(5) {
            clock.now = clock.now.plusSeconds(61)
            manager.sweep(catalogue)
            assertEquals(setOf(first), running.toSet())
        }
        state = { ActivityState.IDLE }
        manager.sweep(catalogue)
        assertTrue(running.isEmpty())
        manager.use("example", alice) { assertEquals(first, it) }
        manager.sweep(catalogue)
        assertEquals(setOf(first), running.toSet())
    }

    @Test fun `fresh idle interval after recovery and no automatic stop by default`() {
        running.add(first)
        manager.sweep(catalogue)
        clock.now = clock.now.plusSeconds(59)
        manager.sweep(catalogue)
        assertTrue(first in running)
        clock.now = clock.now.plusSeconds(1)
        manager.sweep(mapOf("example" to definition.copy(idleMinutes = null)))
        assertTrue(first in running)
        manager.sweep(catalogue)
        assertTrue(running.isEmpty())
    }

    @Test fun `inflight requests and unknown activity block eviction independently`() {
        manager.use("example", alice) {
            manager.use("example", bob) {}
            clock.now = clock.now.plusSeconds(61)
            manager.sweep(catalogue)
            assertEquals(setOf(first), running.toSet())
        }
        running.add(second)
        manager.sweep(catalogue)
        clock.now = clock.now.plusSeconds(61)
        state = { if (it == first) error("probe failed") else ActivityState.IDLE }
        manager.sweep(catalogue)
        assertEquals(setOf(first), running.toSet())
        for (activity in listOf(ActivityState.UNKNOWN, ActivityState.BUSY)) {
            state = { activity }
            manager.sweep(catalogue)
            assertTrue(first in running)
        }
    }
}
