package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.WatchRules
import kotlin.math.log10

/**
 * Impact score, in code: volume (log scale) weighted by service criticality, novelty, a
 * regression after a fix, and the judge's criticality when there is one.
 */
object Ranker {
    fun impact(group: Candidate, rules: WatchRules): Double {
        val volume = log10(1.0 + group.count)
        val service = if (group.service?.lowercase() in rules.criticalServices.map { it.lowercase() }) 1.5 else 1.0
        val novelty = if (group.isNew) 1.3 else 1.0
        val regression = if (group.reopened) 1.5 else 1.0
        val judged = 0.5 + (group.criticality ?: 0.5)
        return volume * service * novelty * regression * judged
    }

    fun rank(groups: List<Candidate>, rules: WatchRules): List<Candidate> =
        groups.map { it.copy(impact = impact(it, rules)) }.sortedByDescending { it.impact }
}
