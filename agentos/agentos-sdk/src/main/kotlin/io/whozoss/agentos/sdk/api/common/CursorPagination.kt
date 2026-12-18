package io.whozoss.agentos.sdk.api.common

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min

/** Page size bounds shared by the cursor-paged `POST .../list` endpoints; a `limit` outside them is rejected with 400. */
object CursorPagination {
    const val DEFAULT_LIMIT = 100
    const val MAX_LIMIT = 500L
    const val LIMIT_DESCRIPTION = "Page size, $DEFAULT_LIMIT when omitted"
    const val NEXT_DESCRIPTION =
        "Opaque cursor: the `metadata.next` of the previous response; omit for the first page. " +
            "Use it only with the filters it was issued for, otherwise rows are silently skipped."
}

/** Paging part of a cursor-paged list request; implementations carry the bounds and @Schema. */
interface CursorPaged {
    val limit: Int?
    val next: String?
}

/** Request body of a cursor-paged `POST .../list` endpoint that takes no filters. */
@Schema(name = "CursorPageRequest")
@JsonIgnoreProperties(ignoreUnknown = true)
data class CursorPageRequest(
    @field:Schema(description = CursorPagination.LIMIT_DESCRIPTION, nullable = true)
    @field:Min(1)
    @field:Max(CursorPagination.MAX_LIMIT)
    override val limit: Int? = null,
    @field:Schema(description = CursorPagination.NEXT_DESCRIPTION, nullable = true)
    override val next: String? = null,
) : CursorPaged

/** Paging metadata of a cursor-paged response. [next] is opaque: send it back unchanged, never parse it. */
@Schema(name = "ListMetadata")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ListMetadata(
    @field:Schema(description = "Cursor of the next page; null on the last page", nullable = true)
    val next: String?,
)

/** Response of the `.../count` endpoints. */
@Schema(name = "CountResponse")
@JsonIgnoreProperties(ignoreUnknown = true)
data class CountResponse(
    val totalCount: Long,
)
