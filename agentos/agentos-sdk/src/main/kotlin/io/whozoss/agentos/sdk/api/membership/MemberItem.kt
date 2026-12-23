package io.whozoss.agentos.sdk.api.membership

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

/**
 * A user holding a direct ADMIN, MAINTAINER or MEMBER relation on any shareable entity
 * (Namespace, Case, UserGroup, …).
 *
 * Returned by [MembershipApi.getMembers] and [MembershipApi.updateMembers].
 * A user holds one relation per entity; should several ever coexist, the user appears once with the
 * strongest role (ADMIN > MAINTAINER > MEMBER).
 *
 * Possible [role] values: `"ADMIN"`, `"MAINTAINER"` (namespaces only), `"MEMBER"`.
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
        allowableValues = ["ADMIN", "MAINTAINER", "MEMBER"],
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
