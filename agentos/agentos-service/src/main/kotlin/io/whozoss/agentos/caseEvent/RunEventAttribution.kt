package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.actor.ActorRole
import java.util.UUID

/**
 * Stamps an event emitted by a run with the user the run acts for (see [io.whozoss.agentos.sdk.run.RunPrincipal]).
 *
 * One place instead of one line in every agent class: the runtime that stores the events of a run calls it, so an
 * event is attributed whichever agent implementation produced it. An event that already names a user keeps it, an
 * event of a kind that carries no such field (and any event plugins define) is returned unchanged, and so is a
 * message written by a user.
 */
internal fun CaseEvent.actingAs(userId: UUID?): CaseEvent =
    when {
        userId == null -> this
        this is WarnEvent -> if (actingUserId == null) copy(actingUserId = userId) else this
        this is ErrorEvent -> if (actingUserId == null) copy(actingUserId = userId) else this
        this is ToolRequestEvent -> if (actingUserId == null) copy(actingUserId = userId) else this
        this is ToolResponseEvent -> if (actingUserId == null) copy(actingUserId = userId) else this
        this is QuestionEvent -> if (actingUserId == null) copy(actingUserId = userId) else this
        this is AgentRunningEvent -> if (actingUserId == null) copy(actingUserId = userId) else this
        this is PendingConfirmationEvent ->
            copy(
                actingUserId = actingUserId ?: userId,
                principalUserId = principalUserId ?: userId,
            )
        this is ConfirmationResolvedEvent -> if (actingUserId == null) copy(actingUserId = userId) else this
        this is MessageEvent -> if (actor.role == ActorRole.AGENT && actingUserId == null) copy(actingUserId = userId) else this
        else -> this
    }
