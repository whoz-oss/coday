package io.whozoss.agentos.notification

import io.whozoss.agentos.sdk.notification.NotificationCategoryId
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import java.time.Duration

/**
 * Identifiers of what the service itself contributes to the notification catalog.
 *
 * Producers may import the type ids they publish (for example [CASE_ADDED]); they never name a channel.
 */
object NotificationIds {
    /** The persisted inbox, always registered by the service. */
    val IN_APP = NotificationChannelId("in-app")

    /** Declared by the catalog for `case.added` but not registered yet: invisible until an e-mail channel exists. */
    val EMAIL = NotificationChannelId("email")

    val SHARED_CASES = NotificationCategoryId("shared-cases")

    /** Runs the recipient started. */
    val MY_AGENTS = NotificationCategoryId("my-agents")

    /** A user was added to a case. */
    val CASE_ADDED = NotificationTypeId("case.added")

    /** A user was mentioned with @ in a shared case. */
    val CASE_MENTION = NotificationTypeId("case.mention")

    /** An agent waits for the answer of the recipient. */
    val AGENT_QUESTION = NotificationTypeId("agent.question")

    /** An agent waits for the recipient to approve an action. */
    val AGENT_CONFIRMATION_REQUIRED = NotificationTypeId("agent.confirmation_required")

    /** An agent finished the turn the recipient started. */
    val AGENT_FINISHED = NotificationTypeId("agent.finished")

    /** The turn the recipient started stopped on an error. */
    val AGENT_ERROR = NotificationTypeId("agent.error")
}

/** How long an inbox record lives, read or not, from its creation. */
val INBOX_RETENTION: Duration = Duration.ofDays(30)

/** Bean condition shared by everything that needs the Neo4j-backed repositories. */
internal const val NOTIFICATION_NEO4J_CONDITION =
    "'\${agentos.persistence.mode:embedded-neo4j}' == 'neo4j' " +
        "or '\${agentos.persistence.mode:embedded-neo4j}' == 'embedded-neo4j'"
