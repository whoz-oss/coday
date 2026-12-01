package io.whozoss.agentos.sdk.api.case

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant

/**
 * A raised hand: an invited agent that spotted something worth the attention of the people of the case. Listed by
 * `GET /api/cases/{caseId}/hand-raises` and pushed on the `case-hand-raises` frame of the event stream.
 */
@Schema(name = "CaseHandRaiseItem")
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseHandRaiseItem(
    @field:Schema(description = "Exact name of the agent that raised its hand.")
    val agentName: String,
    @field:Schema(description = "One concise sentence, in the language of the conversation, saying why.")
    val reason: String,
    @field:Schema(description = "When the hand was first raised.")
    val raisedAt: Instant,
)
