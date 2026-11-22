package io.whozoss.durable.factory

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.factoryNamespaceId
import io.whozoss.durable.pipeline.FactoryRunState
import io.whozoss.durable.pipeline.Scrubber
import org.springframework.stereotype.Component

/**
 * What the architect is given about one failed execution: numbered lines (E1, E2...) it can cite, already scrubbed and bounded.
 * [factsRead] / [readFailures] tell the caller whether Factory could be read at all; [complete] is false as soon as a read failed or a bound cut
 * something, and is shown to the architect AND in the Slack summary (a cause is never presented as established on an incomplete picture).
 */
data class FailureEvidence(
    val text: String,
    val ids: List<String>,
    val complete: Boolean,
    val notes: List<String>,
    val factsRead: Int,
    val readFailures: Int,
)

/**
 * Gathers the evidence of a failed Factory execution with READ-ONLY calls on the configured Factory (never an address taken from data):
 * the failed fragments of a parent Run, then for at most `durable.diagnosis.max-evidence-workflows` workflows their failed attempts, active
 * blockers and audited evidence facts. Everything is untrusted text (step outputs, titles, log excerpts): scrubbed of secrets, bounded per line
 * and in total, and cleaned of the characters that could close the fence it is shown in.
 */
@Component
class FailureEvidenceCollector(
    properties: DurableProperties,
    private val factory: FactorySupervision,
    private val scopes: FactoryScopes,
) {
    private val maxWorkflows = properties.diagnosis.maxEvidenceWorkflows.coerceIn(1, 10)

    fun collect(watch: Watch, item: WorkItem): FailureEvidence {
        val a = item.attributes
        // The namespace of THIS execution (a watch of several workstreams has items of several namespaces), else the one of the watch (an item stored
        // before the scope existed). It is read only if the watch may still read it: the owner's access is checked again here, never assumed.
        val ns = a["namespace"]?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: watch.factoryNamespaceId
        if (!scopes.permits(watch, ns)) {
            val note = "the Factory namespace of this execution is not readable by the owner of the watch (any more): nothing was read from Factory"
            val head = "Execution: ${a[FactoryRunState.KIND] ?: "workflow"} ${a[FactoryRunState.FACTORY_ID] ?: item.externalKey.orEmpty()}"
            return FailureEvidence(Lines().also { it.header(head) }.text(), emptyList(), complete = false, notes = listOf(note), factsRead = 0, readFailures = 1)
        }
        val kind = a[FactoryRunState.KIND]?.toString() ?: "workflow"
        val id = a[FactoryRunState.FACTORY_ID]?.toString() ?: item.externalKey.orEmpty()
        val lines = Lines()
        val ids = mutableListOf<String>()
        val notes = mutableListOf<String>()
        var facts = 0
        var failures = 0

        fun fact(text: String) {
            val n = ids.size + 1
            if (lines.add("E$n $text")) {
                ids += "E$n"
                facts++
            } else if ("evidence is cut" !in notes) {
                notes += "evidence is cut at ${Lines.MAX_TOTAL} characters"
            }
        }

        fun note(text: String) {
            failures++
            notes += text.take(200)
        }

        // What the watch itself saw when it first met the failure: always present, even when Factory cannot be read again.
        lines.header(
            "Execution: $kind $id" + (a[FactoryRunState.TYPE]?.let { " (type $it)" }.orEmpty()) +
                (item.title?.takeIf { it.isNotBlank() }?.let { ", title: $it" }.orEmpty()),
        )
        a[FactoryRunState.FAILURE_NOTE]?.toString()?.takeIf { it.isNotBlank() }?.let { lines.header("First failure note: $it") }

        val workflowIds: List<String> = if (kind == "run") {
            try {
                val run = factory.getRun(ns, id)
                val failed = run.fragments.filter { it.status.equals("failed", true) }
                run.fragments.forEach { f -> fact("fragment ${f.fragmentId} (${f.flowType}) status ${f.status}") }
                failed.map { it.fragmentId }.take(maxWorkflows).also {
                    if (failed.size > it.size) notes += "${failed.size - it.size} failed fragment(s) not read"
                }
            } catch (e: FactoryReadException) {
                note("the run could not be read: ${e.message}")
                emptyList()
            }
        } else {
            listOf(id)
        }

        for (wf in workflowIds) {
            try {
                val attempts = factory.attempts(ns, wf)
                if (attempts.truncated) notes += "attempts of $wf are cut by Factory"
                attempts.items.filter { it.status.equals("failed", true) || it.status.equals("indeterminate", true) || it.status.equals("interrupted", true) }
                    .sortedByDescending { it.attemptNumber }.take(MAX_PER_KIND)
                    .forEach { fact("workflow $wf step ${it.stepId} attempt ${it.attemptNumber} status ${it.status}" + (it.failureCode?.let { c -> " code $c" }.orEmpty())) }
            } catch (e: FactoryReadException) {
                note("the attempts of $wf could not be read: ${e.message}")
            }
            try {
                val blockers = factory.blockers(ns, wf)
                if (blockers.truncated) notes += "blockers of $wf are cut by Factory"
                blockers.items.take(MAX_PER_KIND).forEach { fact("workflow $wf blocker ${it.code}" + (it.stepId?.let { s -> " step $s" }.orEmpty()) + (it.message?.let { m -> ": $m" }.orEmpty())) }
            } catch (e: FactoryReadException) {
                note("the blockers of $wf could not be read: ${e.message}")
            }
            try {
                val evidence = factory.evidence(ns, wf)
                if (evidence.truncated) notes += "evidence of $wf is cut"
                // What did not pass first: it is what explains a failure.
                evidence.items.sortedBy { it.outcome.orEmpty().lowercase() in PASSED }.take(MAX_PER_KIND).forEach {
                    fact(
                        "workflow $wf evidence ${it.kind}" + (it.stepId?.let { s -> " step $s" }.orEmpty()) +
                            (it.outcome?.let { o -> " outcome $o" }.orEmpty()) + (it.facts?.let { f -> ": $f" }.orEmpty()),
                    )
                }
            } catch (e: FactoryReadException) {
                note("the evidence of $wf could not be read: ${e.message}")
            }
        }
        if (facts == 0 && failures == 0) notes += "Factory returned no failed attempt, blocker or evidence for this execution"

        val complete = failures == 0 && notes.none { "cut" in it || "not read" in it }
        return FailureEvidence(lines.text(), ids, complete, notes.take(8), facts, failures)
    }

    /** Lines kept clean (scrubbed, one line, fence-safe) and bounded, in order, until the total is reached. */
    private class Lines {
        private val kept = mutableListOf<String>()
        private var size = 0

        fun header(raw: String) {
            kept += clean(raw)
        }

        /** False when the line does not fit any more (it is dropped, the following ones are too). */
        fun add(raw: String): Boolean {
            val line = clean(raw)
            if (size + line.length + 1 > MAX_TOTAL) return false
            kept += line
            size += line.length + 1
            return true
        }

        fun text() = kept.joinToString("\n")

        private fun clean(raw: String): String =
            Scrubber.scrub(raw).replace("```", "'''").replace(Regex("[\\r\\n\\t]+"), " ").take(MAX_LINE)

        companion object {
            const val MAX_TOTAL = 12_000
            const val MAX_LINE = 1_700
        }
    }

    private companion object {
        const val MAX_PER_KIND = 8
        val PASSED = setOf("pass", "passed", "success", "succeeded", "ok")
    }
}
