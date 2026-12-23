package io.whozoss.agentos.plugins.mcp

import mu.KLogging
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val EVICTION_PERIOD_MINUTES = 1L
private const val MAX_POOL_SIZE = 200
private const val FINGERPRINT_ALGORITHM = "HmacSHA256"
private const val FINGERPRINT_KEY_BYTES = 32
private const val FINGERPRINT_SEPARATOR = "\u0000"

/**
 * Plugin-internal pool of live [StdioMcpConnection] instances.
 *
 * Responsibilities:
 * - Share a single child process across all agent runs that use the same MCP server config **and** the same
 *   injected credential variables (the secret of a bound Auth Setting, see [acquire]).
 * - Evict connections that have been idle longer than [McpServerConfig.idleTimeoutMinutes].
 * - Enforce a hard cap of [MAX_POOL_SIZE] simultaneous connections.
 * - Health-check connections before returning them (restart if the process died).
 *
 * Lifecycle:
 * - [start] is called once by [McpPlugin.start].
 * - [shutdown] is called once by [McpPlugin.stop].
 *
 * Thread safety: all mutable state is guarded by [ConcurrentHashMap] and
 * [synchronized] blocks on individual [PooledConnection] entries.
 */
class McpConnectionPool(
    private val connectionFactory: (McpServerConfig, String) -> PooledMcpConnection = { config, hash ->
        StdioMcpConnection(config, hash).also { it.connect() }
    },
) {
    private val pool = ConcurrentHashMap<String, PoolEntry>()
    private lateinit var evictionExecutor: ScheduledExecutorService

    /**
     * Key of the fingerprint of injected credential variables. Random per pool instance and never leaves it, so the
     * fingerprint cannot be used to guess a secret offline; it only tells two sets of variables apart.
     */
    private val fingerprintKey =
        SecretKeySpec(ByteArray(FINGERPRINT_KEY_BYTES).also { SecureRandom().nextBytes(it) }, FINGERPRINT_ALGORITHM)

    /** [configHash] is the non-secret hash of the config, the only identifier that may be logged. */
    private data class PoolEntry(
        val connection: PooledMcpConnection,
        val config: McpServerConfig,
        val configHash: String,
    )

    fun start() {
        evictionExecutor =
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "mcp-pool-eviction").also { it.isDaemon = true }
            }
        evictionExecutor.scheduleAtFixedRate(
            ::evictIdleConnections,
            EVICTION_PERIOD_MINUTES,
            EVICTION_PERIOD_MINUTES,
            TimeUnit.MINUTES,
        )
        logger.info { "[McpPool] Started (max=$MAX_POOL_SIZE, eviction every ${EVICTION_PERIOD_MINUTES}m)" }
    }

    fun shutdown() {
        logger.info { "[McpPool] Shutting down (${pool.size} connection(s))" }
        evictionExecutor.shutdownNow()
        pool.values.forEach { it.connection.close() }
        pool.clear()
        logger.info { "[McpPool] Shutdown complete" }
    }

    /**
     * Returns a healthy [StdioMcpConnection] for [config], creating one if needed.
     *
     * Uses [ConcurrentHashMap.compute] to ensure the check-then-create sequence is atomic:
     * only one thread will ever create a connection for a given pool key, even under
     * concurrent calls.
     *
     * If an existing pooled connection for the same pool key is found but its
     * process has died, it is replaced with a fresh connection transparently.
     *
     * @param credentialEnv Variables carrying the secret of a bound Auth Setting, added to the process environment
     *   over [McpServerConfig.env]. They are part of what identifies a process: a process started with one
     *   credential is never handed to a run resolving another one. Empty (the default) keeps the key of the config
     *   alone. Neither the values nor their fingerprint are logged or exposed.
     * @throws McpConnectionException if a new connection cannot be established.
     * @throws IllegalStateException if the pool is at capacity.
     */
    fun acquire(
        config: McpServerConfig,
        credentialEnv: Map<String, String> = emptyMap(),
    ): PooledMcpConnection {
        val configHash = config.configHash()
        val key = if (credentialEnv.isEmpty()) configHash else "$configHash:${fingerprint(credentialEnv)}"
        val effectiveConfig = if (credentialEnv.isEmpty()) config else config.copy(env = config.env + credentialEnv)
        val credential = if (credentialEnv.isEmpty()) "no" else "yes"

        pool.compute(key) { _, existing ->
            when {
                existing != null && existing.connection.isAlive() -> {
                    logger.debug { "[McpPool] Reusing connection ${configHash.take(8)} (credential=$credential) for '${config.label}'" }
                    existing
                }

                existing != null -> {
                    logger.warn { "[McpPool] Connection ${configHash.take(8)} (credential=$credential) is dead, reconnecting" }
                    existing.connection.close()
                    PoolEntry(createConnection(effectiveConfig, configHash, credential), effectiveConfig, configHash)
                }

                else -> {
                    check(pool.size < MAX_POOL_SIZE) {
                        "[McpPool] Pool capacity reached ($MAX_POOL_SIZE). Cannot create new connection for '${config.label}'."
                    }
                    val currentSize = pool.size + 1
                    if (currentSize > MAX_POOL_SIZE * 0.8) {
                        logger.warn { "[McpPool] Pool capacity warning: $currentSize/$MAX_POOL_SIZE connections" }
                    }
                    PoolEntry(createConnection(effectiveConfig, configHash, credential), effectiveConfig, configHash)
                }
            }
        }

        // compute() guarantees the entry exists after a non-null return
        return pool[key]?.connection
            ?: error("[McpPool] Internal error: connection for ${configHash.take(8)} not found after compute")
    }

    /** HMAC of the variables sorted by name, so that the same variables give the same fingerprint. */
    private fun fingerprint(credentialEnv: Map<String, String>): String {
        val mac = Mac.getInstance(FINGERPRINT_ALGORITHM).apply { init(fingerprintKey) }
        val material =
            credentialEnv.entries.sortedBy { it.key }.joinToString(FINGERPRINT_SEPARATOR) { "${it.key}=${it.value}" }
        return mac.doFinal(material.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun createConnection(
        config: McpServerConfig,
        configHash: String,
        credential: String,
    ): PooledMcpConnection {
        val connection = connectionFactory(config, configHash)
        logger.info {
            "[McpPool] New connection ${configHash.take(8)} (credential=$credential) for '${config.label}' (pool size=${pool.size + 1})"
        }
        return connection
    }

    internal fun evictIdleConnections() {
        val now = Instant.now()
        logger.debug { "[McpPool] Eviction scan at $now (pool size=${pool.size})" }
        val toEvict =
            pool.entries.filter { (_, pooled) ->
                val idleSeconds =
                    java.time.Duration
                        .between(pooled.connection.lastUsed, now)
                        .toSeconds()
                val threshold = pooled.config.idleTimeoutMinutes * 60
                logger.trace { "[McpPool] Connection ${pooled.configHash.take(8)}: idle ${idleSeconds}s / threshold ${threshold}s" }
                idleSeconds > threshold
            }
        toEvict.forEach { (key, pooled) ->
            logger.debug { "[McpPool] Evicting idle connection ${pooled.configHash.take(8)} for '${pooled.config.command}'" }
            pool.remove(key)
            pooled.connection.close()
        }
        if (toEvict.isNotEmpty()) {
            logger.info { "[McpPool] Evicted ${toEvict.size} idle connection(s), pool size=${pool.size}" }
        }
    }

    companion object : KLogging()
}
