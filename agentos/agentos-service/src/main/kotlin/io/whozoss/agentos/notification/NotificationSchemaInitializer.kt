package io.whozoss.agentos.notification

import mu.KLogging
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.stereotype.Component

/**
 * Idempotent Neo4j schema initialiser of the notification nodes: the uniqueness that idempotency and sparse
 * preferences rely on, and the indexes behind the inbox, the cleanup and the preference lookup.
 */
@Component
@ConditionalOnExpression(NOTIFICATION_NEO4J_CONDITION)
class NotificationSchemaInitializer(
    private val neo4jClient: Neo4jClient,
) : ApplicationRunner {
    override fun run(args: ApplicationArguments) {
        STATEMENTS.forEach { (name, statement) ->
            neo4jClient.query(statement).run()
            logger.debug { "[NotificationSchema] '$name' ensured" }
        }
    }

    companion object : KLogging() {
        private val STATEMENTS =
            listOf(
                "notification_id_unique" to
                    "CREATE CONSTRAINT notification_id_unique IF NOT EXISTS " +
                    "FOR (n:Notification) REQUIRE n.id IS UNIQUE",
                "notification_idempotency_unique" to
                    "CREATE CONSTRAINT notification_idempotency_unique IF NOT EXISTS " +
                    "FOR (n:Notification) REQUIRE (n.recipientUserId, n.idempotencyKey) IS UNIQUE",
                "notification_recipient_created" to
                    "CREATE INDEX notification_recipient_created IF NOT EXISTS " +
                    "FOR (n:Notification) ON (n.recipientUserId, n.createdAt)",
                "notification_expires_at" to
                    "CREATE INDEX notification_expires_at IF NOT EXISTS FOR (n:Notification) ON (n.expiresAt)",
                "notification_idempotency_key" to
                    "CREATE INDEX notification_idempotency_key IF NOT EXISTS FOR (n:Notification) ON (n.idempotencyKey)",
                "notification_delivery_id_unique" to
                    "CREATE CONSTRAINT notification_delivery_id_unique IF NOT EXISTS " +
                    "FOR (d:NotificationDelivery) REQUIRE d.id IS UNIQUE",
                "notification_delivery_channel_unique" to
                    "CREATE CONSTRAINT notification_delivery_channel_unique IF NOT EXISTS " +
                    "FOR (d:NotificationDelivery) REQUIRE (d.notificationId, d.channelId) IS UNIQUE",
                "notification_preference_id_unique" to
                    "CREATE CONSTRAINT notification_preference_id_unique IF NOT EXISTS " +
                    "FOR (p:NotificationPreference) REQUIRE p.id IS UNIQUE",
                "notification_preference_triple_unique" to
                    "CREATE CONSTRAINT notification_preference_triple_unique IF NOT EXISTS " +
                    "FOR (p:NotificationPreference) REQUIRE (p.userId, p.typeId, p.channelId) IS UNIQUE",
                "notification_preference_user" to
                    "CREATE INDEX notification_preference_user IF NOT EXISTS " +
                    "FOR (p:NotificationPreference) ON (p.userId)",
                "notification_channel_setting_id_unique" to
                    "CREATE CONSTRAINT notification_channel_setting_id_unique IF NOT EXISTS " +
                    "FOR (s:NotificationChannelSetting) REQUIRE s.id IS UNIQUE",
                "notification_channel_setting_channel_unique" to
                    "CREATE CONSTRAINT notification_channel_setting_channel_unique IF NOT EXISTS " +
                    "FOR (s:NotificationChannelSetting) REQUIRE s.channelId IS UNIQUE",
                "notification_type_setting_id_unique" to
                    "CREATE CONSTRAINT notification_type_setting_id_unique IF NOT EXISTS " +
                    "FOR (s:NotificationTypeSetting) REQUIRE s.id IS UNIQUE",
                "notification_type_setting_type_unique" to
                    "CREATE CONSTRAINT notification_type_setting_type_unique IF NOT EXISTS " +
                    "FOR (s:NotificationTypeSetting) REQUIRE s.typeId IS UNIQUE",
            )
    }
}
