package io.whozoss.agentos.retention

import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseErasure
import io.whozoss.agentos.caseFlow.CaseErasureStore
import io.whozoss.agentos.caseFlow.CaseHardDeleter
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.caseFlow.RootCursor
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/**
 * What one run of [CaseRetentionPurge] found. Counts only: a run never reports what a case said.
 *
 * Every top-level case old enough to be looked at is [scanned], and ends up in exactly one of [kept], [active],
 * [failed], or is [eligible]. An eligible family is then [erased], [deferred], or (in a dry run, or when somebody else
 * removed it meanwhile) neither.
 */
data class RetentionReport(
    val dryRun: Boolean,
    val scanned: Int = 0,
    /** Too recent (an event or a creation within the age), or left alone by the personal-integrations filter. */
    val kept: Int = 0,
    /** Selected, but a run is in progress in this process: left alone until a later run. */
    val active: Int = 0,
    /** Selected for the purge. In a dry run, the number of families that would be purged. */
    val eligible: Int = 0,
    val erased: Int = 0,
    /** A worktree could not be released, or an execution was still stopping: nothing was erased, a later run tries again. */
    val deferred: Int = 0,
    val failed: Int = 0,
)

/**
 * The retention purge: hard-deletes, through [CaseHardDeleter], the top-level cases whose **last activity** is older than
 * [RetentionConfigProperties.caseMaxAgeDays], together with their sub-cases.
 *
 * The last activity of a family is its most recent event (messages, tool calls, status changes: any event), or the
 * creation of its most recent case when nothing happened since. Renaming a case, a generated summary or a Git
 * observation never count, so that the purge cannot be postponed by what the system writes on its own. A family that has
 * a run in progress in this process is never touched.
 *
 * With [RetentionConfigProperties.onlyPersonalIntegrations], only the families in which a case used a credential of a
 * user-scoped Auth Setting are purged. With [RetentionConfigProperties.dryRun], nothing is deleted: the report says how
 * many families would have been.
 *
 * Only ids and counts are logged. One case failing never stops the others, and a run is idempotent: what one could not
 * finish, the next one does.
 *
 * It is a bean only with `agentos.retention.enabled=true`.
 */
@Service
@ConditionalOnProperty(prefix = "agentos.retention", name = ["enabled"], havingValue = "true")
class CaseRetentionPurge(
    private val properties: RetentionConfigProperties,
    private val store: CaseErasureStore,
    private val caseRepository: CaseRepository,
    private val caseService: CaseService,
    private val hardDeleter: CaseHardDeleter,
) {
    private enum class Decision { KEPT, ACTIVE, ELIGIBLE }

    /**
     * Runs the purge as of [now]. Stops early, without error, when the thread is interrupted (a shutdown). Top-level cases
     * are read [pageSize] at a time: only a test has a reason to change it.
     */
    fun purge(
        now: Instant,
        pageSize: Int = PAGE_SIZE,
    ): RetentionReport {
        val cutoff = now.minus(properties.maxAge)
        var report = RetentionReport(dryRun = properties.dryRun)
        var cursor: RootCursor? = null
        var more = true
        while (more && !Thread.currentThread().isInterrupted) {
            val page = store.rootsCreatedBefore(cutoff, cursor, pageSize)
            for (root in page) {
                if (!Thread.currentThread().isInterrupted) report = examine(root, cutoff, report)
            }
            cursor = page.lastOrNull()?.let { RootCursor(it.metadata.created, it.id) }
            more = page.size == pageSize
        }
        logger.info {
            "[Retention] ${if (report.dryRun) "dry run" else "run"} done: scanned=${report.scanned} kept=${report.kept} " +
                "active=${report.active} eligible=${report.eligible} erased=${report.erased} " +
                "deferred=${report.deferred} failed=${report.failed}"
        }
        return report
    }

    private fun examine(
        root: Case,
        cutoff: Instant,
        before: RetentionReport,
    ): RetentionReport {
        val scanned = before.copy(scanned = before.scanned + 1)
        return try {
            val family = listOf(root.id) + store.descendantsOf(root.id)
            val members = caseRepository.findByIds(family, withRemoved = true)
            when (decide(root, family, members, cutoff)) {
                Decision.KEPT -> scanned.copy(kept = scanned.kept + 1)
                Decision.ACTIVE -> scanned.copy(active = scanned.active + 1)
                Decision.ELIGIBLE -> erase(root, scanned.copy(eligible = scanned.eligible + 1))
            }
        } catch (e: Exception) {
            // The cause can echo what was stored: warnSafe keeps it at DEBUG. The id is enough to find the case again.
            logger.warnSafe(e) { "[Retention] case ${root.id} could not be purged" }
            scanned.copy(failed = scanned.failed + 1)
        }
    }

    private fun decide(
        root: Case,
        family: List<UUID>,
        members: List<Case>,
        cutoff: Instant,
    ): Decision {
        val lastEvent = store.latestEventAt(family) ?: root.metadata.created
        val lastCreation = members.maxOfOrNull { it.metadata.created } ?: root.metadata.created
        return when {
            !maxOf(lastEvent, lastCreation).isBefore(cutoff) -> Decision.KEPT
            properties.onlyPersonalIntegrations && members.none { it.usedPersonalIntegration } -> Decision.KEPT
            caseService.hasRunningExecutions(family) -> Decision.ACTIVE
            else -> Decision.ELIGIBLE
        }
    }

    private fun erase(
        root: Case,
        report: RetentionReport,
    ): RetentionReport =
        when {
            properties.dryRun -> report
            else ->
                when (hardDeleter.hardDelete(root.id).outcome) {
                    CaseErasure.Outcome.ERASED -> report.copy(erased = report.erased + 1)
                    CaseErasure.Outcome.DEFERRED -> report.copy(deferred = report.deferred + 1)
                    // Removed by someone else since the page was read: nothing left to do.
                    CaseErasure.Outcome.ABSENT -> report
                }
        }

    private companion object : KLogging() {
        const val PAGE_SIZE = 100
    }
}
