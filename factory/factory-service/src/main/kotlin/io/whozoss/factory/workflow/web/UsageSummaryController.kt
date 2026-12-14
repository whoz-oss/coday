package io.whozoss.factory.workflow.web

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.web.AuthenticatedUser
import io.whozoss.factory.workflow.domain.nowIso
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workstream.WorkstreamService
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/factory/usage")
@Tag(name = "workflows")
class UsageSummaryController(private val service: WorkflowService, private val workstreamService: WorkstreamService) {
    /**
     * Same unmapped-namespace semantics as `GET /api/factory/workflows`: a valid namespace that has no workstream
     * in the caller's organization has no workflows, hence an empty summary (HTTP 200), not an error. The lookup
     * creates no mapping, discloses no other organization's mapping, calls no AgentOS and swallows no lookup
     * failure. An invalid or missing `namespaceId` stays `400 INVALID_NAMESPACE_ID`.
     */
    @GetMapping("/summary", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Per-workflow lifetime usage of a workstream namespace (active and removed runs).")
    fun summary(@RequestParam(name = "namespaceId", required = false) namespaceId: String?, @Parameter(hidden = true) user: AuthenticatedUser): WorkflowDataEnvelope<UsageSummaryDto> {
        val namespace = requireNamespaceId(namespaceId?.trim()?.lowercase())
        val workstream = workstreamService.findByNamespace(user.organizationId, namespace)
            ?: return WorkflowDataEnvelope(
                UsageSummaryDto(namespace, nowIso(), UsageFiguresDto(0.0, 0, 0, 0, 0), emptyMap(), emptyList(), emptyMap()),
            )
        return WorkflowDataEnvelope(
            service.usageSummary(TenantScope(user.organizationId, workstream.workstreamId), namespace, user.userId),
        )
    }
}
