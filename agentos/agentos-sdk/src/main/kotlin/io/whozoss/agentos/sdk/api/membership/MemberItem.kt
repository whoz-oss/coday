package io.whozoss.agentos.sdk.api.membership

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

/**
 * A user holding a direct ADMIN or MEMBER relation on any shareable entity
 * (Namespace, Case, UserGroup, …).
 *
 * Returned by [MembershipApi.getMembers] and [MembershipApi.updateMembers].
 * Users with both ADMIN and MEMBER relations appear once with `role = "ADMIN"`.
 *
 * Possible [role] values: `"ADMIN"`, `"MEMBER"`.
 *
 * [guest] is only computed for case members: true when the user holds no role on the case's namespace (and is not a
 * super-admin). Always false for other entities.
 */
@Schema(name = "MemberItem")
@JsonIgnoreProperties(ignoreUnknown = true)
data class MemberItem(
    val id: UUID,
    val externalId: String,
    val email: String,
    val firstname: String? = null,
    val lastname: String? = null,
    @field:Schema(
        description = "The user's direct role on this entity.",
        allowableValues = ["ADMIN", "MEMBER"],
    )
    val role: String,
    @field:Schema(
        description =
            "Case members only: true when the user holds no role on the case's namespace (and is not a " +
                "super-admin). Always false for other entities.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val guest: Boolean = false,
)
