package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.WorkItem

/**
 * Extracts the [Footprint] of an item and compares two of them. Pure code, bounded, no LLM: the text read is the title and the first evidence
 * (a ticket's description) only, capped, and what comes out is a handful of file paths and component names.
 */
object Footprints {
    const val SUMMARY_MAX = 200
    private const val TEXT_MAX = 6000
    private const val MAX_ITEMS = 12

    /** A path or a file name with a known extension (dots allowed in the name: `shell.component.ts`), not glued to another word, a path or a URL. */
    private val FILE = Regex(
        """(?<![\w/.-])((?:[\w.-]+/)*[\w-]+(?:\.[\w-]+)*\.(?:kts|kt|java|tsx|ts|jsx|js|py|html|scss|css|sql|yaml|yml|json|gradle|md))\b""",
    )

    /** Files every change touches (a readme, a manifest, a build script): two items naming them do not conflict because of it. */
    private val SHARED_FILES = setOf(
        "readme.md", "package.json", "build.gradle.kts", "settings.gradle.kts", "tsconfig.json", "application.yml", "changelog.md",
    )

    /** A class-like name of a component: `ActionPlanner`, `SweepService`, `WatchDetailComponent`... */
    private val COMPONENT = Regex(
        """\b[A-Z][A-Za-z0-9]*(?:Service|Controller|Component|Planner|Handler|Repository|Adapter|Policy|Manager|Client|Module|Factory|Store)\b""",
    )

    fun of(item: WorkItem): Footprint {
        val text = buildString {
            item.title?.let { appendLine(it) }
            item.samples.take(3).forEach { appendLine(it.message.take(2000)) }
        }.take(TEXT_MAX)
        val files = FILE.findAll(text).map { it.groupValues[1].removePrefix("./") }
            .filter { it.substringAfterLast('/').lowercase() !in SHARED_FILES }
            .distinct().take(MAX_ITEMS).toList()
        // Component names only: a directory is far too coarse in a monorepo (every item would "overlap").
        val modules = COMPONENT.findAll(text).map { it.value }.distinctBy { it.lowercase() }.take(MAX_ITEMS).toList()
        return Footprint(modules, files, summaryOf(item, text))
    }

    private fun summaryOf(item: WorkItem, text: String): String {
        val base = item.title?.takeIf { it.isNotBlank() } ?: text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        return base.replace(Regex("^\\[[^\\]]*\\]\\s*"), "").replace(Regex("\\s+"), " ").trim().take(SUMMARY_MAX)
    }

    /** The files of [a] that [b] also names (a bare name matches the same name under any directory). */
    fun sharedFiles(a: Footprint, b: Footprint): List<String> =
        a.files.filter { fa -> b.files.any { fb -> sameFile(fa, fb) } }

    /** The modules both name, ignoring the case. */
    fun sharedModules(a: Footprint, b: Footprint): List<String> =
        a.modules.filter { ma -> b.modules.any { it.equals(ma, ignoreCase = true) } }

    private fun sameFile(a: String, b: String): Boolean {
        val x = a.lowercase()
        val y = b.lowercase()
        return x == y || x.endsWith("/$y") || y.endsWith("/$x")
    }
}

/**
 * The rules of the sequencing, shared by the planner (which only reads them) and [RunSequencingService] (which decides and stores them): which
 * items count as blockers, when an item is held, how an item is named for a human.
 */
object RunSequencing {
    /** A blocker in one of these statuses has not merged yet. */
    val ACTIVE = setOf(
        IncidentStatus.DETECTED, IncidentStatus.TICKETED, IncidentStatus.FIXING, IncidentStatus.IN_REVIEW,
        IncidentStatus.BLOCKED, IncidentStatus.NEEDS_INFO,
    )

    /** A blocker in one of these statuses has merged (the pull request is merged, or the ticket is done in its source). */
    val MERGED = setOf(IncidentStatus.RESOLVED, IncidentStatus.DONE)

    const val BLOCKED_PREFIX = "blocked-"
    const val OVERLAP_PREFIX = "overlap-"

    /** The name of an item for a human: its Jira key, the number of its GitHub issue (`#42`), else its external key, else a short id. */
    fun keyOf(item: WorkItem): String = when {
        item.sourceKind == SourceKind.GITHUB_ISSUES && item.externalKey != null -> "#" + item.externalKey.substringAfterLast('#')
        else -> item.jiraKey ?: item.externalKey ?: item.id.take(8)
    }

    /** Whether [token] (an id, a Jira key, `#42`, `GH-42`...) designates [item]. */
    fun matches(item: WorkItem, token: String): Boolean {
        val t = token.trim()
        if (t.isEmpty()) return false
        val alias = if (item.sourceKind == SourceKind.GITHUB_ISSUES) item.externalKey?.substringAfterLast('#')?.let { "GH-$it" } else null
        return item.id == t || listOfNotNull(item.jiraKey, item.externalKey, keyOf(item), alias).any { it.equals(t, ignoreCase = true) }
    }

    /** What the item is ready for, in the planner's own terms: a CODE item of a watch in mode FIX that waits to start its Factory workflow. */
    fun readyForWorkflow(item: WorkItem): Boolean =
        item.critical && item.category == IncidentCategory.CODE && !item.sourceKind.alertOnly && item.workflowId == null &&
            item.status in setOf(IncidentStatus.DETECTED, IncidentStatus.TICKETED) &&
            item.attributes[Readiness.ASSIGNMENT_HOLD] != true

    /** The items [state] waits for that are in [all] (the ids first, then the keys), never [self]. */
    fun blockersOf(state: RunSequencingState, all: List<WorkItem>, self: WorkItem): List<WorkItem> {
        val byId = state.waitForIds.mapNotNull { id -> all.firstOrNull { it.id == id } }
        val byKey = state.waitForKeys.flatMap { key -> all.filter { matches(it, key) } }
        return (byId + byKey).filter { it.id != self.id }.distinctBy { it.id }
    }

    /** Whether [item] waits, directly or through others, for [target]: the only way to make a deadlock. */
    fun waitsFor(item: WorkItem, target: WorkItem, all: List<WorkItem>, seen: MutableSet<String> = mutableSetOf()): Boolean {
        if (!seen.add(item.id)) return false
        val state = RunSequencingState.of(item.attributes) ?: return false
        return blockersOf(state, all, item).any { it.id == target.id || waitsFor(it, target, all, seen) }
    }

    fun keys(items: List<WorkItem>): String = items.joinToString(", ") { keyOf(it) }

    /** What the sequencing says about starting [item] now. [note] is the planner's note when it is held. */
    data class Gate(
        val held: Boolean,
        val note: String? = null,
        val blockers: List<WorkItem> = emptyList(),
        val failed: List<WorkItem> = emptyList(),
    )

    /**
     * The one rule: an item is held while a question of the supervisor waits for the user, and while any blocker has not merged. A blocker that
     * is RESOLVED or DONE is merged; a failed one keeps the item held (the user decides, see [RunSequencingService]); one that was muted, closed
     * otherwise, or is no longer tracked will never merge and no longer holds anything.
     */
    fun gate(item: WorkItem, all: List<WorkItem>): Gate {
        val state = RunSequencingState.of(item.attributes) ?: return Gate(false)
        val key = keyOf(item)
        state.question?.takeIf { it.open }?.let { return Gate(true, "waiting for user answer on ${it.id}") }
        if (state.awaitingSupervisorOrder) {
            return Gate(true, "sequenced: $key awaiting supervisor ordering (multiple ready items arrived together)")
        }
        val blockers = blockersOf(state, all, item)
        val failed = blockers.filter { it.status == IncidentStatus.FAILED }
        val active = blockers.filter { it.status in ACTIVE }
        return when {
            failed.isNotEmpty() -> Gate(true, "sequenced: $key held, ${keys(failed)} failed (the user decides)", blockers, failed)
            active.isNotEmpty() -> Gate(true, "sequenced: $key waits for ${keys(active)} to merge", active)
            else -> Gate(false, blockers = blockers)
        }
    }
}

/** What a user can tell the supervisor in one line, without any agent. */
sealed interface SequencingCommand {
    /** `run ABC-2 after ABC-1`: [target] waits for the [blockers] to merge. */
    data class After(val target: String, val blockers: List<String>) : SequencingCommand

    /** `unblock ABC-2`: [target] runs at the next sweep whatever it waited for. */
    data class Unblock(val target: String) : SequencingCommand
}

object SequencingCommands {
    private const val TOKEN = "(?:[A-Za-z][A-Za-z0-9_]*-\\d+|#\\d+)"
    private val TOKEN_RE = Regex(TOKEN)
    private val AFTER = Regex(
        "\\b(?:run|start|sequence|hold|queue|delay)\\s+($TOKEN)\\s+(?:after|behind|until|once|when)\\s+($TOKEN(?:\\s*(?:,|and|&)\\s*$TOKEN)*)",
        RegexOption.IGNORE_CASE,
    )
    private val UNBLOCK = Regex(
        "\\b(?:unblock|release|unhold)\\s+($TOKEN)|\\brun\\s+($TOKEN)\\s+(?:now|anyway|in parallel|right away)",
        RegexOption.IGNORE_CASE,
    )

    fun parse(text: String): SequencingCommand? {
        AFTER.find(text)?.let { m ->
            val blockers = TOKEN_RE.findAll(m.groupValues[2]).map { it.value.uppercase() }.distinct().toList()
            return SequencingCommand.After(m.groupValues[1].uppercase(), blockers)
        }
        UNBLOCK.find(text)?.let { m ->
            val target = m.groupValues[1].ifEmpty { m.groupValues[2] }
            return SequencingCommand.Unblock(target.uppercase())
        }
        return null
    }
}
