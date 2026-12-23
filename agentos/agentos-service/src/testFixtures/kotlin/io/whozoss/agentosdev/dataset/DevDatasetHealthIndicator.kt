package io.whozoss.agentosdev.dataset

import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator

/**
 * The dev dataset in `/management/health` (#2292), so that a stack is only ready once the dataset is applied: while it is
 * not, the health answers 503 and `dev-stack` keeps waiting; when it failed, 503 with the reason, and `dev-stack` stops
 * waiting and says so.
 *
 * - [DevDatasetOutcome.NotRun] -> `OUT_OF_SERVICE` (the dataset is applied on `ApplicationReadyEvent`, a moment after the
 *   web server accepts requests);
 * - [DevDatasetOutcome.Applied] -> `UP`;
 * - [DevDatasetOutcome.Failed] -> `DOWN`, the reason (exception classes and pieces, never a message) as detail.
 *
 * A bean of the same auto-configuration as the dataset, so it exists only when the dataset is on: a normal AgentOS has no
 * `devDataset` component in its health.
 */
class DevDatasetHealthIndicator(
    private val loader: DevDatasetLoader,
) : HealthIndicator {
    override fun health(): Health =
        when (val outcome = loader.outcome) {
            DevDatasetOutcome.NotRun -> Health.outOfService().withDetail("reason", "the dev dataset is not applied yet").build()
            DevDatasetOutcome.Applied -> Health.up().build()
            is DevDatasetOutcome.Failed -> Health.down().withDetail("reason", outcome.reason).build()
        }
}
