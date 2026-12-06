package io.whozoss.agentos.notification

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import io.whozoss.agentos.user.UserService
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The notifications of the authenticated user: the catalog they can configure, their choices, and their inbox.
 *
 * No route takes a user id: the recipient is always the caller. A notification of someone else is answered 404, like
 * an unknown one.
 *
 * Method names carry `Notification`, which is what the operation ids of the generated client are built from.
 */
@Tag(name = "notifications")
@RestController
@RequestMapping("/api/notifications", produces = [MediaType.APPLICATION_JSON_VALUE])
@ConditionalOnExpression(NOTIFICATION_NEO4J_CONDITION)
class NotificationController(
    private val userService: UserService,
    private val inboxService: NotificationInboxService,
    private val preferenceService: NotificationPreferenceService,
) {
    @Operation(summary = "Categories and types the caller can configure, with the available channels")
    @GetMapping("/catalog")
    @PreAuthorize("isAuthenticated()")
    fun getNotificationCatalog(): NotificationCatalogDto = preferenceService.catalog(userService.getCurrentUser())

    @Operation(summary = "The explicit choices of the caller")
    @GetMapping("/preferences")
    @PreAuthorize("isAuthenticated()")
    fun getNotificationPreferences(): List<NotificationPreferenceDto> =
        preferenceService.overrides(userService.getCurrentUser())

    @Operation(
        summary = "Sets or resets choices of the caller",
        description =
            "A change with enabled=null returns the pair to its default. 400 on an unknown type or a channel the " +
                "type does not allow; nothing is written then. Returns the catalog as it is after the update.",
    )
    @PutMapping("/preferences", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("isAuthenticated()")
    fun updateNotificationPreferences(
        @RequestBody request: NotificationPreferencesUpdateRequest,
    ): NotificationCatalogDto = preferenceService.update(userService.getCurrentUser(), request.changes)

    @Operation(summary = "The caller's inbox: unread first, then newest first")
    @GetMapping("/inbox")
    @PreAuthorize("isAuthenticated()")
    fun getNotificationInbox(
        @RequestParam(required = false) offset: Int?,
        @RequestParam(required = false) limit: Int?,
    ): NotificationPageDto = inboxService.list(userService.getCurrentUser(), offset, limit)

    @Operation(summary = "Number of unread, unexpired notifications of the caller")
    @GetMapping("/inbox/unread-count")
    @PreAuthorize("isAuthenticated()")
    fun getNotificationUnreadCount(): NotificationUnreadCountDto = inboxService.unreadCount(userService.getCurrentUser())

    @Operation(summary = "One of the caller's notifications; 404 for anyone else's")
    @GetMapping("/inbox/{id}")
    @PreAuthorize("isAuthenticated()")
    fun getNotification(
        @PathVariable id: UUID,
    ): NotificationItemDto = inboxService.get(userService.getCurrentUser(), id)

    @Operation(summary = "Marks one of the caller's notifications read; 404 for anyone else's")
    @PatchMapping("/inbox/{id}/read")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun markNotificationRead(
        @PathVariable id: UUID,
    ) = inboxService.markRead(userService.getCurrentUser(), id)

    @Operation(summary = "Marks every notification of the caller read")
    @PostMapping("/inbox/read-all")
    @PreAuthorize("isAuthenticated()")
    fun markAllNotificationsRead(): NotificationMarkAllReadDto = inboxService.markAllRead(userService.getCurrentUser())

    @Operation(summary = "Deletes notifications of the caller; ids of anyone else are ignored")
    @PostMapping("/inbox/delete", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("isAuthenticated()")
    fun deleteNotifications(
        @RequestBody request: NotificationDeleteRequestDto,
    ): NotificationDeleteResultDto = inboxService.delete(userService.getCurrentUser(), request.ids)
}
