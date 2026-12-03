package io.whozoss.agentos.notification.admin

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import io.whozoss.agentos.notification.NOTIFICATION_NEO4J_CONDITION
import io.whozoss.agentos.user.UserService
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Administration of the notifications of the instance. Super-admin only, enforced on every route by
 * `hasRole('SUPER_ADMIN')`; a caller who is not gets 403 and nothing is read or written.
 *
 * Every change answers with the whole administration view, so that a client replaces its state with it. No response
 * holds a secret value, an error included.
 *
 * Method names carry `Notification`, which is what the operation ids of the generated client are built from.
 */
@Tag(name = "notification-admin")
@RestController
@RequestMapping("/api/admin/notifications", produces = [MediaType.APPLICATION_JSON_VALUE])
@ConditionalOnExpression(NOTIFICATION_NEO4J_CONDITION)
class NotificationAdminController(
    private val userService: UserService,
    private val adminService: NotificationAdminService,
) {
    @Operation(
        operationId = "getNotificationAdminConfiguration",
        summary = "Channels and types of the instance, with their status, settings and defaults",
    )
    @GetMapping("/configuration")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    fun getNotificationAdminConfiguration(): NotificationAdminConfigurationDto = adminService.configuration()

    @Operation(
        operationId = "updateNotificationAdminChannel",
        summary = "Turns a channel on or off and sets its configuration",
        description =
            "Secrets (schema properties marked writeOnly) are never returned. A secret that is absent, null or empty " +
                "keeps its stored value; clearSecrets removes the named ones. 400 with one error per invalid field, " +
                "nothing written then; 404 on an unknown channel.",
    )
    @ApiResponse(
        responseCode = "200",
        description = "The administration view after the change",
        content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = NotificationAdminConfigurationDto::class))],
    )
    @ApiResponse(
        responseCode = "400",
        description = "The configuration is invalid",
        content = [Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = NotificationConfigurationErrorDto::class))],
    )
    @PutMapping("/channels/{channelId}", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    fun updateNotificationAdminChannel(
        @PathVariable channelId: String,
        @RequestBody request: NotificationChannelUpdateRequest,
    ): NotificationAdminConfigurationDto = adminService.updateChannel(userService.getCurrentUser(), channelId, request)

    @Operation(
        operationId = "updateNotificationAdminType",
        summary = "Turns a type on or off and sets its instance defaults per channel",
        description =
            "A default with enabled=null returns the pair to the default of the catalog. 400 on a channel the type " +
                "does not allow or that is not registered; 404 on an unknown type. Nothing is written on an error.",
    )
    @PutMapping("/types/{typeId}", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    fun updateNotificationAdminType(
        @PathVariable typeId: String,
        @RequestBody request: NotificationTypeUpdateRequest,
    ): NotificationAdminConfigurationDto = adminService.updateType(userService.getCurrentUser(), typeId, request)

    /** A refused configuration: one error per field, whose messages are built from the schema, never from a value. */
    @ExceptionHandler(NotificationConfigurationInvalidException::class)
    fun handleInvalidConfiguration(e: NotificationConfigurationInvalidException): ResponseEntity<NotificationConfigurationErrorDto> =
        ResponseEntity
            .status(HttpStatus.BAD_REQUEST)
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                NotificationConfigurationErrorDto(
                    message = e.message ?: "The configuration is invalid",
                    fieldErrors = e.fieldErrors.map { NotificationConfigurationFieldErrorDto(it.field, it.code, it.message) },
                ),
            )
}
