package io.whozoss.agentos.caseDebugExport

import io.swagger.v3.oas.annotations.Operation
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Downloads the debug export of a case ([CaseDebugExportService]): what a developer needs to investigate a failure
 * without access to the database. READ on the case is enough: the archive only holds what the caller can already
 * read.
 */
@RestController
class CaseDebugExportController(
    private val caseDebugExportService: CaseDebugExportService,
    private val userService: UserService,
) {
    @Operation(
        summary = "Download the debug export of a case",
        description =
            "A ZIP archive with the case and the sub-cases the caller may read: every stored event (complete, one JSON " +
                "record per line, and as a readable timeline), the usage records, the anomalies found (warnings, errors, " +
                "failed tool calls, tool round limits, sub-cases that did not succeed), and the agents that ran with " +
                "their resolved prompt and tool schemas and their integrations, credentials masked.",
    )
    @GetMapping("/api/cases/{id}/debug-export", produces = [MEDIA_TYPE_ZIP])
    @PreAuthorize("hasPermission(#id, 'Case', 'READ')")
    @HideOnAccessDenied
    suspend fun debugExport(
        @PathVariable id: UUID,
    ): ResponseEntity<ByteArray> {
        // Read before the first suspension: the security context is bound to the request thread.
        val caller = userService.getCurrentUser()
        val export = caseDebugExportService.export(id, caller)
        return ResponseEntity
            .ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(export.fileName).build().toString())
            .contentType(MediaType.parseMediaType(MEDIA_TYPE_ZIP))
            .body(export.content)
    }

    companion object {
        const val MEDIA_TYPE_ZIP = "application/zip"
    }
}
