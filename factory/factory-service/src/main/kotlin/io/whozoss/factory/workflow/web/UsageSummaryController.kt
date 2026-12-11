package io.whozoss.factory.workflow.web

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import io.whozoss.factory.web.AuthenticatedUser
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
    @GetMapping("/summary", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(summary = "Per-workflow lifetime usage of a workstream namespace (active and removed runs).")
    fun summary(@RequestParam(name = "namespaceId", required = false) namespaceId: String?, @Parameter(hidden = true) user: AuthenticatedUser): WorkflowDataEnvelope<UsageSummaryDto> {
        val caller = resolveWorkflowCaller(user, namespaceId, workstreamService = workstreamService)
        return WorkflowDataEnvelope(service.usageSummary(caller.scope, caller.namespaceId, caller.actorId))
    }
}
