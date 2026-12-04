package io.whozoss.agentos.exchange

import io.whozoss.agentos.caseFlow.Case
import java.time.Instant
import java.util.UUID

/**
 * Where a case's Exchange files live, for the REST API and the agent tools alike.
 *
 * [DefaultExchangeRootResolver] returns each case's own date-sharded directory, and it is the only
 * implementation: a Git workspace is a separate concern (see `io.whozoss.agentos.git.CaseWorkspaceResolver`)
 * and no longer takes part in resolving where a case's files are. The contract stays an interface for a
 * provider that would need to share a directory between cases.
 */
interface ExchangeRootResolver {
    fun resolve(case: Case): ResolvedExchangeRoot

    /** For callers that hold the case's identity but not the entity, such as an agent run. */
    fun resolve(
        caseId: UUID,
        namespaceId: UUID,
        caseCreatedAt: Instant,
    ): ResolvedExchangeRoot

    /**
     * Run a file mutation on [case]'s Exchange. An implementation whose directory can be
     * prepared or removed in the background coordinates with that work and resolves again inside.
     */
    fun <T> withFileMutation(
        case: Case,
        action: (ResolvedExchangeRoot) -> T,
    ): T
}
