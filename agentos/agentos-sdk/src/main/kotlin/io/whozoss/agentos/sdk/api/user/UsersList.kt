package io.whozoss.agentos.sdk.api.user

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.sdk.api.common.CursorPaged
import io.whozoss.agentos.sdk.api.common.CursorPagination
import io.whozoss.agentos.sdk.api.common.ListMetadata
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import java.util.UUID

/** Request body of `POST /api/users/list` (SUPER_ADMIN only): active users sorted by `externalId` ascending. */
@Schema(name = "UsersListRequest")
@JsonIgnoreProperties(ignoreUnknown = true)
data class UsersListRequest(
    @field:Schema(description = CursorPagination.LIMIT_DESCRIPTION, nullable = true)
    @field:Min(1)
    @field:Max(CursorPagination.MAX_LIMIT)
    override val limit: Int? = null,
    @field:Schema(description = CursorPagination.NEXT_DESCRIPTION, nullable = true)
    override val next: String? = null,
    val filters: UsersListFilters? = null,
) : CursorPaged

/** Filters of [UsersListRequest] (its `filters` property) and body of `POST /api/users/count`; every filter that is set applies. */
@Schema(name = "UsersListFilters", description = "Filters of the users list, and body of the users count.")
@JsonIgnoreProperties(ignoreUnknown = true)
data class UsersListFilters(
    @field:Schema(description = "Only users with a direct ADMIN or MEMBER relation on this (non-removed) namespace", nullable = true)
    val namespaceId: UUID? = null,
    @field:Schema(
        description = "Case-insensitive literal substring match on email, externalId, firstname, lastname and the full name " +
            "('firstname lastname' or 'lastname firstname'). Blank means no filter.",
        nullable = true,
    )
    val fullText: String? = null,
)

/** Response of the users list. */
@Schema(name = "UsersListResponse")
@JsonIgnoreProperties(ignoreUnknown = true)
data class UsersListResponse(
    val data: List<UserDto>,
    val metadata: ListMetadata,
)
