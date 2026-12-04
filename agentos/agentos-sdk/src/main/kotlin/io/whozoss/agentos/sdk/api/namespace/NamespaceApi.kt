package io.whozoss.agentos.sdk.api.namespace

import io.whozoss.agentos.sdk.api.common.EntityCrudApi
import io.whozoss.agentos.sdk.api.common.GetByIdsRequest
import java.util.UUID

/**
 * HTTP API contract for Namespace entities.
 *
 * Implemented by `NamespaceController` in agentos-service. External consumers
 * implement this interface as a Feign client, adding their own `@FeignClient` and
 * routing annotations. AgentOS does not prescribe the client technology or configuration.
 *
 * Authorization summary (enforced server-side, not expressed here):
 * - [listAll]: any authenticated user — response is permission-filtered
 * - [create], [delete]: SUPER_ADMIN only
 * - [update]: namespace ADMIN
 * - [deployAgents], [undeployAgents]: namespace ADMIN (WRITE)
 * - [getById], [getByIds]: namespace MEMBER (transitive)
 */
interface NamespaceApi : EntityCrudApi<NamespaceDto> {

    /** GET /api/namespaces — list all namespaces visible to the caller. */
    fun listAll(): List<NamespaceListItem>

    /**
     * PUT /api/namespaces/{id}/star — make this the caller's default namespace, replacing the previous favorite.
     * Idempotent. Returns 403 without READ (including unknown ids for non super-admins), or 404 if an authorized
     * request targets an unknown or removed namespace.
     */
    fun starNamespace(id: UUID)

    /**
     * DELETE /api/namespaces/{id}/star — retained for compatibility; always returns 409 (403 without READ).
     * The favorite can be replaced with [starNamespace], but not cleared.
     */
    fun unstarNamespace(id: UUID)

    /**
     * POST /api/namespaces/by-external-ids — look up namespaces by external identifier.
     *
     * Returns only namespaces the caller has READ on. Super-admins receive all matches.
     * Unknown external IDs are silently omitted.
     */
    fun listByExternalIds(externalIds: List<String>): List<NamespaceDto>

    /** POST /api/namespaces/{namespaceId}/deploy-agents — deploy agents directly on the namespace. */
    fun deployAgents(
        namespaceId: UUID,
        request: NamespaceAgentDeployRequest,
    )

    /** POST /api/namespaces/{namespaceId}/undeploy-agents — remove direct deployments of agents from the namespace. */
    fun undeployAgents(
        namespaceId: UUID,
        request: NamespaceAgentDeployRequest,
    )
}
