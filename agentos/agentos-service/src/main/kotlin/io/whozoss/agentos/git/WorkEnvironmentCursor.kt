package io.whozoss.agentos.git

import java.time.Instant
import java.util.UUID

/** Immutable position in an environment sweep, independent of the continued existence of its row. */
data class WorkEnvironmentCursor(
    val created: Instant,
    val id: UUID,
) {
    companion object {
        fun after(environment: WorkEnvironment): WorkEnvironmentCursor = WorkEnvironmentCursor(environment.metadata.created, environment.id)
    }
}
