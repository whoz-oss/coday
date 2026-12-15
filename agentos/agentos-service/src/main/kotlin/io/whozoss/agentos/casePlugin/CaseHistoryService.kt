package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.summaryText
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import mu.KLogging
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.UUID

/**
 * A period of time, both bounds inclusive, a null bound being open. What `ListCases` and `SearchCases` filter the
 * last activity of a case on.
 */
data class CasePeriod(
    val from: Instant? = null,
    val to: Instant? = null,
) {
    fun contains(instant: Instant): Boolean = (from == null || instant >= from) && (to == null || instant <= to)

    /** The period as the tools tell it to the agent. */
    fun describe(): String =
        when {
            from == null && to == null -> "all time"
            to == null -> "since $from"
            from == null -> "until $to"
            else -> "from $from to $to"
        }

    companion object {
        const val MAX_SINCE_DAYS = 3650

        /**
         * The period the arguments of a tool describe: [sinceDays] (1 to [MAX_SINCE_DAYS], counted back from [now]) or
         * [from], and [to]. A date (`yyyy-MM-dd`, UTC) means the start of that day for [from] and the end of that day
         * for [to]; an ISO instant is taken as it is. No argument gives all time.
         *
         * @throws IllegalArgumentException with a message fit for the agent when the arguments are not valid
         */
        fun parse(
            sinceDays: Int?,
            from: String?,
            to: String?,
            now: Instant,
        ): CasePeriod {
            val fromText = from?.trim()?.takeIf { it.isNotEmpty() }
            val toText = to?.trim()?.takeIf { it.isNotEmpty() }
            require(sinceDays == null || fromText == null) { "Give sinceDays or from, not both." }
            require(sinceDays == null || sinceDays in 1..MAX_SINCE_DAYS) {
                "sinceDays must be between 1 and $MAX_SINCE_DAYS, got $sinceDays."
            }
            val start =
                when {
                    sinceDays != null -> now.minusSeconds(sinceDays * SECONDS_PER_DAY)
                    else -> fromText?.let { parseBound("from", it, endOfDay = false) }
                }
            val end = toText?.let { parseBound("to", it, endOfDay = true) }
            require(start == null || end == null || start <= end) { "The period is empty: from is after to." }
            return CasePeriod(start, end)
        }

        private const val SECONDS_PER_DAY = 86_400L

        private fun parseBound(
            name: String,
            value: String,
            endOfDay: Boolean,
        ): Instant =
            runCatching {
                val day = LocalDate.parse(value)
                val start = day.atStartOfDay(ZoneOffset.UTC).toInstant()
                if (endOfDay) start.plusSeconds(SECONDS_PER_DAY).minusNanos(1) else start
            }.recoverCatching { error ->
                when (error) {
                    is DateTimeParseException -> Instant.parse(value)
                    else -> throw error
                }
            }.getOrElse {
                throw IllegalArgumentException("Invalid $name '$value': use a date (yyyy-MM-dd) or an ISO-8601 instant.")
            }
    }
}

/** A case of the history, as a root: its activity is the most recent of the case and of its sub-cases. */
data class CaseEntry(
    val case: Case,
    val lastMessageAt: Instant,
)

data class CaseListing(
    val cases: List<CaseEntry>,
    val totalMatched: Int,
)

/** One message of a case that contains the searched term. [caseId] is the case of the message, a sub-case maybe. */
data class Hit(
    val eventId: UUID,
    val caseId: UUID,
    val timestamp: Instant,
    val speaker: String,
    val excerpt: String,
)

enum class MatchField { TITLE, SUMMARY, MESSAGE }

/** A case that matched, with the hits shown ([hits], capped) and their real number ([totalHits]). */
data class CaseHits(
    val root: CaseEntry,
    val hits: List<Hit>,
    val totalHits: Int,
    val matchedOn: Set<MatchField>,
)

/**
 * @param totalCasesMatched Cases that matched, before the cap on the cases shown.
 * @param rowsCapped True when the search stopped at the most recent [CaseHistoryService.MAX_ROWS] messages
 *   that contain the term: older ones may exist.
 */
data class SearchResult(
    val cases: List<CaseHits>,
    val totalCasesMatched: Int,
    val rowsCapped: Boolean,
)

/**
 * Service backing `ListCases` and `SearchCases`: the past cases of a user in a namespace, listed and searched.
 *
 * ## Scope
 *
 * What the tools list and search is what the user may read, the set that `ReadCase` and `GetCase` accept (Case READ)
 * and that the "All" list of the UI shows, and nothing else. The source of the case ids is:
 * - for an ADMIN of the namespace and for a super-admin: every case of the namespace ([CaseRepository.findByParent],
 *   as `CaseController.listByParent` does). The test is the one of that controller, WRITE on the namespace, which only
 *   they hold;
 * - for anyone else: [CaseRepository.findAccessibleByUserInNamespace], the cases the user is directly ADMIN or MEMBER
 *   of (the shared ones included).
 *
 * A case of another namespace, and a case the user may not read, is never listed, searched or read: the messages are
 * searched only among the ids of that set. The rule is also checked again, with [PermissionService], on every case and
 * every sub-case that is about to be shown. That second check is the guard against the set and the rule drifting
 * apart: it costs one cached permission lookup per case shown (a few dozen at most), and what it refuses is logged as
 * a defect.
 *
 * A sub-case is folded into its root case (a root being a case whose parent is not in the list): the user thinks
 * in conversations, and a delegation is a detail of one. The activity of a root is the most recent message of its
 * tree, the creation of the case when it has none. The tree of the current case is left out, otherwise the
 * question of the user would be the first hit of every search.
 *
 * Like [CaseToolService], this service injects repositories and services, never `CaseService`: the plugin is built
 * before it, and injecting it would close the cycle `ToolRegistryService -> plugins -> CaseService -> AgentService
 * -> ToolRegistryService`.
 *
 * It formats nothing for an LLM: the tools do.
 */
@Service
class CaseHistoryService(
    private val caseRepository: CaseRepository,
    private val caseEventService: CaseEventService,
    private val permissionService: PermissionService,
) {
    /** A root case, the cases of its tree, and the activity of the tree. */
    private class Group(
        val root: Case,
        val members: List<Case>,
        val lastMessageAt: Instant,
    ) {
        val entry get() = CaseEntry(root, lastMessageAt)
    }

    /**
     * The roots of the past cases of [userId] in [namespaceId], without the tree of [currentCaseId], whose
     * activity is in [period]. Most recent activity first.
     */
    fun listCases(
        userId: UUID,
        namespaceId: UUID,
        currentCaseId: UUID?,
        period: CasePeriod,
        text: String?,
        limit: Int,
    ): CaseListing {
        val needle = text?.oneLine()?.takeIf { it.isNotEmpty() }
        val matched =
            groups(userId, namespaceId, currentCaseId, period)
                .filter { group -> needle == null || group.root.matchedFields(needle).isNotEmpty() }
        val readable = ReadCheck(userId)
        val taken = matched.take(limit).map { it.entry }
        val shown = taken.filter { readable.can(it.case.id) }
        return CaseListing(shown, matched.size - (taken.size - shown.size))
    }

    /**
     * The cases whose title, summary or messages contain [term] (case-insensitive, literal), among the cases of
     * [listCases]. The cases are ordered by their most recent hit, at most [MAX_CASES] (or [limit]) of them, and
     * each shows at most [MAX_HITS_PER_CASE] hits, [MAX_HITS_TOTAL] in all.
     */
    fun searchCases(
        userId: UUID,
        namespaceId: UUID,
        currentCaseId: UUID?,
        period: CasePeriod,
        term: String,
        limit: Int,
    ): SearchResult {
        val needle = term.oneLine()
        val groups = groups(userId, namespaceId, currentCaseId, period)
        val groupByCaseId = groups.flatMap { group -> group.members.map { it.id to group } }.toMap()
        val rows =
            when {
                groups.isEmpty() || needle.isEmpty() -> emptyList()
                else -> caseEventService.searchMessages(groupByCaseId.keys, needle, MAX_ROWS)
            }
        val hitsByRoot =
            rows
                .mapNotNull { event -> toHit(event, needle) }
                .sortedByDescending { it.timestamp }
                .groupBy { hit -> groupByCaseId[hit.caseId]?.root?.id }

        val matches =
            groups
                .mapNotNull { group ->
                    val hits = hitsByRoot[group.root.id].orEmpty()
                    val fields = group.root.matchedFields(needle) + (if (hits.isEmpty()) emptySet<MatchField>() else setOf(MatchField.MESSAGE))
                    fields.takeIf { it.isNotEmpty() }?.let { Triple(group, hits, it) }
                }.sortedByDescending { (group, hits, _) -> hits.firstOrNull()?.timestamp ?: group.lastMessageAt }

        var remainingHits = MAX_HITS_TOTAL
        val readable = ReadCheck(userId)
        val taken =
            matches
                .take(limit.coerceIn(1, MAX_CASES))
                .map { (group, hits, fields) ->
                    val kept = minOf(MAX_HITS_PER_CASE, remainingHits, hits.size)
                    remainingHits -= kept
                    CaseHits(group.entry, hits.take(kept), hits.size, fields)
                }
        // What the guard refuses is taken out of the counts as well, so that "more cases" and "more matches" never
        // reveal a case that is not shown.
        val shown =
            taken
                .filter { readable.can(it.root.case.id) }
                .map { case ->
                    val kept = case.hits.filter { readable.can(it.caseId) }
                    case.copy(hits = kept, totalHits = case.totalHits - (case.hits.size - kept.size))
                }
        return SearchResult(shown, matches.size - (taken.size - shown.size), rowsCapped = rows.size >= MAX_ROWS)
    }

    /**
     * Whether [userId] holds Case READ on a case, asked once per case in a call. A refusal here means the set of the
     * cases of [readableCases] and the permission rule disagree, which is a defect: it is logged, and the case is left
     * out of the output.
     */
    private inner class ReadCheck(
        private val userId: UUID,
    ) {
        private val answers = mutableMapOf<UUID, Boolean>()

        fun can(caseId: UUID): Boolean =
            answers.getOrPut(caseId) {
                permissionService.hasPermission(userId.toString(), EntityType.CASE, caseId.toString(), Action.READ).also { allowed ->
                    if (!allowed) logger.warn { "Case $caseId is in the readable set of user $userId but Case READ is refused: left out" }
                }
            }
    }

    /**
     * The cases [userId] may read in [namespaceId]: all of them for an ADMIN of the namespace or a super-admin (WRITE
     * on the namespace, the test of `CaseController.listByParent`), the ones with a direct ADMIN or MEMBER relation for
     * anyone else.
     */
    private fun readableCases(
        userId: UUID,
        namespaceId: UUID,
    ): List<Case> {
        val seesAll =
            permissionService.hasPermission(userId.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.WRITE)
        return when {
            seesAll -> caseRepository.findByParent(namespaceId)
            else -> caseRepository.findAccessibleByUserInNamespace(userId, namespaceId)
        }
    }

    private fun groups(
        userId: UUID,
        namespaceId: UUID,
        currentCaseId: UUID?,
        period: CasePeriod,
    ): List<Group> {
        val cases = readableCases(userId, namespaceId)
        val byId = cases.associateBy { it.id }
        val currentRootId = currentCaseId?.let { byId[it] }?.let { rootOf(it, byId).id }
        val treesByRootId = cases.groupBy { rootOf(it, byId).id }.filterKeys { it != currentRootId }
        val lastMessages =
            when {
                treesByRootId.isEmpty() -> emptyMap()
                else -> caseEventService.findLastMessageTimestamps(treesByRootId.values.flatten().map { it.id })
            }
        return treesByRootId
            .mapNotNull { (rootId, members) ->
                byId[rootId]?.let { root ->
                    Group(root, members, members.maxOf { lastMessages[it.id] ?: it.metadata.created })
                }
            }.filter { period.contains(it.lastMessageAt) }
            .sortedByDescending { it.lastMessageAt }
    }

    /** The root of [case]: its highest ancestor that is in [byId], at most [MAX_HOPS] levels up. */
    private fun rootOf(
        case: Case,
        byId: Map<UUID, Case>,
        hops: Int = 0,
    ): Case {
        val parent = case.parentCaseId?.let { byId[it] }
        return when {
            parent == null || hops >= MAX_HOPS -> case
            else -> rootOf(parent, byId, hops + 1)
        }
    }

    private fun Case.matchedFields(needle: String): Set<MatchField> =
        setOfNotNull(
            MatchField.TITLE.takeIf { title.contains(needle, ignoreCase = true) },
            MatchField.SUMMARY.takeIf { summary?.contains(needle, ignoreCase = true) == true },
        )

    /**
     * The hit of [event], or null when the text of the message does not contain [needle]. The query matches the
     * stored JSON, where the keys, the escapes and the base64 of an image can contain the term: the text of the
     * message, as an agent reads it, is what counts.
     */
    private fun toHit(
        event: MessageEvent,
        needle: String,
    ): Hit? {
        val text = event.content.summaryText().oneLine()
        return text.takeIf { it.contains(needle, ignoreCase = true) }?.let {
            Hit(
                eventId = event.id,
                caseId = event.caseId,
                timestamp = event.timestamp,
                speaker = "${event.actor.displayName} (${event.actor.role})",
                excerpt = excerpt(it, needle),
            )
        }
    }

    companion object : KLogging() {
        /** Messages the repository returns at most for one search. */
        const val MAX_ROWS = 300

        /** Cases a search shows at most. */
        const val MAX_CASES = 10

        /** Hits shown for one case. */
        const val MAX_HITS_PER_CASE = 3

        /** Hits shown in all. */
        const val MAX_HITS_TOTAL = 30

        /** Characters of an excerpt, without the ellipses. */
        const val EXCERPT_CHARS = 300

        private const val MAX_HOPS = 10

        /**
         * About [EXCERPT_CHARS] characters of [text] around the first occurrence of [needle], an ellipsis at each end
         * that is cut. Cut on code points, so that an emoji is never split.
         */
        internal fun excerpt(
            text: String,
            needle: String,
        ): String {
            val total = text.codePointCount(0, text.length)
            return when {
                total <= EXCERPT_CHARS -> text
                else -> {
                    val matchAt = text.codePointCount(0, text.indexOf(needle, ignoreCase = true).coerceAtLeast(0))
                    val needleLength = needle.codePointCount(0, needle.length)
                    val start = (matchAt - (EXCERPT_CHARS - needleLength) / 2).coerceIn(0, total - EXCERPT_CHARS)
                    val end = start + EXCERPT_CHARS
                    val body = text.substring(text.offsetByCodePoints(0, start), text.offsetByCodePoints(0, end))
                    (if (start > 0) "…" else "") + body + (if (end < total) "…" else "")
                }
            }
        }
    }
}

/** [this] on one line: every run of whitespace becomes one space, the ends are trimmed. */
internal fun String.oneLine(): String = trim().replace(Regex("\\s+"), " ")

/** [this] cut to [max] characters (code points, so that an emoji is never split), an ellipsis marking the cut. */
internal fun String.cutTo(max: Int): String =
    if (codePointCount(0, length) <= max) this else substring(0, offsetByCodePoints(0, max - 1)) + "…"
