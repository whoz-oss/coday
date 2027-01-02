package io.whozoss.agentos.retention

import io.whozoss.agentos.logging.errorSafe
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs [CaseRetentionPurge] once a day, on one instance only ([RetentionSlotClaim]).
 *
 * The default schedule is 03:30 UTC (`agentos.retention.cron`, a Spring cron expression in UTC). The purge runs on a
 * thread of its own: a large backlog can take minutes, and Spring's single scheduler thread also drives the other
 * periodic jobs. A day missed because the service was down is not caught up: the next day's run covers everything that
 * is then old enough.
 *
 * It is a bean only with `agentos.retention.enabled=true`.
 */
@Component
@ConditionalOnProperty(prefix = "agentos.retention", name = ["enabled"], havingValue = "true")
class CaseRetentionJob(
    private val properties: RetentionConfigProperties,
    private val purge: CaseRetentionPurge,
    neo4jClient: Neo4jClient,
    private val clock: Clock,
) {
    private val claim = RetentionSlotClaim(neo4jClient)
    private val running = AtomicBoolean(false)
    private val executor =
        Executors.newSingleThreadExecutor { task -> Thread(task, "retention-purge").apply { isDaemon = true } }

    @PostConstruct
    fun logStartup() {
        logger.info {
            "[Retention] enabled: caseMaxAgeDays=${properties.caseMaxAgeDays} " +
                "onlyPersonalIntegrations=${properties.onlyPersonalIntegrations} dryRun=${properties.dryRun}"
        }
    }

    @Scheduled(cron = "\${agentos.retention.cron:0 30 3 * * *}", zone = "UTC")
    fun scheduledRun() {
        // A run that is still going when the next is due is left to finish; the next slot is then already claimed.
        if (running.compareAndSet(false, true)) {
            executor.execute {
                try {
                    runOnce()
                } catch (e: Exception) {
                    // The next day's run has to happen whatever this one did.
                    logger.errorSafe(e) { "[Retention] run failed" }
                } finally {
                    running.set(false)
                }
            }
        }
    }

    /** Claims today's slot and, when it is won, purges. Returns the report, or null when another instance owns the day. */
    fun runOnce(): RetentionReport? {
        val now = clock.instant()
        val slot = LocalDate.ofInstant(now, ZoneOffset.UTC).toString()
        return when {
            claim.claim(slot) -> purge.purge(now)
            else -> {
                logger.debug { "[Retention] slot $slot belongs to another instance" }
                null
            }
        }
    }

    @PreDestroy
    fun shutdown() {
        // Interrupts a purge in progress: it stops between two cases, what it removed stays removed.
        executor.shutdownNow()
    }

    private companion object : KLogging()
}
