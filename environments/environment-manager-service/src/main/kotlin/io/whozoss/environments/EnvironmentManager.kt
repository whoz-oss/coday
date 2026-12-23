package io.whozoss.environments

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal enum class ActivityState { IDLE, BUSY, UNKNOWN }
internal class CapacityExceeded : RuntimeException()
internal class ReadinessTimeout : RuntimeException()

internal interface EnvironmentBackend {
    fun runningKeys(): Set<EnvironmentKey>
    fun ensureReady(key: EnvironmentKey)
    fun activity(key: EnvironmentKey): ActivityState
    fun stopKeepingVolume(key: EnvironmentKey, grace: Duration)
}

/** One local manager. All transfers, including streams, must finish inside use. */
internal class EnvironmentManager(
    private val installation: UUID,
    private val backend: EnvironmentBackend,
    private val clock: Clock = Clock.systemUTC(),
    private val maxRunning: Int = 16,
    private val maxPerUser: Int = 4,
) {
    private class Slot {
        var active = 0
        var lastUse: Instant? = null
    }
    private val slots = ConcurrentHashMap<EnvironmentKey, Slot>()
    private val starting = mutableSetOf<EnvironmentKey>()

    /** Short-lived execution slots share the HTTP quota. Only one job can own a workspace at a time. */
    fun execute(profile: String, owner: Principal, command: WorkspaceCommand, provider: ExecutionProvider): WorkspaceOutput {
        val key = EnvironmentKey(installation, profile, owner)
        synchronized(starting) {
            val occupied = backend.runningKeys() + starting
            if (key in occupied || occupied.size >= maxRunning || occupied.count { it.principal.userId == owner.userId } >= maxPerUser) {
                throw CapacityExceeded()
            }
            starting.add(key)
        }
        try {
            log.info("Workspace execution started profile={} instance={}", profile, key.resource())
            return provider.execute(key, command).also {
                log.info("Workspace execution finished instance={} exit={} timeout={}", key.resource(), it.exitCode, it.timedOut)
            }
        } catch (e: Exception) {
            log.warn("Workspace execution failed profile={} instance={} reason={}", profile, key.resource(), e.javaClass.simpleName)
            throw e
        } finally {
            synchronized(starting) { starting.remove(key) }
        }
    }
    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)

    // Always acquire the key's slot before the admission lock. Never hold the global lock during startup.
    private fun admit(key: EnvironmentKey, slot: Slot) {
        val reuse = synchronized(starting) {
            val occupied = backend.runningKeys() + starting
            if (key !in occupied && (occupied.size >= maxRunning ||
                    occupied.count { it.principal.userId == key.principal.userId } >= maxPerUser)) {
                log.warn("Environment capacity reached for profile={}", key.profile)
                throw CapacityExceeded()
            }
            starting.add(key)
            key in occupied
        }
        try {
            backend.ensureReady(key)
            log.info("Environment ready profile={} instance={} action={}", key.profile, key.resource(), if (reuse) "reuse" else "start")
        } catch (e: Exception) {
            log.warn("Environment unavailable profile={} instance={} reason={}", key.profile, key.resource(), e.javaClass.simpleName)
            throw e
        } finally {
            // A failed readiness check can still leave a running instance. Reconcile on the next scan.
            slot.lastUse = clock.instant()
            synchronized(starting) { starting.remove(key) }
        }
    }

    /** On recovery, grant a full idle interval before any stop. No deletion or forced recovery. */
    fun sweep(catalogue: Map<String, EnvironmentDefinition>) {
        for (key in backend.runningKeys()) {
            if (key.installation != installation) continue
            val definition = catalogue[key.profile]
            if (definition == null) {
                log.warn("Unconfigured running environment {}; retained", key.resource())
                continue
            }
            val minutes = definition.idleMinutes ?: continue
            val slot = slots.computeIfAbsent(key) { Slot() }
            try {
                synchronized(slot) {
                    if (slot.lastUse == null) slot.lastUse = clock.instant()
                    if (stopIfIdle(key, Duration.ofMinutes(minutes), Duration.ofSeconds(definition.stopGraceSeconds))) {
                        log.info("Stopped idle environment {}; storage retained", key.resource())
                    }
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (e: Exception) {
                log.warn("Idle check failed for {} ({})", key.resource(), e.javaClass.simpleName)
            }
        }
    }

    fun <T> use(profile: String, principal: Principal, forward: (EnvironmentKey) -> T): T =
        reserve(profile, principal).use { forward(it.key) }

    class Reservation(val key: EnvironmentKey, private val release: () -> Unit) : AutoCloseable {
        private val closed = java.util.concurrent.atomic.AtomicBoolean()
        override fun close() {
            if (closed.compareAndSet(false, true)) release()
        }
    }

    fun reserve(profile: String, principal: Principal): Reservation {
        val key = EnvironmentKey(installation, profile, principal)
        val slot = slots.computeIfAbsent(key) { Slot() }
        synchronized(slot) {
            if (slot.active == 0) admit(key, slot)
            slot.active++
        }
        return Reservation(key) {
            synchronized(slot) {
                slot.active--
                slot.lastUse = clock.instant()
            }
        }
    }

    fun stopIfIdle(key: EnvironmentKey, minimumIdle: Duration, grace: Duration): Boolean {
        require(!minimumIdle.isNegative && grace.seconds in 1..35)
        val slot = slots[key] ?: return false
        synchronized(slot) {
            val last = slot.lastUse ?: return false
            if (slot.active != 0 || clock.instant().isBefore(last.plus(minimumIdle))) return false
            if (backend.activity(key) != ActivityState.IDLE) return false
            backend.stopKeepingVolume(key, grace)
            slot.lastUse = null
            return true
        }
    }
}
