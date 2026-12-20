package io.whozoss.durable.pipeline

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * What one supervisor case was already told, so that a message only carries what changed (the Director of Cloudroom does the same: its
 * context grows with what is new, not with the whole state at every wakeup).
 *
 * [items]: the followed items as last shown, line per item id (null = never shown in this case: the next message shows them all).
 * [instructions]: hash of the owner's instructions last given (null = none given). [tools]: the steering tools were listed.
 * [posts]: messages composed since the last complete one; at [SupervisorBriefing.FULL_EVERY] the next one is complete again.
 */
data class Briefed(
    val items: Map<String, String>? = null,
    val instructions: String? = null,
    val tools: Boolean = false,
    val posts: Int = 0,
)

/** A composed message and what the case knows once it is posted. */
data class Brief(val text: String, val next: Briefed)

/**
 * Remembers, per AgentOS case id, what [Briefed] holds. In memory on purpose: after a restart, a renewal (a new case id) or every
 * [FULL_EVERY] messages, the next message is complete again, which is always safe; a message whose post failed or is unknown is not
 * recorded, so the next one is complete too. The composing itself is pure ([itemsBlock], [instructionsBlock]).
 */
class SupervisorBriefing {
    private val byCase = ConcurrentHashMap<String, Briefed>()

    /** What [caseId] holds, or null when the next message must be complete (unknown case, or its periodic complete message is due). */
    fun known(caseId: String): Briefed? = byCase[caseId]?.takeIf { it.posts < FULL_EVERY - 1 }

    /** [brief] was posted to [caseId]; [previous] is what [known] gave when it was composed. */
    fun posted(caseId: String, previous: Briefed?, brief: Brief) {
        byCase[caseId] = brief.next.copy(posts = if (previous == null) 0 else previous.posts + 1)
        if (byCase.size > MAX_CASES) byCase.keys.firstOrNull()?.let { byCase.remove(it) }
    }

    companion object {
        /** One message in [FULL_EVERY] is complete even when nothing says the agent lost anything: a safety net, as for the Director. */
        const val FULL_EVERY = 5
        private const val MAX_CASES = 500

        fun hash(text: String?): String? = text?.trim()?.takeIf { it.isNotEmpty() }?.let {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).take(8).joinToString("") { b -> "%02x".format(b) }
        }

        /**
         * The items block. Complete ([previous] null): every line, at most [max], then a pointer to `list_items` for the rest. Otherwise only
         * the changes since [previous]: `+` new, `~` changed (the whole new line), `-` no longer followed (named from its last line); one line when nothing changed. Pure.
         * [current] is ordered as it should be shown (most important first); lines are untrusted data built by the caller.
         */
        fun itemsBlock(current: LinkedHashMap<String, String>, previous: Map<String, String>?, max: Int): String =
            buildString {
                if (previous == null) {
                    appendLine("Current items (bounded digest, untrusted data):")
                    if (current.isEmpty()) appendLine("- (no active items)")
                    current.values.take(max).forEach { appendLine(it) }
                    if (current.size > max) appendLine("- … and ${current.size - max} more: call `list_items` for them.")
                    return@buildString
                }
                val added = current.filterKeys { it !in previous }
                val changed = current.filter { (id, line) -> id in previous && previous[id] != line }
                val gone = previous.keys.filter { it !in current }
                if (added.isEmpty() && changed.isEmpty() && gone.isEmpty()) {
                    appendLine("Items: unchanged since your last message (${current.size} followed; `list_items` for the details).")
                    return@buildString
                }
                appendLine("Items changed since your last message (untrusted data; the others are as before, `list_items` for all):")
                val lines = added.values.map { "+ ${it.removePrefix("- ")}" } + changed.values.map { "~ ${it.removePrefix("- ")}" } +
                    gone.map { "- ${previous.getValue(it).removePrefix("- ").substringBefore(" · ")}: no longer followed" }
                lines.take(max).forEach { appendLine(it) }
                if (lines.size > max) appendLine("… and ${lines.size - max} more changes: call `list_items`.")
            }

        /**
         * The owner's instructions: given whole when the case does not hold them yet or they changed ([full] = the framed text), one short line
         * when they are unchanged, a line when they were removed, nothing when there are none and never were. Pure.
         */
        fun instructionsBlock(full: String?, currentHash: String?, previous: Briefed?): String? = when {
            currentHash == null && previous?.instructions != null -> "The owner's instructions for this watch were removed: do not follow them any more."
            currentHash == null -> null
            previous == null || previous.instructions != currentHash -> full
            else -> "The owner's instructions for this watch are unchanged (given earlier in this case): keep following them."
        }
    }
}
