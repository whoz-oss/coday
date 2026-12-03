package io.whozoss.agentos.notification.admin

import com.fasterxml.jackson.databind.JsonNode
import io.swagger.v3.oas.annotations.media.Schema

@Schema(
    name = "NotificationAdminConfiguration",
    description =
        "What an administrator can set for notifications: every registered channel and every type of the catalog. " +
            "No secret value is ever part of it.",
)
data class NotificationAdminConfigurationDto(
    val channels: List<NotificationAdminChannelDto>,
    val categories: List<NotificationAdminCategoryDto>,
)

@Schema(name = "NotificationAdminChannel")
data class NotificationAdminChannelDto(
    val id: String,
    val title: String,
    val description: String,
    @field:Schema(description = "False when an administrator turned the channel off. A channel with no setting is enabled.")
    val enabled: Boolean,
    @field:Schema(
        description = "Whether the channel can deliver now. Anything but AVAILABLE means it is not attempted and hidden from users.",
        allowableValues = ["AVAILABLE", "DISABLED", "NOT_CONFIGURED", "INVALID_CONFIGURATION"],
    )
    val status: String,
    @field:Schema(description = "Safe code explaining the status, when there is one.", nullable = true)
    val reasonCode: String? = null,
    @field:Schema(
        description = "JSON Schema of the configuration (a flat object); absent when the channel has nothing to configure.",
        nullable = true,
    )
    val configurationSchema: JsonNode? = null,
    @field:Schema(description = "The stored configuration without its secret fields; an empty object when none is stored.")
    val values: JsonNode,
    @field:Schema(description = "For each secret field of the schema, whether a value is stored. Never the value.")
    val secrets: List<NotificationAdminSecretStateDto>,
)

@Schema(name = "NotificationAdminSecretState")
data class NotificationAdminSecretStateDto(
    val field: String,
    val configured: Boolean,
)

@Schema(name = "NotificationAdminCategory")
data class NotificationAdminCategoryDto(
    val id: String,
    val title: String,
    val description: String,
    @field:Schema(nullable = true)
    val subgroup: String? = null,
    val types: List<NotificationAdminTypeDto>,
)

@Schema(name = "NotificationAdminType")
data class NotificationAdminTypeDto(
    val id: String,
    val title: String,
    val description: String,
    @field:Schema(description = "False when an administrator turned the type off. A type with no setting is enabled.")
    val enabled: Boolean,
    val channels: List<NotificationAdminTypeChannelDto>,
)

@Schema(name = "NotificationAdminTypeChannel")
data class NotificationAdminTypeChannelDto(
    val channelId: String,
    @field:Schema(description = "False when no channel of this id is registered.")
    val registered: Boolean,
    @field:Schema(description = "Whether the channel can deliver now.")
    val available: Boolean,
    @field:Schema(description = "The default declared by the catalog.")
    val catalogDefault: Boolean,
    @field:Schema(description = "The default an administrator set for this pair; absent when none.", nullable = true)
    val instanceDefault: Boolean? = null,
    @field:Schema(description = "What applies to a user who made no choice: the instance default, else the catalog default.")
    val effectiveDefault: Boolean,
)

@Schema(name = "NotificationChannelUpdateRequest")
data class NotificationChannelUpdateRequest(
    @field:Schema(description = "Turns the channel on or off; absent keeps the current value.", nullable = true)
    val enabled: Boolean? = null,
    @field:Schema(
        description =
            "The configuration as a flat object. Absent leaves it unchanged. Non-secret fields are replaced by exactly " +
                "what is sent; a secret that is absent, null or empty keeps its stored value.",
        nullable = true,
    )
    val configuration: JsonNode? = null,
    @field:Schema(description = "Names of the secret fields to clear.")
    val clearSecrets: List<String> = emptyList(),
)

@Schema(name = "NotificationTypeUpdateRequest")
data class NotificationTypeUpdateRequest(
    @field:Schema(description = "Turns the type on or off; absent keeps the current value.", nullable = true)
    val enabled: Boolean? = null,
    val defaults: List<NotificationTypeDefaultChange> = emptyList(),
)

@Schema(name = "NotificationTypeDefaultChange")
data class NotificationTypeDefaultChange(
    val channelId: String,
    @field:Schema(description = "The instance default for the pair; null returns to the default of the catalog.", nullable = true)
    val enabled: Boolean? = null,
)

@Schema(name = "NotificationConfigurationError", description = "A rejected configuration: one error per field, never the value.")
data class NotificationConfigurationErrorDto(
    val message: String,
    val fieldErrors: List<NotificationConfigurationFieldErrorDto>,
)

@Schema(name = "NotificationConfigurationFieldError")
data class NotificationConfigurationFieldErrorDto(
    @field:Schema(description = "The name of the property in the schema.")
    val field: String,
    val code: String,
    @field:Schema(description = "Built from the schema, never from the submitted value.")
    val message: String,
)

/** A channel configuration that was refused. The message is fixed text: it never carries a submitted value. */
class NotificationConfigurationInvalidException(
    message: String,
    val fieldErrors: List<NotificationFieldError> = emptyList(),
) : RuntimeException(message)
