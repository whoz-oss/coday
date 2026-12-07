package io.whozoss.agentos.notification

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationEntityReference
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import org.springframework.data.neo4j.core.schema.Id
import org.springframework.data.neo4j.core.schema.Node
import java.time.Instant
import java.util.UUID

/**
 * Spring Data Neo4j projection of [Notification]: `(:Notification)-[:TO_USER]->(:User)` and, for a case, `[:ABOUT]->(:Case)`.
 * The recipient id stays a scalar for the indexed lookup; the edges are written by the repository.
 */
@Node("Notification")
data class NotificationNode(
    @Id val id: String,
    val recipientUserId: String,
    val typeId: String,
    val entityType: String? = null,
    val entityId: String? = null,
    val variablesJson: String,
    val languageTag: String? = null,
    val createdAt: Instant,
    val expiresAt: Instant,
    val readAt: Instant? = null,
    val idempotencyKey: String,
    val resolvedAt: Instant? = null,
    val deletedAt: Instant? = null,
) {
    fun toDomain(objectMapper: ObjectMapper): Notification =
        Notification(
            id = UUID.fromString(id),
            recipientUserId = UUID.fromString(recipientUserId),
            typeId = NotificationTypeId(typeId),
            entity =
                if (entityType != null && entityId != null) {
                    NotificationEntityReference(entityType, UUID.fromString(entityId))
                } else {
                    null
                },
            variables = runCatching { objectMapper.readTree(variablesJson) }.getOrNull() ?: objectMapper.createObjectNode(),
            languageTag = languageTag,
            createdAt = createdAt,
            expiresAt = expiresAt,
            readAt = readAt,
            idempotencyKey = idempotencyKey,
            resolvedAt = resolvedAt,
            deletedAt = deletedAt,
        )

    companion object {
        fun fromDomain(
            notification: Notification,
            objectMapper: ObjectMapper,
        ): NotificationNode =
            NotificationNode(
                id = notification.id.toString(),
                recipientUserId = notification.recipientUserId.toString(),
                typeId = notification.typeId.value,
                entityType = notification.entity?.type,
                entityId = notification.entity?.id?.toString(),
                variablesJson = objectMapper.writeValueAsString(notification.variables),
                languageTag = notification.languageTag,
                createdAt = notification.createdAt,
                expiresAt = notification.expiresAt,
                readAt = notification.readAt,
                idempotencyKey = notification.idempotencyKey,
                resolvedAt = notification.resolvedAt,
                deletedAt = notification.deletedAt,
            )
    }
}

/** Spring Data Neo4j projection of [NotificationDelivery]: `(:NotificationDelivery)-[:FOR_NOTIFICATION]->(:Notification)`. */
@Node("NotificationDelivery")
data class NotificationDeliveryNode(
    @Id val id: String,
    val notificationId: String,
    val channelId: String,
    val status: String,
    val attempts: Int,
    val reasonCode: String? = null,
    val providerReference: String? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    fun toDomain(): NotificationDelivery =
        NotificationDelivery(
            id = UUID.fromString(id),
            notificationId = UUID.fromString(notificationId),
            channelId = NotificationChannelId(channelId),
            state = NotificationDeliveryState.valueOf(status),
            attempts = attempts,
            reasonCode = reasonCode,
            providerReference = providerReference,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )

    companion object {
        fun fromDomain(delivery: NotificationDelivery): NotificationDeliveryNode =
            NotificationDeliveryNode(
                id = delivery.id.toString(),
                notificationId = delivery.notificationId.toString(),
                channelId = delivery.channelId.value,
                status = delivery.state.name,
                attempts = delivery.attempts,
                reasonCode = delivery.reasonCode,
                providerReference = delivery.providerReference,
                createdAt = delivery.createdAt,
                updatedAt = delivery.updatedAt,
            )
    }
}

/**
 * Spring Data Neo4j projection of [NotificationPreference]: `(:NotificationPreference)-[:FOR_USER]->(:User)`.
 * Only ever written by [NotificationPreferenceNodeNeo4jRepository.upsert], so that the store stays sparse.
 */
@Node("NotificationPreference")
data class NotificationPreferenceNode(
    @Id val id: String,
    val userId: String,
    val typeId: String,
    val channelId: String,
    val enabled: Boolean,
    val modifiedAt: Instant,
) {
    fun toDomain(): NotificationPreference =
        NotificationPreference(
            userId = UUID.fromString(userId),
            typeId = NotificationTypeId(typeId),
            channelId = NotificationChannelId(channelId),
            enabled = enabled,
        )
}
