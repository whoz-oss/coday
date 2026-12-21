package io.whozoss.agentos.plugins.kotlin

import mu.KLogging
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * The connections of this service to the language servers: one server per (binary + project) pair, found or started
 * on first use.
 *
 * A server is never started when the tools are built (that happens on every agent resolution), only when a tool
 * runs. It is shared: if another process, e.g. a second AgentOS, already runs the server of that pair, this one joins
 * it instead of starting another, which its lock would refuse (see [LspServerHost]). A connection whose server died is
 * replaced on the next call.
 *
 * Servers are not owned by the service and are never stopped by it: each stops by itself when nobody has been connected
 * for [LspServerHost.IDLE_TIMEOUT]. For that to happen a connection nobody uses must be let go, which is done for the
 * ones unused for [IDLE_RELEASE_MILLIS], whenever a call reaches the pool.
 *
 * Locking is per server (one [Slot] per binary + project pair): a call that starts a server holds only the slot of that
 * pair, for at most about a minute, so a cold project never delays the tools of another one. No lock is held while the
 * binary is resolved, and [releaseIdle] and [closeAll] never wait for a server that is starting.
 *
 * @param clock the current time in milliseconds, replaceable to test the release of idle connections
 * @param connect how a server is found or started and connected to, replaceable so that the pool and the tools are
 *   testable without a real server
 */
internal class LspConnectionPool(
    private val resolver: KotlinLspBinaryResolver = KotlinLspBinaryResolver(),
    private val userHome: String = System.getProperty("user.home"),
    private val clock: () -> Long = System::currentTimeMillis,
    private val connect: (serverBinary: Path, projectUri: String, systemPath: Path) -> LanguageServerConnection =
        { serverBinary, projectUri, systemPath ->
            LspConnection(
                endpoint = LspServerHost(serverBinary = serverBinary, systemPath = systemPath).obtain(),
                projectUri = projectUri,
            )
        },
) {
    /**
     * The connection of one (binary + project) pair. [lock] guards the liveness check and the connection of this pair
     * only, and is held while its server starts. A slot is never removed from the pool, so that two callers of one pair
     * cannot end up on two slots; a released connection leaves it empty.
     */
    private class Slot(
        initialLastUsed: Long,
    ) {
        val lock = ReentrantLock()

        /** Read and written under [lock], except by the idle release, which only takes the lock without waiting. */
        var connection: LanguageServerConnection? = null

        @Volatile
        var lastUsed: Long = initialLastUsed
    }

    private val slots = ConcurrentHashMap<String, Slot>()

    /**
     * The live connection to the server of the project at [root], made if there is none.
     *
     * Only the call that has to start the server of this project waits for it; the other projects are not held.
     *
     * @param root the project directory, as a real path
     * @param serverBinary the `serverBinary` of the integration, null to fall back on the environment and the user install
     * @throws IllegalStateException when the binary is not found or the server does not start
     * @throws InterruptedException when the caller is interrupted while it waits for the start of this project's server
     */
    fun obtain(
        root: Path,
        serverBinary: String? = null,
    ): LanguageServerConnection {
        val binary = resolver.resolve(configured = serverBinary)
        val projectUri = root.toUri().toString()
        val key = "$binary:$projectUri"
        val now = clock()
        releaseIdle(now = now, keeping = key)
        val slot = slots.computeIfAbsent(key) { Slot(initialLastUsed = now) }
        slot.lock.lockInterruptibly()
        return try {
            connectedSlot(slot = slot, key = key, binary = binary, projectUri = projectUri, now = now)
        } finally {
            slot.lock.unlock()
        }
    }

    /** The live connection of [slot], connected again when there is none or its server is gone. The lock of [slot] is held. */
    private fun connectedSlot(
        slot: Slot,
        key: String,
        binary: Path,
        projectUri: String,
        now: Long,
    ): LanguageServerConnection {
        val existing = slot.connection
        val connection =
            when {
                existing != null && existing.isAlive() -> {
                    existing
                }

                else -> {
                    existing?.let { dead ->
                        logger.warn { "Kotlin LSP server is gone, connecting again: $key" }
                        slot.connection = null
                        runCatching { dead.close() }
                    }
                    connect(binary, projectUri, systemPathOf(key = key)).also { slot.connection = it }
                }
            }
        slot.lastUsed = now
        return connection
    }

    /**
     * Hangs up from every server. The servers keep running until their idle timeout: they are shared.
     *
     * A server that is starting is waited for [CLOSE_WAIT_MILLIS] at most: a start that is longer is left alone (and
     * logged), so that closing never blocks on a cold project. Its connection is then dropped by the idle release, or
     * with the JVM.
     */
    fun closeAll() {
        slots.forEach { (key, slot) ->
            when {
                slot.lock.tryLock(CLOSE_WAIT_MILLIS, TimeUnit.MILLISECONDS) -> {
                    try {
                        hangUp(slot = slot, onFailure = { logger.warn { "Error closing Kotlin LSP connection: ${it.message}" } })
                    } finally {
                        slot.lock.unlock()
                    }
                }

                else -> {
                    logger.warn { "Kotlin LSP server is still starting, not hung up from: $key" }
                }
            }
        }
    }

    /**
     * Lets go of the connections unused for [IDLE_RELEASE_MILLIS], so that their server can reach its idle timeout.
     * A slot whose lock is taken is in use or starting: it is not idle, and is skipped without waiting.
     */
    private fun releaseIdle(
        now: Long,
        keeping: String,
    ) {
        slots.entries
            .filter { (key, slot) -> key != keeping && now - slot.lastUsed > IDLE_RELEASE_MILLIS }
            .forEach { (key, slot) ->
                if (slot.lock.tryLock()) {
                    try {
                        if (slot.connection != null) {
                            logger.info { "Kotlin LSP connection unused for an hour, hanging up: $key" }
                            hangUp(slot = slot, onFailure = {})
                        }
                    } finally {
                        slot.lock.unlock()
                    }
                }
            }
    }

    /** Closes and forgets the connection of [slot], whose lock the caller holds. */
    private fun hangUp(
        slot: Slot,
        onFailure: (Throwable) -> Unit,
    ) {
        slot.connection?.let { connection -> runCatching { connection.close() }.onFailure(onFailure) }
        slot.connection = null
    }

    /**
     * Where the server of [key] (binary + project) keeps its lock, config and log: outside the project, which may be
     * a Git worktree an agent writes in, and stable, so that the server is found again. The binary is part of it: a
     * system path has one server, and two binaries would otherwise fight over it.
     */
    private fun systemPathOf(key: String): Path = Path.of(userHome, ".coday", "agentos", "kotlin-lsp", fingerprintOf(text = key))

    private fun fingerprintOf(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { "%02x".format(it) }
            .take(FINGERPRINT_LENGTH)

    companion object : KLogging() {
        private const val FINGERPRINT_LENGTH = 16
        private const val CLOSE_WAIT_MILLIS = 500L

        /** A connection unused for this long is let go: the idle timeout of the server then starts to run. */
        val IDLE_RELEASE_MILLIS: Long = TimeUnit.HOURS.toMillis(1)

        /**
         * The pool of the running service. It is hung up by [KotlinPlugin] when the plugin stops, and with the JVM through
         * the shutdown hook the plugin registers while it runs: no hook is registered here, at class loading, since a
         * hook would keep the class loader of the plugin alive after it was stopped.
         */
        val SHARED: LspConnectionPool = LspConnectionPool()
    }
}
