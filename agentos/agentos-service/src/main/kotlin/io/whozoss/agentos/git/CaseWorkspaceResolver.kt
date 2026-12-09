package io.whozoss.agentos.git

import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exchange.ExchangeStorageService
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Resolves the Git workspace of a case's family: the single entry point to "where is this family's
 * worktree" for the Git tools, the config path token, the workspace endpoints, the status monitor, the
 * cleanup and the launch gate.
 *
 * It is deliberately **not** an [io.whozoss.agentos.exchange.ExchangeRootResolver]. Every case owns its
 * exchange directory, equipped family or not: file access never depends on the case hierarchy nor on
 * the state of a worktree, and takes no family lock. What the family shares is the worktree, and that is
 * this class's business alone.
 *
 * From a case it walks to the root of the family ([resolveRootCase]), reads the binding of that root, and
 * answers a [CaseWorkspace], or null for an ordinary family. The legacy worktree path (`repo/` in the
 * root case's exchange) is computed from [ExchangeStorageService.caseRoot] of the **root** case, with no
 * exchange resolver involved.
 *
 * Active only with `agentos.git.workspaces.enabled`.
 */
@Component
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class CaseWorkspaceResolver(
    private val caseRepository: CaseRepository,
    private val bindingService: CaseResourceBindingService,
    private val exchangeStorageService: ExchangeStorageService,
) {
    /** The workspace of [case]'s family, or null when the family is not equipped. */
    fun resolve(case: Case): CaseWorkspace? {
        val rootCase = resolveRootCase(case)
        return bindingService.findByRootCaseId(rootCase.id)?.let { workspaceOf(it, rootCase) }
    }

    /** Convenience for callers holding only an id. */
    fun resolve(caseId: UUID): CaseWorkspace? = resolve(requireCase(caseId))

    /**
     * The workspace of the family rooted at [rootCaseId], whose binding is already in hand: no ancestry
     * walk, only the root case is read (soft-deleted included, a deleted root still anchors its family).
     */
    fun of(binding: CaseResourceBinding): CaseWorkspace = workspaceOf(binding, requireCase(binding.rootCaseId))

    private fun workspaceOf(
        binding: CaseResourceBinding,
        rootCase: Case,
    ): CaseWorkspace =
        CaseWorkspace(
            binding = binding,
            worktreePath =
                binding
                    .worktreeDirectory(exchangeStorageService.caseRoot(rootCase.namespaceId, rootCase.id, rootCase.metadata.created))
                    .toAbsolutePath()
                    .normalize(),
        )

    /**
     * Walk up to the technical root of the family (`parentCaseId == null`).
     *
     * Ancestors are read **including soft-deleted ones**: deleting a parent does not delete its
     * children, and a family whose root was removed must keep resolving to the same workspace rather
     * than every descendant silently losing it while its worktree still exists.
     *
     * The walk is bounded: a cycle introduced by a bad write must not spin here.
     */
    fun resolveRootCase(case: Case): Case =
        generateSequence(case) { current -> current.parentCaseId?.let { parentOf(it, case.namespaceId) } }
            .take(MAX_ANCESTOR_HOPS + 1)
            .firstOrNull { it.parentCaseId == null }
            ?: throw ConflictException("Invalid case ancestry: cycle or excessive depth")

    private fun parentOf(
        parentId: UUID,
        namespaceId: UUID,
    ): Case {
        val parent =
            caseRepository.findByIds(listOf(parentId), withRemoved = true).firstOrNull()
                ?: throw ConflictException("The parent case $parentId is unavailable")
        if (parent.namespaceId != namespaceId) {
            throw ConflictException("Invalid case ancestry: it crosses namespaces")
        }
        return parent
    }

    /**
     * The cases among [candidates] that belong to [rootCase]'s family, following parent ids through
     * removed ancestors too: older cases need not have a PARENT_OF edge. A lineage that cannot be
     * read counts as a member, so cleanup never concludes that a family is gone by mistake.
     */
    fun familyAmong(
        rootCase: Case,
        candidates: Collection<Case>,
    ): List<Case> {
        // Parents already read, including those that could not be: each is read at most once.
        val known: MutableMap<UUID, Case?> = candidates.associateByTo(mutableMapOf()) { it.id }

        fun parent(id: UUID): Case? =
            if (id in known) {
                known[id]
            } else {
                caseRepository.findByIds(listOf(id), withRemoved = true).firstOrNull().also { known[id] = it }
            }

        fun belongs(case: Case): Boolean {
            val lineage =
                generateSequence(case) { current -> current.takeIf { it.id != rootCase.id }?.parentCaseId?.let(::parent) }
                    .take(MAX_ANCESTOR_HOPS + 1)
                    .toList()
            // Reaching the root makes a member. Stopping short of a top-level case, because a parent
            // cannot be read or the lineage is too deep, makes one too.
            return lineage.any { it.id == rootCase.id } || lineage.last().parentCaseId != null
        }
        return candidates.filter { it.namespaceId == rootCase.namespaceId && belongs(it) }
    }

    private fun requireCase(caseId: UUID): Case =
        caseRepository.findByIds(listOf(caseId), withRemoved = true).firstOrNull()
            ?: throw ResourceNotFoundException("Case not found: $caseId")

    companion object : KLogging() {
        /**
         * Generous bound relative to the delegation depth limit: the walk must tolerate a legal
         * hierarchy and only defend against a cycle.
         */
        private const val MAX_ANCESTOR_HOPS = 32
    }
}
