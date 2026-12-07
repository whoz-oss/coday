package io.whozoss.agentos.notification.admin

import com.fasterxml.jackson.databind.node.ObjectNode
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import java.time.Instant

/**
 * What an administrator decided for one channel of the instance. Sparse: a channel with no setting is enabled and has
 * no configuration.
 */
data class NotificationChannelSetting(
    val channelId: NotificationChannelId,
    /** No setting means enabled. */
    val enabled: Boolean,
    /** Plaintext, secrets included, in memory only. It is encrypted as one unit when stored and never in a response. */
    val configuration: ObjectNode,
    val modifiedAt: Instant,
    /** External id of the administrator who made the last change. */
    val modifiedBy: String?,
)

/**
 * What an administrator decided for one notification type of the instance. Sparse: a type with no setting is enabled
 * and keeps the defaults of its category.
 */
data class NotificationTypeSetting(
    val typeId: NotificationTypeId,
    /** No setting means enabled. */
    val enabled: Boolean,
    /** Instance default overrides per channel; a channel that is absent keeps the default of the catalog. */
    val defaultByChannel: Map<NotificationChannelId, Boolean>,
    val modifiedAt: Instant,
    val modifiedBy: String?,
)
