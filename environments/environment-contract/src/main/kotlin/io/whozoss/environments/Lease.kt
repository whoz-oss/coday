package io.whozoss.environments

import java.net.URI
import java.util.UUID

/** Internal wire contract. User proof and gateway credential travel separately, never in URLs. */
data class Lease(val id: UUID, val origin: URI, val basePath: String, val ttlSeconds: Long)

object ControlApi {
    const val PATH = "/internal/v1/leases"
    const val EXECUTIONS = "/internal/v1/executions"
    const val MAX_COMMAND_BYTES = 32768
    const val MAX_RESULT_BYTES = 524288
    const val SERVICE_HEADER = "X-Environment-Service"
    const val TTL_SECONDS = 60L
}
