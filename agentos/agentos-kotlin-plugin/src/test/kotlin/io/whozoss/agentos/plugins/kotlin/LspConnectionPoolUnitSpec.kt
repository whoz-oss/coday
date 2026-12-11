package io.whozoss.agentos.plugins.kotlin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.measureTimeMillis

private const val HOME = "/home/test"
private val userInstall = Path.of("$HOME/kotlin-lsp/server/bin/intellij-server")
private val customBinary = Path.of("/opt/lsp/intellij-server")
private val otherBinary = Path.of("/opt/other/intellij-server")
private val project = Path.of("/project")
private val otherProject = Path.of("/other-project")
private val oneHourAndASecond = TimeUnit.HOURS.toMillis(1) + 1_000

private fun liveConnection(): LanguageServerConnection =
    mockk<LanguageServerConnection>().also { connection ->
        every { connection.isAlive() } returns true
        every { connection.close() } returns Unit
    }

/** A pool whose servers are stubs, that records which binary and system path each connection used. */
private class RecordingPool {
    val started = mutableListOf<Path>()
    val systemPaths = mutableListOf<Path>()
    val connections = mutableListOf<LanguageServerConnection>()
    var now = 0L

    /** The value of the binary environment variable seen by the resolver, null when unset. */
    val binaryFromEnvironment = AtomicReference<String?>(null)

    val pool =
        LspConnectionPool(
            resolver =
                KotlinLspBinaryResolver(
                    env = { name -> binaryFromEnvironment.get().takeIf { name == ENV_SERVER_BINARY } },
                    userHome = HOME,
                    isExecutable = { true },
                ),
            userHome = HOME,
            clock = { now },
            connect = { serverBinary, _, systemPath ->
                started.add(serverBinary)
                systemPaths.add(systemPath)
                liveConnection().also { connections.add(it) }
            },
        )
}

class LspConnectionPoolUnitSpec :
    StringSpec({
        "the binary named by the integration is the one started, before the environment variable" {
            // given
            val recording = RecordingPool()
            recording.binaryFromEnvironment.set("$otherBinary")

            // when
            recording.pool.obtain(root = project, serverBinary = "$customBinary")

            // then
            recording.started shouldContainExactly listOf(customBinary)
        }

        "two integrations on the same project with different binaries have a server each" {
            // given
            val recording = RecordingPool()

            // when
            recording.pool.obtain(root = project, serverBinary = "$customBinary")
            recording.pool.obtain(root = project, serverBinary = "$otherBinary")

            // then
            recording.started shouldContainExactly listOf(customBinary, otherBinary)
            recording.systemPaths.distinct().size shouldBe 2
        }

        "a project asked twice with the same integration binary shares one server" {
            // given
            val recording = RecordingPool()

            // when
            val first = recording.pool.obtain(root = project, serverBinary = "$customBinary")
            val second = recording.pool.obtain(root = project, serverBinary = "$customBinary")

            // then
            recording.started.size shouldBe 1
            (first === second) shouldBe true
        }

        "the binary named by the environment variable is the one started" {
            // given
            val recording = RecordingPool()
            recording.binaryFromEnvironment.set("$customBinary")

            // when
            recording.pool.obtain(root = project)

            // then
            recording.started shouldContainExactly listOf(customBinary)
        }

        "without an environment variable the user install is started" {
            // given
            val recording = RecordingPool()

            // when
            recording.pool.obtain(root = project)

            // then
            recording.started shouldContainExactly listOf(userInstall)
        }

        "a project asked twice shares one server" {
            // given
            val recording = RecordingPool()

            // when
            val first = recording.pool.obtain(root = project)
            val second = recording.pool.obtain(root = project)

            // then
            recording.started.size shouldBe 1
            (first === second) shouldBe true
        }

        "two binaries on the same project do not share a system path, which has one server" {
            // given
            val recording = RecordingPool()
            recording.binaryFromEnvironment.set("$customBinary")
            recording.pool.obtain(root = project)

            // when
            recording.binaryFromEnvironment.set("$otherBinary")
            recording.pool.obtain(root = project)

            // then
            recording.started shouldContainExactly listOf(customBinary, otherBinary)
            recording.systemPaths.distinct().size shouldBe 2
        }

        "the system path of a binary and a project is stable and under the user directory, outside the project" {
            // given
            val first = RecordingPool()
            val second = RecordingPool()

            // when
            first.pool.obtain(root = project)
            second.pool.obtain(root = project)

            // then
            first.systemPaths shouldContainExactly second.systemPaths
            first.systemPaths.single().startsWith(Path.of(HOME, ".coday", "agentos", "kotlin-lsp")) shouldBe true
            first.systemPaths.single().startsWith(project) shouldBe false
        }

        "a connection whose server is gone is replaced on the next call" {
            // given
            val recording = RecordingPool()
            val first = recording.pool.obtain(root = project)
            every { first.isAlive() } returns false

            // when
            val second = recording.pool.obtain(root = project)

            // then
            (second !== first) shouldBe true
            recording.started.size shouldBe 2
            verify { first.close() }
        }

        "a connection unused for more than an hour is hung up when another project is asked" {
            // given
            val recording = RecordingPool()
            val idle = recording.pool.obtain(root = project)
            recording.now += oneHourAndASecond

            // when
            recording.pool.obtain(root = otherProject)

            // then
            verify { idle.close() }
        }

        "a released project is connected again when it is asked for once more" {
            // given
            val recording = RecordingPool()
            val idle = recording.pool.obtain(root = project)
            recording.now += oneHourAndASecond
            recording.pool.obtain(root = otherProject)

            // when
            val again = recording.pool.obtain(root = project)

            // then
            (again !== idle) shouldBe true
            recording.started.size shouldBe 3
        }

        "a connection used again within the hour is kept, and the clock restarts from that use" {
            // given
            val recording = RecordingPool()
            val kept = recording.pool.obtain(root = project)
            recording.now += TimeUnit.MINUTES.toMillis(50)
            recording.pool.obtain(root = project)
            recording.now += TimeUnit.MINUTES.toMillis(50)

            // when
            recording.pool.obtain(root = otherProject)

            // then
            verify(exactly = 0) { kept.close() }
            recording.pool.obtain(root = project) shouldBe kept
        }

        "the connection that is asked for is never the one released as idle" {
            // given
            val recording = RecordingPool()
            val first = recording.pool.obtain(root = project)
            recording.now += oneHourAndASecond

            // when
            val again = recording.pool.obtain(root = project)

            // then
            again shouldBe first
            again shouldNotBe null
            verify(exactly = 0) { first.close() }
        }

        "closing the pool hangs up from every server" {
            // given
            val recording = RecordingPool()
            recording.pool.obtain(root = project)
            recording.pool.obtain(root = otherProject)

            // when
            recording.pool.closeAll()

            // then
            recording.connections.forEach { connection -> verify { connection.close() } }
        }

        "a project whose server is starting does not delay another project" {
            // given: the server of the first project is blocked in its start until the latch opens
            val release = CountDownLatch(1)
            val startedBlocking = CountDownLatch(1)
            val pool =
                LspConnectionPool(
                    resolver = KotlinLspBinaryResolver(env = { null }, userHome = HOME, isExecutable = { true }),
                    userHome = HOME,
                    connect = { _, projectUri, _ ->
                        if (projectUri.contains("cold")) {
                            startedBlocking.countDown()
                            release.await(30, TimeUnit.SECONDS)
                        }
                        liveConnection()
                    },
                )
            val cold = Thread { pool.obtain(root = Path.of("/cold")) }.also { it.start() }
            startedBlocking.await(5, TimeUnit.SECONDS) shouldBe true

            // when: another project is asked while the first one is still starting
            val elapsed = measureTimeMillis { pool.obtain(root = Path.of("/warm")) }

            // then
            elapsed shouldBeLessThan 2_000L
            cold.isAlive shouldBe true
            release.countDown()
            cold.join(5_000)
        }

        "two calls on the same cold project start its server once" {
            // given
            val release = CountDownLatch(1)
            val startedBlocking = CountDownLatch(1)
            val starts = AtomicInteger()
            val pool =
                LspConnectionPool(
                    resolver = KotlinLspBinaryResolver(env = { null }, userHome = HOME, isExecutable = { true }),
                    userHome = HOME,
                    connect = { _, _, _ ->
                        starts.incrementAndGet()
                        startedBlocking.countDown()
                        release.await(30, TimeUnit.SECONDS)
                        liveConnection()
                    },
                )
            val results = CopyOnWriteArrayList<LanguageServerConnection>()
            val first = Thread { results.add(pool.obtain(root = project)) }.also { it.start() }
            startedBlocking.await(5, TimeUnit.SECONDS) shouldBe true
            val second = Thread { results.add(pool.obtain(root = project)) }.also { it.start() }

            // when
            release.countDown()
            first.join(5_000)
            second.join(5_000)

            // then
            starts.get() shouldBe 1
            results.size shouldBe 2
            (results[0] === results[1]) shouldBe true
        }

        "closing the pool does not wait for a server that is starting, and hangs up from the others" {
            // given
            val release = CountDownLatch(1)
            val startedBlocking = CountDownLatch(1)
            val warm = AtomicReference<LanguageServerConnection>()
            val pool =
                LspConnectionPool(
                    resolver = KotlinLspBinaryResolver(env = { null }, userHome = HOME, isExecutable = { true }),
                    userHome = HOME,
                    connect = { _, projectUri, _ ->
                        if (projectUri.contains("cold")) {
                            startedBlocking.countDown()
                            release.await(30, TimeUnit.SECONDS)
                        }
                        liveConnection().also { if (projectUri.contains("warm")) warm.set(it) }
                    },
                )
            pool.obtain(root = Path.of("/warm"))
            val cold = Thread { pool.obtain(root = Path.of("/cold")) }.also { it.start() }
            startedBlocking.await(5, TimeUnit.SECONDS) shouldBe true

            // when
            val elapsed = measureTimeMillis { pool.closeAll() }

            // then
            elapsed shouldBeLessThan 3_000L
            verify { warm.get().close() }
            release.countDown()
            cold.join(5_000)
        }
    })
