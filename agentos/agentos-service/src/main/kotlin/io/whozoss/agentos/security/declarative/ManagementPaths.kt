package io.whozoss.agentos.security.declarative

/**
 * The URL space of the management endpoints (`management.endpoints.web.base-path`), shared by the authentication filter.
 *
 * `health` and `info` stay anonymous: the launcher, the orchestrator and the service registry probe them without an
 * identity. Every other path below [BASE_PATH] is restricted to a resolved super-admin. All the paths given here are the
 * decoded ones, as Spring MVC maps them.
 */
object ManagementPaths {
    const val BASE_PATH = "/management"

    private val ANONYMOUS_ENDPOINTS = listOf("health", "info")

    /** The discovery page and everything below it. Compared case-insensitively: a spelling MVC does not map is still refused. */
    fun isManagement(path: String): Boolean {
        val normalized = path.lowercase()
        return normalized == BASE_PATH || normalized.startsWith("$BASE_PATH/")
    }

    /** `health` and `info`, with their sub-paths (e.g. the health groups). The trailing slash keeps `healthy` out. */
    fun isAnonymous(path: String): Boolean =
        ANONYMOUS_ENDPOINTS.any { endpoint ->
            path == "$BASE_PATH/$endpoint" || path.startsWith("$BASE_PATH/$endpoint/")
        }

    fun isRestricted(path: String): Boolean = isManagement(path) && !isAnonymous(path)
}
