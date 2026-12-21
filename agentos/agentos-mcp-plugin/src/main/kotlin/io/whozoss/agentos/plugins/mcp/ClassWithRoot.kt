package io.whozoss.agentos.plugins.mcp

/**
 * `Top` or `Top <- Root` for [this]: the class of the exception and, when it differs, the class of its root cause (an
 * `McpConnectionException <- TimeoutException` says more than either alone). Class names only, never a message: safe above
 * DEBUG (AGENTOS.md, Log volume, rule 8).
 *
 * The same rule exists in agentos-service (`Throwable.safeDescription`); the plugin cannot depend on the service, and the SDK
 * is a published contract that this log helper does not belong to, so each module keeps its own few lines.
 */
internal fun Throwable.classWithRoot(): String {
    val top = this::class.simpleName ?: "Throwable"
    var root: Throwable = this
    var depth = 0
    while (root.cause != null && root.cause !== root && depth < MAX_CAUSE_DEPTH) {
        root = root.cause!!
        depth++
    }
    val rootName = root::class.simpleName
    return if (root !== this && rootName != null && rootName != top) "$top <- $rootName" else top
}

private const val MAX_CAUSE_DEPTH = 10
