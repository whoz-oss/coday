package io.whozoss.agentos.sdk.api.userGroup

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.util.UUID

/**
 * Request body for `POST /api/user-groups/{userGroupId}`.
 *
 * [userExternalIdsToAdd] and [userExternalIdsToRemove] are delta sets applied atomically; [agentIds] is the
 * **complete** desired set of deployed agents. Each set is bounded to [UserGroupLimits.MAX_IDS_PER_REQUEST_SET]
 * entries, and a roster that would exceed 50,000 members is rejected with 422.
 *
 * Member roles:
 * - **No change**: [adminExternalIds] is empty or omitted and no delta field is sent.
 * - **Replace**: [adminExternalIds] is non-empty and no delta field is sent; it is the complete set of ADMIN members,
 *   the others are demoted to MEMBER.
 * - **Delta**: [adminExternalIdsToAdd] and/or [adminExternalIdsToRemove] is non-null, even empty. Only the named
 *   members change role; demoting every admin therefore goes through [adminExternalIdsToRemove].
 *
 * A non-empty [adminExternalIds] with a delta field is rejected with 422, as is a member in both delta sets, an
 * "add" member also in [userExternalIdsToRemove], or an "add" member not on the roster after the update.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class UserGroupUpdateRequest(
    @field:NotBlank
    @field:Size(max = UserGroupLimits.MAX_NAME_LENGTH)
    val name: String,
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val userExternalIdsToAdd: Set<@NotBlank String> = emptySet(),
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val userExternalIdsToRemove: Set<@NotBlank String> = emptySet(),
    @field:Schema(
        description = "Complete desired set of member external IDs holding the ADMIN role (replace semantics): " +
            "members not listed are demoted to MEMBER. Applies only when non-empty: an omitted or empty set " +
            "changes no role (to demote every admin, send them in adminExternalIdsToRemove). " +
            "Every listed id must be a member after the update. Must stay empty when a delta field " +
            "(adminExternalIdsToAdd / adminExternalIdsToRemove) is sent.",
    )
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val adminExternalIds: Set<@NotBlank String> = emptySet(),
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val agentIds: Set<UUID> = emptySet(),
    @field:Schema(
        description = "Delta mode: member external IDs to promote to ADMIN; each must be a member after the update.",
        nullable = true,
    )
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val adminExternalIdsToAdd: Set<@NotBlank String>? = null,
    @field:Schema(
        description = "Delta mode: member external IDs to demote to MEMBER; a non-admin is left unchanged.",
        nullable = true,
    )
    @field:Size(max = UserGroupLimits.MAX_IDS_PER_REQUEST_SET)
    val adminExternalIdsToRemove: Set<@NotBlank String>? = null,
)
