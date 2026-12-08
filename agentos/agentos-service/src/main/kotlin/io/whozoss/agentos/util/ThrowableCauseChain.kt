package io.whozoss.agentos.util

import java.util.Collections
import java.util.IdentityHashMap

/** Maximum number of throwables, root included, inspected when walking a [Throwable.cause] chain. */
internal const val MAX_CAUSE_DEPTH = 10

/**
 * This throwable followed by its causes, at most [maxDepth] throwables (root included).
 * Stops at the first null cause or at a throwable already yielded (by identity).
 */
internal fun Throwable.causeChain(maxDepth: Int = MAX_CAUSE_DEPTH): Sequence<Throwable> {
    require(maxDepth > 0) { "maxDepth must be positive" }
    return sequence {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = this@causeChain
        while (current != null && seen.add(current)) {
            yield(current)
            current = current.cause
        }
    }.take(maxDepth)
}
