package io.whozoss.agentos.sdk.api.project

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import java.util.UUID

/** A file location: a scope, the id of its owner and a path in it. */
@Schema(name = "ExchangeLocation")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ExchangeLocation(
    @field:Schema(description = "NAMESPACE or PROJECT (CASE is refused).")
    val scope: ExchangeScope,
    @field:Schema(description = "The namespace id for the NAMESPACE scope, the project id for the PROJECT scope.")
    val ownerId: UUID,
    @field:Schema(description = "Path of the file in the scope. May be blank on the target: the source path is then kept.")
    val path: String = "",
)

/** Body of `POST /api/exchange/file-moves` and `POST /api/exchange/file-moves/preview`. */
@Schema(name = "ExchangeFileMoveRequest")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ExchangeFileMoveRequest(
    val source: ExchangeLocation,
    val target: ExchangeLocation,
)

/** A case of the source scope whose messages mention the file to move. */
@Schema(name = "ReferencingCase")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ReferencingCase(
    val id: UUID,
    val title: String,
    val projectId: UUID? = null,
)

/** Cases that may reference the file to move: references in them may no longer work once it is moved. */
@Schema(name = "ExchangeFileMovePreview")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ExchangeFileMovePreview(
    val referencingCases: List<ReferencingCase> = emptyList(),
    val referencingCaseCount: Int = 0,
    @field:Schema(description = "True when more cases reference the file than the ones listed.")
    val truncated: Boolean = false,
)
