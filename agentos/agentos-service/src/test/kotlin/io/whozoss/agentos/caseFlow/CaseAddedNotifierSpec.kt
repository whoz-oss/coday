package io.whozoss.agentos.caseFlow

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.notification.NotificationIds
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationEventPublisher
import io.whozoss.agentos.sdk.notification.NotificationPublishReceipt
import io.whozoss.agentos.user.User
import java.util.UUID

class CaseAddedNotifierSpec :
    StringSpec({
        val caseId = UUID.randomUUID()
        val namespaceId = UUID.randomUUID()
        val case = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId, title = "Quarterly plan")
        val initiator =
            User(
                metadata = EntityMetadata(id = UUID.randomUUID()),
                externalId = "ada@example.com",
                email = "ada@example.com",
                firstname = "Ada",
                lastname = "Lovelace",
            )
        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()

        fun notifier(publisher: NotificationEventPublisher) = CaseAddedNotifier(publisher, ObjectMapper())

        "publishes one case.added event per added user, carrying the case, the role and the initiator" {
            val events = mutableListOf<NotificationEvent>()
            val publisher =
                NotificationEventPublisher { event ->
                    events += event
                    NotificationPublishReceipt(UUID.randomUUID(), duplicate = false)
                }

            notifier(publisher).notifyAdded(case, initiator, mapOf(alice to PermissionRelation.MEMBER, bob to PermissionRelation.ADMIN))

            events.map { it.recipientUserId to it.variables.get("role").asText() }.toSet() shouldBe
                setOf(alice to "MEMBER", bob to "ADMIN")
            val event = events.first { it.recipientUserId == alice }
            event.typeId shouldBe NotificationIds.CASE_ADDED
            event.entity?.type shouldBe "Case"
            event.entity?.id shouldBe caseId
            event.variables.get("caseId").asText() shouldBe caseId.toString()
            event.variables.get("namespaceId").asText() shouldBe namespaceId.toString()
            event.variables.get("caseTitle").asText() shouldBe "Quarterly plan"
            event.variables.get("initiatorUserId").asText() shouldBe initiator.id.toString()
            event.variables.get("initiatorName").asText() shouldBe "Ada Lovelace"
        }

        "the idempotency key names the case, the recipient and the operation" {
            val captured = slot<NotificationEvent>()
            val publisher = mockk<NotificationEventPublisher>()
            every { publisher.publish(capture(captured)) } returns NotificationPublishReceipt(UUID.randomUUID(), false)
            val operationId = UUID.randomUUID()

            notifier(publisher).notifyAdded(case, initiator, mapOf(alice to PermissionRelation.MEMBER), operationId)

            captured.captured.idempotencyKey shouldBe "case.added:$caseId:$alice:$operationId"
        }

        "the initiator is never notified, even when present in the map" {
            val publisher = mockk<NotificationEventPublisher>()
            every { publisher.publish(any()) } returns NotificationPublishReceipt(UUID.randomUUID(), false)

            notifier(publisher).notifyAdded(
                case,
                initiator,
                mapOf(initiator.id to PermissionRelation.ADMIN, alice to PermissionRelation.MEMBER),
            )

            verify(exactly = 1) { publisher.publish(any()) }
            verify(exactly = 0) { publisher.publish(match { it.recipientUserId == initiator.id }) }
        }

        "nobody is notified when nobody was added" {
            val publisher = mockk<NotificationEventPublisher>()

            notifier(publisher).notifyAdded(case, initiator, emptyMap())

            verify(exactly = 0) { publisher.publish(any()) }
        }

        "a failing publication does not prevent the others, and nothing is thrown" {
            val published = mutableListOf<UUID>()
            val publisher =
                NotificationEventPublisher { event ->
                    if (event.recipientUserId == alice) error("store down")
                    published += event.recipientUserId
                    NotificationPublishReceipt(UUID.randomUUID(), false)
                }

            notifier(publisher).notifyAdded(case, initiator, mapOf(alice to PermissionRelation.MEMBER, bob to PermissionRelation.MEMBER))

            published shouldBe listOf(bob)
        }

        "the name falls back to the e-mail, then to the external id, when the user has no name" {
            val captured = mutableListOf<String>()
            val publisher =
                NotificationEventPublisher { event ->
                    captured += event.variables.get("initiatorName").asText()
                    NotificationPublishReceipt(UUID.randomUUID(), false)
                }
            val noName = initiator.copy(firstname = null, lastname = null)
            val noEmail = noName.copy(email = "", externalId = "ext-1")

            notifier(publisher).notifyAdded(case, noName, mapOf(alice to PermissionRelation.MEMBER))
            notifier(publisher).notifyAdded(case, noEmail, mapOf(alice to PermissionRelation.MEMBER))

            captured shouldBe listOf("ada@example.com", "ext-1")
        }
    })
