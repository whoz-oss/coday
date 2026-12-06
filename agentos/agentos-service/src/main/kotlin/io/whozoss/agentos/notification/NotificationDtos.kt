package io.whozoss.agentos.notification

import com.fasterxml.jackson.databind.JsonNode
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

@Schema(name = "NotificationChannel")
data class NotificationChannelDto(
    val id: String,
    val title: String,
    val description: String,
)

@Schema(name = "NotificationTypeChannel")
data class NotificationTypeChannelDto(
    val channelId: String,
    @field:Schema(description = "What applies to the caller now: their choice, else the default.")
    val enabled: Boolean,
    @field:Schema(description = "What applies when the caller makes no choice.")
    val defaultEnabled: Boolean,
    @field:Schema(description = "True when the caller made an explicit choice for this channel.")
    val overridden: Boolean,
)

@Schema(name = "NotificationType")
data class NotificationTypeDto(
    val id: String,
    val title: String,
    val description: String,
    val channels: List<NotificationTypeChannelDto>,
)

@Schema(name = "NotificationCategory")
data class NotificationCategoryDto(
    val id: String,
    val title: String,
    val description: String,
    @field:Schema(nullable = true)
    val subgroup: String? = null,
    @field:Schema(
        description = "OPT_OUT: received by default. OPT_IN: off until turned on. MIXED: differs by channel.",
        allowableValues = ["OPT_IN", "OPT_OUT", "MIXED"],
    )
    val policy: String,
    val types: List<NotificationTypeDto>,
)

@Schema(
    name = "NotificationCatalog",
    description = "What the caller can configure: only the visible types and the channels that are available.",
)
data class NotificationCatalogDto(
    val channels: List<NotificationChannelDto>,
    val categories: List<NotificationCategoryDto>,
)

@Schema(name = "NotificationPreference")
data class NotificationPreferenceDto(
    val typeId: String,
    val channelId: String,
    val enabled: Boolean,
)

@Schema(name = "NotificationPreferenceChange")
data class NotificationPreferenceChangeDto(
    val typeId: String,
    val channelId: String,
    @field:Schema(description = "The choice; null returns to the default and stores nothing.", nullable = true)
    val enabled: Boolean? = null,
)

@Schema(name = "NotificationPreferencesUpdateRequest")
data class NotificationPreferencesUpdateRequest(
    val changes: List<NotificationPreferenceChangeDto> = emptyList(),
)

@Schema(name = "NotificationEntity")
data class NotificationEntityDto(
    val type: String,
    val id: UUID,
)

@Schema(name = "NotificationItem")
data class NotificationItemDto(
    val id: UUID,
    val typeId: String,
    @field:Schema(description = "Label of the type; the type id when the type is no longer registered.")
    val title: String,
    val createdAt: Instant,
    @field:Schema(nullable = true)
    val readAt: Instant? = null,
    @field:Schema(description = "Set when the action asked for was done.", nullable = true)
    val resolvedAt: Instant? = null,
    val expiresAt: Instant,
    @field:Schema(description = "Null when the caller can no longer read the entity.", nullable = true)
    val entity: NotificationEntityDto? = null,
    @field:Schema(description = "Semantic values of the type. Empty when the caller can no longer read the entity.")
    val variables: JsonNode,
)

@Schema(name = "NotificationPage")
data class NotificationPageDto(
    val items: List<NotificationItemDto>,
    val unreadCount: Int,
    val hasMore: Boolean,
)

@Schema(name = "NotificationUnreadCount")
data class NotificationUnreadCountDto(
    val count: Int,
)

@Schema(name = "NotificationMarkAllRead")
data class NotificationMarkAllReadDto(
    val updated: Int,
)

@Schema(name = "NotificationDeleteRequest")
data class NotificationDeleteRequestDto(
    val ids: List<UUID> = emptyList(),
)

@Schema(name = "NotificationDeleteResult")
data class NotificationDeleteResultDto(
    val deleted: Int,
)
