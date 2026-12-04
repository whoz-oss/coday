package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEventType

/**
 * The case events the global stream ([GlobalCaseEventSseController]) lets through, everything else (message tokens, tool I/O, etc.)
 * being dropped: a filter of the live UI stream.
 *
 * This is **not** the notification catalog: the user-facing alerts are notifications of the catalog, produced from the stored
 * events by `CaseEventNotifier` (see the design of the notifications). The Companion no longer reads these frames; they stay on the
 * stream for live UI.
 */
val NOTIFIABLE_EVENT_TYPES: Set<CaseEventType> =
    setOf(
        CaseEventType.PENDING_CONFIRMATION,
        CaseEventType.CONFIRMATION_RESOLVED,
        CaseEventType.QUESTION,
        CaseEventType.ANSWER,
        CaseEventType.AGENT_FINISHED,
        CaseEventType.ERROR,
    )

fun CaseEvent.isNotifiable(): Boolean = type in NOTIFIABLE_EVENT_TYPES
