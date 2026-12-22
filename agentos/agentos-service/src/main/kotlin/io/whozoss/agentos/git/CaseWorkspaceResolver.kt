package io.whozoss.agentos.git

import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exchange.ExchangeStorageService
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Resolves the work environment of a case: the single entry point to "where is this case's worktree" for the
 * Git tools, the config path token, the workspace endpoints, the status monitor, the cleanup and the launch
 * gate.
 *
 * It is deliberately **not** an [io.whozoss.agentos.exchange.ExchangeRootResolver]. Every case owns its
 * exchange directory, equipped or not: file access never depends on the case hierarchy nor on the state of a
 * worktree, and takes no environment lock. What cases share is the environment, and that is this class's
 * business alone.
 *
 * It reads [Case.environmentId] and the active [WorkEnvironment] it points to, and answers a [CaseWorkspace],
 * or null for a case that uses the namespace root (no environment id, or no active environment). There is no
 * walk up the case hierarchy: a sub-case carries its own `environmentId`, copied from its parent when it is
 * created. The legacy worktree path (`repo/` in the exchange of the case the environment was created for) is
 * computed from [ExchangeStorageService.caseRoot] of **that** case, with no exchange resolver involved, and
 * only when the environment has no frozen path.
 *
 * Active only with `agentos.git.workspaces.enabled`.
 */
@Component
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class CaseWorkspaceResolver(
    private val caseRepository: CaseRepository,
    private val environmentService: WorkEnvironmentService,
    private val exchangeStorageService: ExchangeStorageService,
) {
    /**
     * The workspace of [case]'s environment, or null when the case uses the namespace root.
     *
     * An environment of another namespace is ignored (null, with a warning): `environmentId` is written by this
     * service only, so it can only be damaged data, and a case must never run in the worktree of another namespace.
     */
    fun resolve(case: Case): CaseWorkspace? =
        case.environmentId
            ?.let(environmentService::findActiveById)
            ?.takeIf { environment ->
                (environment.namespaceId == case.namespaceId).also { sameNamespace ->
                    if (!sameNamespace) {
                        logger.warn {
                            "Case ${case.id} points to work environment ${environment.id} of another namespace: it is ignored"
                        }
                    }
                }
            }?.let(::of)

    /** Convenience for callers holding only an id. */
    fun resolve(caseId: UUID): CaseWorkspace? = resolve(requireCase(caseId))

    /**
     * The workspace of an environment already in hand. The case it was created for is read (soft-deleted
     * included) only when the environment still has the legacy layout.
     */
    fun of(environment: WorkEnvironment): CaseWorkspace =
        CaseWorkspace(
            environment = environment,
            worktreePath =
                environment
                    .worktreeDirectory { legacyExchangeRoot(environment) }
                    .toAbsolutePath()
                    .normalize(),
        )

    private fun legacyExchangeRoot(environment: WorkEnvironment) =
        requireCase(environment.createdForCaseId).let { exchangeStorageService.caseRoot(it.namespaceId, it.id, it.metadata.created) }

    private fun requireCase(caseId: UUID): Case =
        caseRepository.findByIds(listOf(caseId), withRemoved = true).firstOrNull()
            ?: throw ResourceNotFoundException("Case not found: $caseId")

    companion object : KLogging()
}
