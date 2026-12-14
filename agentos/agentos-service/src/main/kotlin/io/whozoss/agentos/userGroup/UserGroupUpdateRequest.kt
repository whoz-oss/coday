package io.whozoss.agentos.userGroup

import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.sdk.api.userGroup.UserGroupLimits
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.util.*

@Schema(name = "UserGroupUpdateRequest")
data class UserGroupUpdateRequest(
    @field:NotBlank
    @field:Size(max = UserGroupLimits.MAX_NAME_LENGTH)
    val name: String,
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val userExternalIdsToAdd: Set<@NotBlank String> = emptySet(),
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val userExternalIdsToRemove: Set<@NotBlank String> = emptySet(),
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val adminExternalIds: Set<@NotBlank String> = emptySet(),
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val agentIds: Set<UUID> = emptySet(),
    /**
     * Delta mode when either this or [adminExternalIdsToRemove] is non-null; an empty [adminExternalIds] with no
     * delta field changes no role. See the SDK request.
     */
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val adminExternalIdsToAdd: Set<@NotBlank String>? = null,
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val adminExternalIdsToRemove: Set<@NotBlank String>? = null,
)
