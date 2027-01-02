package io.whozoss.agentos.sdk.api.case

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegation

/**
 * Request body for `PUT /api/cases/{id}/confirmation-delegation`.
 *
 * Sets the case-level confirmation delegation, read only when the namespace setting is `PER_CASE`. A null
 * [confirmationDelegation] removes it, which reads as `DISALLOW`. A dedicated endpoint is needed because
 * `PUT /api/cases/{id}` reads an absent field as "keep the current value".
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseConfirmationDelegationRequest(
    val confirmationDelegation: ConfirmationDelegation? = null,
)
