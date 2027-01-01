package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.effectiveConversation
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseAudience
import io.whozoss.agentos.caseFlow.CaseDestination
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import mu.KLogging
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/**
 * The card of a case, as `GetCase` shows it: the case, its last activity and its surroundings, all of them readable
 * by the caller.
 *
 * @param parent The parent case when the caller can read it, null otherwise or for a root case.
 * @param root The root case when the caller can read it and it is neither the parent nor the case itself.
 * @param children The readable, active, direct sub-cases, most recent activity first, at most
 *   [CaseToolService.MAX_CHILDREN].
 * @param childrenTotal The readable, active, direct sub-cases before the cap.
 * @param isCurrent True when the case is the one the calling agent runs in.
 */
data class CaseCard(
    val case: Case,
    val lastActivity: Instant,
    val parent: Case?,
    val root: Case?,
    val children: List<CaseEntry>,
    val childrenTotal: Int,
    val isCurrent: Boolean,
)

/**
 * Service backing the read side of the `CASE` tool integration (`ReadCase`, `GetCase`).
 *
 * Permission is handled at controller level on the REST path (`@PreAuthorize`), which a tool does not go
 * through. This service replays the same rules for the tool, so that the plugin configuration only wires
 * dependencies and holds no business logic. Like `@PreAuthorize`, which runs before the method body, the
 * permission is checked **before** the repository is read:
 * - anonymous calls (userId == null): fail-closed
 * - the caller must hold Case READ, via [PermissionService]. A case that does not exist is not readable
 *   either (the permission service is fail-closed), so it is refused here too
 * - the case must exist
 * - namespace isolation: it must belong to the caller's namespace
 * - the audience of the current case: every reader of the current case must also read it ([CaseAudience])
 *
 * The answer is a [CaseLookup]: [CaseLookup.NotFound] for the first four, which the calling tool maps to one error, so
 * that it does not leak whether a case exists or is merely inaccessible, and [CaseLookup.AudienceRefused] for the last,
 * which is only given to a caller who may read the case and names nobody. Checking the permission first also
 * means a caller without rights triggers no read of the case at all.
 *
 * One consequence: the permission is consulted for a case of another namespace too, since the namespace is
 * only known once the case is read. That is the order of the REST path as well.
 *
 * ## Why this service injects repositories, not [io.whozoss.agentos.caseFlow.CaseService]
 *
 * `CaseServiceImpl` depends on `AgentService`, which depends on `ToolRegistryService`, which collects every
 * `ToolPlugin` bean: injecting `CaseService` into the plugin configuration would close a cycle.
 *
 * ```
 * ToolRegistryService
 *   -> springToolPlugins: List<ToolPlugin>
 *     -> CasePluginConfiguration
 *       -> CaseService -> AgentService -> ToolRegistryService  <- cycle
 * ```
 *
 * [CaseRepository], [CaseEventService] and [PermissionService] have no upward dependency on
 * `ToolRegistryService`. Same pattern as [io.whozoss.agentos.userGroup.UserGroupToolService]. The start side
 * does not need this: [CaseStarterService] reaches `CaseService` through a `@Lazy` proxy.
 */
@Service
class CaseToolService(
    private val caseRepository: CaseRepository,
    private val caseEventService: CaseEventService,
    private val permissionService: PermissionService,
    private val caseAudience: CaseAudience,
) {
    /**
     * The ordered events of [caseId], or the reason they are not given:
     * - [CaseLookup.NotFound] when [userId] is null (anonymous call), the caller lacks Case READ (which includes a
     *   case that does not exist), the case does not exist, or it belongs to a namespace other than [namespaceId]
     * - [CaseLookup.AudienceRefused] when the caller may read the case but not everybody who reads [currentCaseId] can:
     *   its content would reach them there (see [CaseAudience])
     *
     * The checks run in that order, and the repository is only read once the caller holds Case READ. Without a
     * [currentCaseId] (a tool run outside a case) nobody else reads what is returned and the audience is not checked.
     */
    fun findCaseEvents(
        caseId: UUID,
        namespaceId: UUID,
        userId: UUID?,
        currentCaseId: UUID?,
    ): CaseLookup<List<CaseEvent>> =
        when (val case = readableCase(caseId, namespaceId, userId)) {
            null -> CaseLookup.NotFound
            else ->
                when {
                    !caseAudience.destinationOfCaseId(currentCaseId).accepts(case) -> CaseLookup.AudienceRefused
                    else -> CaseLookup.Found(caseEventService.findByParent(caseId).effectiveConversation())
                }
        }

    /**
     * The card of [caseId], or the reason it is not given: same gate, in the same order, as [findCaseEvents]
     * (anonymous, Case READ, existence, namespace, then the audience of [currentCaseId]), so a missing case, a case of
     * another namespace and a case the caller cannot read are indistinguishable ([CaseLookup.NotFound]).
     *
     * The parent and the root are given only when the caller can read them and their content may be brought into the
     * current case (the chain is walked at most [MAX_HOPS] levels up, a cycle stops it), and the sub-cases only when
     * those two hold too: what the caller cannot read, or what the audience refuses, is neither shown nor counted. The
     * sub-cases are the active ones ([CaseRepository.findActiveByParentCaseId]).
     */
    fun findCaseCard(
        caseId: UUID,
        namespaceId: UUID,
        userId: UUID?,
        currentCaseId: UUID?,
    ): CaseLookup<CaseCard> =
        when (val case = readableCase(caseId, namespaceId, userId)) {
            null -> CaseLookup.NotFound
            else -> {
                val destination = caseAudience.destinationOfCaseId(currentCaseId)
                when {
                    !destination.accepts(case) -> CaseLookup.AudienceRefused
                    else -> CaseLookup.Found(cardOf(case, namespaceId, userId, currentCaseId, destination))
                }
            }
        }

    private fun cardOf(
        case: Case,
        namespaceId: UUID,
        userId: UUID?,
        currentCaseId: UUID?,
        destination: CaseDestination,
    ): CaseCard {
        fun shown(candidate: Case) = isReadable(candidate, namespaceId, userId) && destination.accepts(candidate)
        val chain = collectAncestors(case.parentCaseId, setOf(case.id), emptyList())
        val parent = chain.firstOrNull()?.takeIf { shown(it) }
        val root = chain.lastOrNull()?.takeIf { it.id != parent?.id && shown(it) }
        val children = caseRepository.findActiveByParentCaseId(case.id).filter { shown(it) }
        val lastMessages = caseEventService.findLastMessageTimestamps(listOf(case.id) + children.map { it.id })
        val entries =
            children
                .map { CaseEntry(it, lastMessages[it.id] ?: it.metadata.created) }
                .sortedWith(compareByDescending<CaseEntry> { it.lastMessageAt }.thenByDescending { it.case.metadata.created })
        return CaseCard(
            case = case,
            lastActivity = lastMessages[case.id] ?: case.metadata.created,
            parent = parent,
            root = root,
            children = entries.take(MAX_CHILDREN),
            childrenTotal = entries.size,
            isCurrent = case.id == currentCaseId,
        )
    }

    /**
     * [caseId] when [userId] holds Case READ on it, it exists and it belongs to [namespaceId]; null otherwise. The
     * permission is checked before the repository is read.
     */
    private fun readableCase(
        caseId: UUID,
        namespaceId: UUID,
        userId: UUID?,
    ): Case? =
        when {
            canRead(caseId, userId) -> caseRepository.findByIds(listOf(caseId)).firstOrNull()?.takeIf { it.namespaceId == namespaceId }
            else -> null
        }

    /** Whether [userId] holds Case READ on [candidate] and [candidate] belongs to [namespaceId]. */
    private fun isReadable(
        candidate: Case,
        namespaceId: UUID,
        userId: UUID?,
    ): Boolean = canRead(candidate.id, userId) && candidate.namespaceId == namespaceId

    private fun canRead(
        caseId: UUID,
        userId: UUID?,
    ): Boolean =
        userId != null &&
            permissionService.hasPermission(
                userId.toString(),
                EntityType.CASE,
                caseId.toString(),
                Action.READ,
            )

    /**
     * The ancestors of a case, nearest first, at most [MAX_HOPS] of them. Read as structure only: the caller filters
     * what it may show. A missing link or an id already seen (a cycle) ends the walk.
     */
    private tailrec fun collectAncestors(
        parentId: UUID?,
        visited: Set<UUID>,
        found: List<Case>,
    ): List<Case> {
        val ancestor =
            parentId
                ?.takeIf { it !in visited && found.size < MAX_HOPS }
                ?.let { caseRepository.findByIds(listOf(it)).firstOrNull() }
        return when (ancestor) {
            null -> found
            else -> collectAncestors(ancestor.parentCaseId, visited + ancestor.id, found + ancestor)
        }
    }

    companion object : KLogging() {
        /** Levels of ancestors walked up to find the parent and the root. */
        const val MAX_HOPS = 10

        /** Sub-cases shown in a card at most. */
        const val MAX_CHILDREN = 20
    }
}
