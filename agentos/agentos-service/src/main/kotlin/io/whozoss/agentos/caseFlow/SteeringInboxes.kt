package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.agent.SteeringInbox
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The inbox of the run that takes messages now, by case id (issue #1785). [CaseServiceImpl] registers one for the run
 * of an [io.whozoss.agentos.agent.AgentSimple] and releases it when the run ends, so that [CaseSteeringController]
 * finds an inbox exactly while a run can take a message.
 */
@Component
class SteeringInboxes {
    private val inboxes = ConcurrentHashMap<UUID, SteeringInbox>()

    fun register(
        caseId: UUID,
        inbox: SteeringInbox,
    ) {
        inboxes[caseId] = inbox
    }

    fun find(caseId: UUID): SteeringInbox? = inboxes[caseId]

    /** Closes [inbox] and forgets it, unless a later run of the case has registered its own. */
    fun release(
        caseId: UUID,
        inbox: SteeringInbox,
    ) {
        inbox.close()
        inboxes.remove(caseId, inbox)
    }
}
