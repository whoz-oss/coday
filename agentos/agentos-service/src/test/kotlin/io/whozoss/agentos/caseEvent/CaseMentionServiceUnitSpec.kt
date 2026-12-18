package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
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

        "@all is a handle whatever its case, and keeps the trailing punctuation rules" {
            mentionedHandles("@all, @All and @ALL)") shouldBe setOf("all")
            mentionedHandles("ping @all.") shouldBe setOf("all")
            mentionedHandles("ping @allison") shouldBe setOf("allison")
            mentionedHandles("write to all@example.com") shouldBe emptySet()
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

        // ----- @all: every member of the case but the author --------------------------------------------------

        fun recipients(publisher: FakePublisher) = publisher.events.map { it.recipientUserId }

        "@all notifies every member of the case but the author" {
            val carol = member("carol@example.com")
            val publisher = FakePublisher()

            service(listOf(alice, bob, carol), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@all the report is ready")))

            recipients(publisher) shouldContainExactlyInAnyOrder listOf(bob.id, carol.id)
            publisher.events.all { it.typeId == NotificationIds.CASE_MENTION && it.entity?.id == caseId } shouldBe true
        }

        "@all ignores the case and the punctuation that ends a sentence" {
            val carol = member("carol@example.com")
            for (text in listOf("@All hi", "@ALL hi", "hello @all.", "hello @all, hi", "(is that ok @all?)")) {
                val publisher = FakePublisher()

                service(listOf(alice, bob, carol), publisher)
                    .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text(text)))

                recipients(publisher) shouldContainExactlyInAnyOrder listOf(bob.id, carol.id)
            }
        }

        "@all together with a named member, or twice, gives one notification per person" {
            val carol = member("carol@example.com")
            val publisher = FakePublisher()

            service(listOf(alice, bob, carol), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@all @all @bob")))

            recipients(publisher) shouldContainExactlyInAnyOrder listOf(bob.id, carol.id)
        }

        "@all never notifies the author, even when the author is the only other mention" {
            val publisher = FakePublisher()

            service(listOf(alice, bob), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@all @alice")))

            recipients(publisher) shouldBe listOf(bob.id)
        }

        "@all alone in a case where the author is the only member notifies nobody" {
            val publisher = FakePublisher()

            service(listOf(alice), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@all anybody here")))

            publisher.events shouldBe emptyList()
        }

        "a handle that merely starts with all is not a broadcast" {
            val carol = member("carol@example.com")
            val publisher = FakePublisher()

            service(listOf(alice, bob, carol), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@allison and all@example.com")))

            publisher.events shouldBe emptyList()
        }

        "@all in the comment of a passage is a broadcast, not in the quoted passage" {
            val carol = member("carol@example.com")

            val inComment = FakePublisher()
            service(listOf(alice, bob, carol), inComment)
                .notifyMentions(
                    caseId,
                    namespaceId,
                    author,
                    listOf(MessageContent.Annotation(eventId = UUID.randomUUID(), quote = "x", comment = "@all look")),
                )
            recipients(inComment) shouldContainExactlyInAnyOrder listOf(bob.id, carol.id)

            val inQuote = FakePublisher()
            service(listOf(alice, bob, carol), inQuote)
                .notifyMentions(
                    caseId,
                    namespaceId,
                    author,
                    listOf(MessageContent.Annotation(eventId = UUID.randomUUID(), quote = "@all", comment = "look")),
                )
            inQuote.events shouldBe emptyList()
        }

        "@all keeps working when the message is addressed to an agent" {
            val carol = member("carol@example.com")
            val publisher = FakePublisher()

            service(listOf(alice, bob, carol), publisher)
                .notifyMentions(
                    caseId,
                    namespaceId,
                    author,
                    listOf(MessageContent.Text("@Dev @all please review")),
                    ignoring = "Dev",
                )

            recipients(publisher) shouldContainExactlyInAnyOrder listOf(bob.id, carol.id)
        }

        "@all still broadcasts when the addressed agent is itself named all" {
            val carol = member("carol@example.com")
            val publisher = FakePublisher()

            service(listOf(alice, bob, carol), publisher)
                .notifyMentions(
                    caseId,
                    namespaceId,
                    author,
                    listOf(MessageContent.Text("@all hi")),
                    ignoring = "all",
                )

            recipients(publisher) shouldContainExactlyInAnyOrder listOf(bob.id, carol.id)
        }

        "a member whose handle is all is notified once by @all, as everybody else" {
            val allMember = member("all@example.com")
            val publisher = FakePublisher()

            service(listOf(alice, bob, allMember), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@all hi")))

            recipients(publisher) shouldContainExactlyInAnyOrder listOf(bob.id, allMember.id)
        }

        "@all never notifies anybody outside the case, guests who are members included" {
            val guest = member("guest@example.com")
            val outsider = member("outsider@example.com")
            val publisher = FakePublisher()

            service(listOf(alice, bob, guest), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@all hi")))

            recipients(publisher) shouldContainExactlyInAnyOrder listOf(bob.id, guest.id)
            (outsider.id in recipients(publisher)) shouldBe false
        }

        "a member whose notification fails does not stop an @all broadcast" {
            val carol = member("carol@example.com")
            val publisher = FakePublisher(failFor = setOf(bob.id))

            service(listOf(alice, bob, carol), publisher)
                .notifyMentions(caseId, namespaceId, author, listOf(MessageContent.Text("@all hi")))

            recipients(publisher) shouldBe listOf(carol.id)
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
