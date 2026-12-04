package io.whozoss.agentos.exchange

import io.whozoss.agentos.caseFlow.Case
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

/**
 * Every case owns its date-sharded Exchange directory, with no database access and no dependency on
 * the case hierarchy or on any Git workspace: an equipped family's cases each keep their own too. A
 * provider that wanted to share a directory between cases would replace this resolver with a primary
 * bean; none does today.
 */
@Component
class DefaultExchangeRootResolver(
    private val exchangeStorageService: ExchangeStorageService,
) : ExchangeRootResolver {
    override fun resolve(case: Case): ResolvedExchangeRoot = resolve(case.id, case.namespaceId, case.metadata.created)

    override fun resolve(
        caseId: UUID,
        namespaceId: UUID,
        caseCreatedAt: Instant,
    ): ResolvedExchangeRoot = ResolvedExchangeRoot(exchangeStorageService.caseRoot(namespaceId, caseId, caseCreatedAt), caseId)

    override fun <T> withFileMutation(
        case: Case,
        action: (ResolvedExchangeRoot) -> T,
    ): T = action(resolve(case))
}
