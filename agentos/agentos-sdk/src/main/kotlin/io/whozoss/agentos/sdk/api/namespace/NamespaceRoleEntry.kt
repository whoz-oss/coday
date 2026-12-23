package io.whozoss.agentos.sdk.api.namespace

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank

/**
 * One (namespace, role) pair within a [SyncUserRolesRequest].
 *
 * [namespaceExternalId] must identify a known namespace; unknown IDs are silently
 * skipped by the service. [role] must be `"ADMIN"`, `"MAINTAINER"` or `"MEMBER"`; omitting a namespace
 * revokes the user's role on it.
 *
 * The sync can promote and revoke but never demote a Maintainer: `MEMBER` leaves a Maintainer as is, only
 * `MAINTAINER` sets the Maintainer role exactly, and `ADMIN` promotes from any lower role.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class NamespaceRoleEntry(
    @field:NotBlank
    val namespaceExternalId: String,
    @field:Schema(
        description = "Role to assign. Must be ADMIN, MAINTAINER or MEMBER. MEMBER does not demote a Maintainer.",
        allowableValues = ["ADMIN", "MAINTAINER", "MEMBER"],
    )
    @field:NotBlank
    val role: String,
)
