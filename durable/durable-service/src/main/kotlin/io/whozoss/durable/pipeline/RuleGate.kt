package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.WatchRules

/**
 * Deterministic gate, applied before the judge: only groups that pass these rules cost a judge
 * call. Returns the kept groups and, for the dropped ones, why.
 */
object RuleGate {
    data class Result(val kept: List<LogGroup>, val dropped: List<Pair<LogGroup, String>>)

    fun apply(groups: List<LogGroup>, rules: WatchRules): Result {
        val ignore = rules.ignorePatterns.mapNotNull { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() }
        val statuses = rules.statuses.map { it.lowercase() }.toSet()
        val critical = rules.criticalServices.map { it.lowercase() }.toSet()
        val kept = mutableListOf<LogGroup>()
        val dropped = mutableListOf<Pair<LogGroup, String>>()
        for (group in groups) {
            val service = group.service?.lowercase()
            val reason = when {
                statuses.isNotEmpty() && group.status?.lowercase() !in statuses -> "status ${group.status}"
                ignore.any { it.containsMatchIn(group.pattern) } -> "ignored pattern"
                group.count < rules.minOccurrences && service !in critical ->
                    "${group.count} < ${rules.minOccurrences} occurrences"
                else -> null
            }
            if (reason == null) kept += group else dropped += group to reason
        }
        return Result(kept, dropped)
    }
}
