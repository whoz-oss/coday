package io.whozoss.agentos.exchange

import io.swagger.v3.oas.annotations.Operation
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileEntry
import io.whozoss.agentos.sdk.api.project.ExchangeFileMovePreview
import io.whozoss.agentos.sdk.api.project.ExchangeFileMoveRequest
import io.whozoss.agentos.user.UserService
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Moves of files between the namespace files and the files of projects (`/api/exchange/file-moves`).
 *
 * Authentication is the only gate declared here: the rights depend on both ends of the move and are decided, before
 * anything is written, by [ExchangeFileMoveService]. Implements no SDK interface (an abstract method added to an `*Api`
 * interface would break its external implementers).
 */
@RestController
@RequestMapping("/api/exchange/file-moves", produces = [MediaType.APPLICATION_JSON_VALUE])
class ExchangeFileMoveController(
    private val exchangeFileMoveService: ExchangeFileMoveService,
    private val userService: UserService,
) {
    @Operation(
        summary = "Preview the move of a file",
        description = "Lists the cases of the source scope that may reference the file. Changes nothing.",
    )
    @PostMapping("/preview", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("isAuthenticated()")
    fun preview(
        @RequestBody request: ExchangeFileMoveRequest,
    ): ExchangeFileMovePreview = exchangeFileMoveService.preview(userService.getCurrentUser().id, request)

    @Operation(
        summary = "Move a file between the namespace files and project files",
        description = "Create-only: copies the file, then removes the source. A 409 means the target exists.",
    )
    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("isAuthenticated()")
    fun move(
        @RequestBody request: ExchangeFileMoveRequest,
    ): ExchangeFileEntry = exchangeFileMoveService.move(userService.getCurrentUser().id, request)
}
