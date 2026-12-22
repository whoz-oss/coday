package io.whozoss.agentos.git

import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/** Coordinates work on a work environment and the admission of the runs of its cases on this single AgentOS instance. */
object WorkspaceLifecycleLocks {
    private class EnvironmentLock {
        val lock = ReentrantLock()
        val waiting = ConcurrentHashMap<UUID, () -> Unit>()

        fun notifyAvailable() {
            if (!lock.isLocked) {
                waiting.entries.toList().forEach { (id, callback) ->
                    if (waiting.remove(id, callback)) callback()
                }
            }
        }
    }

    private val namespaces = ConcurrentHashMap<UUID, ReentrantLock>()
    private val locks = ConcurrentHashMap<UUID, EnvironmentLock>()

    private fun environment(id: UUID) = locks.computeIfAbsent(id) { EnvironmentLock() }

    /**
     * Serialize a settings save with the allocation that freezes those settings. These sections
     * only inspect configuration and record intent; clone, fetch and setup run elsewhere.
     * Case creation is transactional, so a binding must be committed (or rolled back) before a
     * competing settings update can inspect it. Spring's imperative transaction completes on
     * this same thread; its completion callback releases the lock after persistence is visible.
     */
    fun <T> withNamespace(
        namespaceId: UUID,
        action: () -> T,
    ): T {
        val lock = namespaces.computeIfAbsent(namespaceId) { ReentrantLock() }
        lock.lock()
        var transactionReleasesLock = false
        try {
            if (TransactionSynchronizationManager.isActualTransactionActive() &&
                TransactionSynchronizationManager.isSynchronizationActive()
            ) {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun afterCompletion(status: Int) {
                            lock.unlock()
                        }
                    },
                )
                transactionReleasesLock = true
            }
            return action()
        } finally {
            if (!transactionReleasesLock) lock.unlock()
        }
    }

    /** Whether the current thread holds [namespaceId]'s lock, taken through [withNamespace]. */
    fun holdsNamespace(namespaceId: UUID): Boolean = namespaces[namespaceId]?.isHeldByCurrentThread == true

    fun <T> withEnvironment(
        environmentId: UUID,
        action: () -> T,
    ): T {
        val environment = environment(environmentId)
        environment.lock.lock()
        return try {
            action()
        } finally {
            environment.lock.unlock()
            environment.notifyAvailable()
        }
    }

    /** Request threads never wait for preparation, cleanup or another file mutation. */
    fun <T> tryWithEnvironment(
        environmentId: UUID,
        onBusy: () -> T,
        action: () -> T,
    ): T {
        val environment = environment(environmentId)
        if (!environment.lock.tryLock()) return onBusy()
        return try {
            action()
        } finally {
            environment.lock.unlock()
            environment.notifyAvailable()
        }
    }

    /**
     * Call [callback] once the environment's lock is free, including a short status publication.
     * Registering after an unlock is handled too. The callback only schedules a fresh admission
     * attempt, which rechecks the waiting turn; nothing is replayed after a restart.
     */
    fun whenAvailable(
        environmentId: UUID,
        caseId: UUID,
        callback: () -> Unit,
    ) {
        val environment = environment(environmentId)
        environment.waiting[caseId] = callback
        environment.notifyAvailable()
    }
}
