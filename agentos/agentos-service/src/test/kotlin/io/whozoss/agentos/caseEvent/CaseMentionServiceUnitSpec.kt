package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.notification.NotificationIds
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.membership.MemberItem
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationEventPublisher
import io.whozoss.agentos.sdk.notification.NotificationPublishReceipt
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import tools.jackson.databind.ObjectMapper
import java.util.UUID

class CaseMentionServiceUnitSpec :
    StringSpec({
        fun member(
            email: String,
            firstname: String? = null,
            lastname: String? = null,
        ) = MemberItem(
            id = UUID.randomUUID(),
            externalId = email,
            email = email,
            firstname = firstname,
            lastname = lastname,
            role = "MEMBER",
        )

        // ----- mentionedHandles ------------------------------------------------------------------------------

        "a handle is a word starting with @, at the start of the text or after a space" {
            mentionedHandles("@alice can you look, and @Bob too") shouldBe setOf("alice", "bob")
        }

        "an email address is not a mention" {
            mentionedHandles("write to alice@example.com") shouldBe emptySet()
        }

        "the punctuation that ends a sentence is not part of the handle" {
            mentionedHandles("thanks @alice. ok @bob, and @carol?") shouldBe setOf("alice", "bob", "carol")
        }

        // ----- mentionHandleOf: the same rule as memberHandle of the Angular client --------------------------

        "the handle is the email before its @" {
            mentionHandleOf(member("alice.smith@example.com")) shouldBe "alice.smith"
        }

        "the handle falls back to the name without spaces, then to the user id" {
            mentionHandleOf(member("", firstname = "Alice", lastname = "Smith")) shouldBe "AliceSmith"
            val nameless = member("")
            mentionHandleOf(nameless.copy(externalId = "")) shouldBe nameless.id.toString()
        }

        // ----- notifyMentions ---------------------------------------------------------------------------------

        val caseId = UUID.randomUUID()
        val namespaceId = UUID.randomUUID()
        val alice = member("alice@example.com")
        val bob = member("bob@example.com")
        val author = Actor(id = alice.id.toString(), displayName = "Alice", role = ActorRole.USER)

        /** Records what is published, and can be told to fail for some recipients. */
        class FakePublisher(
            private val failFor: Set<UUID> = emptySet(),
        ) : NotificationEventPublisher {
            val events = mutableListOf<NotificationEvent>()

            override fun publish(event: NotificationEvent): NotificationPublishReceipt {
                check(event.recipientUserId !in failFor) { "store down" }
                events += event
                return NotificationPublishReceipt(UUID.randomUUID(), duplicate = false)
            }
        }

        fun service(
            members: List<MemberItem>,
            publisher: NotificationEventPublisher,
        ): CaseMentionService {
            val permissions =
                mockk<PermissionService> {
                    every {
                        listUsersWithPermission(
                            EntityType.CASE,
                            caseId.toString(),
                            PermissionRelation.ADMIN,
                        )
                    } returns
                        emptyList()
                    every {
                        listUsersWithPermission(
                            EntityType.CASE,
                            caseId.toString(),
                            PermissionRelation.MEMBER,
                        )
                    } returns
                        members.map { it.id.toString() }
                }
            val users =
                mockk<UserService> {
                    every { findByIds(any(), any()) } returns
                        members.map {
                            User(
                                metadata = EntityMetadata(id = it.id),
                                externalId = it.externalId,
                                email = it.email,
                                firstname = it.firstname,
                                lastname = it.lastname,
                            )
                        }
                }
            val cases =
                mockk<CaseRepository> {
                    every { findByIds(listOf(caseId), any()) } returns
                        listOf(
                            Case(
                                metadata = EntityMetadata(id = caseId),
                                namespaceId = namespaceId,
                                title = "Roadmap",
                            ),
                        )
                }
            return CaseMentionService(permissions, users, publisher, cases, ObjectMapper())
        }

        "notifies the member a team message names, with who wrote it and the start of the message" {
            val publisher = FakePublisher()

            service(listOf(alice, bob), publisher)
                .notifyMentions(
                    caseId,
                    namespaceId,
                    author,
                    listOf(MessageContent.Text("hello @bob, the report is ready")),
                )

            val event = publisher.events.single()
            event.typeId shouldBe NotificationIds.CASE_MENTION
            event.recipientUserId shouldBe bob.id
            event.entity?.type shouldBe "Case"
            event.entity?.id shouldBe caseId
            event.variables["byName"].asText() shouldBe "Alice"
            event.variables["initiatorName"].asText() shouldBe "Alice"
            event.variables["byUserId"].asText() shouldBe alice.id.toString()
            event.variables["caseId"].asText() shouldBe caseId.toString()
            event.variables["namespaceId"].asText() shouldBe namespaceId.toString()
            event.variables["caseTitle"].asText() shouldBe "Roadmap"
            event.variables["rootCaseId"].asText() shouldBe caseId.toString()
            event.variables["rootCaseTitle"].asText() shouldBe "Roadmap"
            event.variables["snippet"].asText() shouldBe "hello @bob, the report is ready"
            event.idempotencyKey.startsWith("case.mention:$caseId:${bob.id}:") shouldBe true
        }

        "two messages naming the same member are two notifications" {
            val publisher = FakePublisher()
            val service = service(listOf(alice, bob), publisher)

            service.notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@bob first")))
            service.notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@bob second")))

            publisher.events
                .map { it.idempotencyKey }
                .toSet()
                .size shouldBe 2
        }

        "notifies a member named in a comment on a passage, not one named in the quoted passage" {
            val carol = member("carol@example.com")
            val publisher = FakePublisher()

            service(listOf(alice, bob, carol), publisher)
                .notifyMentions(
                    caseId,
                    namespaceId,
                    author,
                    listOf(
                        MessageContent.Annotation(
                            eventId = UUID.randomUUID(),
                            quote = "@carol wrote this part",
                            comment = "@bob can you check?",
                        ),
                    ),
                )

            publisher.events.map { it.recipientUserId } shouldBe listOf(bob.id)
            publisher.events
                .single()
                .variables["snippet"]
                .asText() shouldBe "@bob can you check?"
        }

        "never notifies the author of their own message" {
            val publisher = FakePublisher()

            service(listOf(alice, bob), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("note to self @alice")))

            publisher.events shouldBe emptyList()
        }

        "does not notify anybody for a name that is not a member of the case" {
            val publisher = FakePublisher()

            service(listOf(alice, bob), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@carol are you there")))

            publisher.events shouldBe emptyList()
        }

        "leaves out the agent a message is addressed to, even when a member has the same handle" {
            val publisher = FakePublisher()

            service(listOf(alice, bob), publisher)
                .notifyMentions(
                    caseId,
                    namespaceId,
                    author,
                    listOf(MessageContent.Text("@bob please review")),
                    ignoring = "Bob",
                )

            publisher.events shouldBe emptyList()
        }

        "a member whose notification fails does not stop the others" {
            val carol = member("carol@example.com")
            val publisher = FakePublisher(failFor = setOf(bob.id))

            service(listOf(alice, bob, carol), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@bob and @carol")))

            publisher.events.map { it.recipientUserId } shouldBe listOf(carol.id)
        }

        // ----- @all: the reserved handle that names every member but the author ------------------------------

        "@all notifies every member of the case but the author" {
            val carol = member("carol@example.com")
            val publisher = FakePublisher()

            service(listOf(alice, bob, carol), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@all the report is ready")))

            publisher.events.map { it.recipientUserId }.toSet() shouldBe setOf(bob.id, carol.id)
            publisher.events.size shouldBe 2
        }

        "a member named in addition to @all is notified once" {
            val carol = member("carol@example.com")
            val publisher = FakePublisher()

            service(listOf(alice, bob, carol), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@all @bob please start")))

            publisher.events.map { it.recipientUserId }.toSet() shouldBe setOf(bob.id, carol.id)
            publisher.events.size shouldBe 2
        }

        "@all is case-insensitive" {
            val carol = member("carol@example.com")

            for (text in listOf("@All hello", "@ALL hello")) {
                val publisher = FakePublisher()

                service(listOf(alice, bob, carol), publisher)
                    .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text(text)))

                publisher.events.map { it.recipientUserId }.toSet() shouldBe setOf(bob.id, carol.id)
                publisher.events.size shouldBe 2
            }
        }

        "@all still notifies the members when the message is addressed to an agent" {
            val carol = member("carol@example.com")
            val publisher = FakePublisher()

            service(listOf(alice, bob, carol), publisher)
                .notifyMentions(
                    caseId,
                    namespaceId,
                    author,
                    listOf(MessageContent.Text("@Architect @all look")),
                    ignoring = "Architect",
                )

            publisher.events.map { it.recipientUserId }.toSet() shouldBe setOf(bob.id, carol.id)
            publisher.events.size shouldBe 2
        }

        "@all notifies a guest of the case" {
            val guest = member("guest@example.com").copy(guest = true)
            val publisher = FakePublisher()

            service(listOf(alice, bob, guest), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@all welcome")))

            publisher.events.map { it.recipientUserId }.toSet() shouldBe setOf(bob.id, guest.id)
        }

        "a word that only starts like all does not broadcast" {
            val publisher = FakePublisher()

            service(listOf(alice, bob), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@allison are you there")))

            publisher.events shouldBe emptyList()
        }

        "@all followed by the punctuation of a sentence broadcasts" {
            val publisher = FakePublisher()

            service(listOf(alice, bob), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("thanks @all.")))

            publisher.events.map { it.recipientUserId } shouldBe listOf(bob.id)
        }

        "a failure to resolve the members never fails the message" {
            val permissions =
                mockk<PermissionService> {
                    every { listUsersWithPermission(any(), any(), any()) } throws IllegalStateException("store down")
                }
            val users = mockk<UserService>()
            val cases = mockk<CaseRepository>(relaxed = true)
            val publisher = FakePublisher()

            CaseMentionService(permissions, users, publisher, cases, ObjectMapper())
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@bob")))

            publisher.events shouldBe emptyList()
        }
    })
