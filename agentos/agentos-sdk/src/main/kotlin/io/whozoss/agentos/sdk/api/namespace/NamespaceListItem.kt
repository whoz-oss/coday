package io.whozoss.agentos.sdk.api.namespace

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegation
import java.util.UUID

/**
 * HTTP response item returned by `GET /api/namespaces`.
 *
 * Carries the caller's effective [role] on each namespace in addition to the
 * namespace's own properties.
 *
 * Possible [role] values:
 * - `"SUPER-ADMIN"` — the caller has `isAdmin = true`; visible for every namespace
 * - `"ADMIN"`       — the caller holds a direct `[:ADMIN]` relation on the namespace
 * - `"MAINTAINER"`  — the caller holds a direct `[:MAINTAINER]` relation: configures the namespace's agents,
 *   prompts, skills, scheduled prompts and shared files, without administering it
 * - `"MEMBER"`      — the caller holds a direct `[:MEMBER]` relation
 *
 * The role is the caller's actual relation, so a client must not infer it from what the caller may do.
 *
 * [adminCaseListingEffective] is the resolved value of the namespace setting
 * [NamespaceDto.adminCaseListing] (override, else platform default), so a client does not need to know the default.
 *
 * [favorite] and [personal] are caller-relative: whether the caller starred the namespace, and whether it is the
 * caller's own personal namespace (`externalId == "user:<caller externalId>"`).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class NamespaceListItem(
    val id: UUID,
    val name: String,
    val description: String? = null,
    val configPath: String? = null,
    val externalId: String? = null,
    val defaultAgentName: String? = null,
    @field:Schema(
        description = "The caller's effective role on this namespace.",
        allowableValues = ["SUPER-ADMIN", "ADMIN", "MAINTAINER", "MEMBER"],
    )
    val role: String,
    @field:Schema(description = "Resolved cases admins see. Read-only.")
    val adminCaseListingEffective: AdminCaseListing? = null,
    @field:Schema(
        description =
            "Resolved confirmation delegation of the namespace (its own setting, else the platform default). " +
                "Read-only: the setting itself is on the namespace.",
    )
    val confirmationDelegationEffective: ConfirmationDelegation? = null,
    @field:Schema(description = "Whether the caller starred this namespace. Read-only, per user.")
    val favorite: Boolean = false,
    @field:Schema(
        description = "Whether this is the caller's personal namespace (externalId user:<caller externalId>). Read-only.",
    )
    val personal: Boolean = false,
)
