package io.whozoss.agentos.retention

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * Settings of the data retention purge: cases that nobody touched for a while are deleted for good, with everything
 * stored for them (see `agentos/docs/data-retention.md`).
 *
 * Bound from the `agentos.retention` prefix in application.yml. Override with environment variables:
 * - AGENTOS_RETENTION_ENABLED
 * - AGENTOS_RETENTION_CASE_MAX_AGE_DAYS
 * - AGENTOS_RETENTION_ONLY_PERSONAL_INTEGRATIONS
 * - AGENTOS_RETENTION_DRY_RUN
 * - AGENTOS_RETENTION_CRON (when the purge runs, a Spring cron expression in UTC; read by the job, not bound here)
 *
 * Off by default: nothing is ever purged unless an operator turns it on. The settings are read at startup.
 */
@ConfigurationProperties(prefix = "agentos.retention")
data class RetentionConfigProperties(
    /** Whether the daily purge runs at all. Defaults to false: no purge job exists in the application then. */
    val enabled: Boolean = false,
    /**
     * A top-level case, with its sub-cases, is purged when its last activity (the most recent event of the family, its
     * creation when it has none) is older than this many days. Required, and positive, when [enabled].
     */
    val caseMaxAgeDays: Int? = null,
    /**
     * Purge only the cases whose family used a personal integration, that is a credential of a user-scoped Auth Setting
     * ([io.whozoss.agentos.caseFlow.Case.usedPersonalIntegration]). Cases that never did are kept whatever their age.
     */
    val onlyPersonalIntegrations: Boolean = false,
    /** Count what would be purged and log the counts, but delete nothing. */
    val dryRun: Boolean = false,
) {
    init {
        // A bad value stops the startup instead of silently purging with another rule than the one that was asked for.
        require(!enabled || (caseMaxAgeDays != null && caseMaxAgeDays > 0)) {
            "agentos.retention.case-max-age-days must be a positive number of days when agentos.retention.enabled is true"
        }
    }

    /** [caseMaxAgeDays] as a duration. Only meaningful, and only read, when [enabled]. */
    val maxAge: Duration get() = Duration.ofDays(requireNotNull(caseMaxAgeDays).toLong())
}
