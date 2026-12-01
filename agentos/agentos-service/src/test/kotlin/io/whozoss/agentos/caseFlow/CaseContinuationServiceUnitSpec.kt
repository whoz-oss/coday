package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import org.springframework.security.access.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Unit tests for [CaseContinuationService], all driven through [CaseContinuationService.continueCase].
 *
 * **The world of a test** (`Fixture`): a `caller` who administers a source case of namespace `source` and reads
 * namespace `target`, who is not a guest, with a real [ExchangeStorageService] on a temp directory. A test changes
 * what it is about: the permissions, the guests, the cases the service can find, the events of the source.
 *
 * **What a test observes**: the fake `CaseService` records what the service did (`created`, `sent`, `deleted`), can
 * make each step fail (`createFailure`, `grantFailure`, `sendFailure`), and is strict: any call the service has no
 * business making (an edit, a runtime, a rewind of the source) fails the test.
 *
 * A refusal never creates a case, writes a file or sends a message.
 */
class CaseContinuationServiceUnitSpec :
    StringSpec({
        val sourceNamespace = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "Finance")
        val targetNamespace = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "Personal")
        val caller = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "caller", email = "caller@example.com", firstname = "Cal", lastname = "Ler")
        val author = Actor(id = caller.id.toString(), displayName = "Cal Ler", role = ActorRole.USER)
        val agent = Actor(id = UUID.randomUUID().toString(), displayName = "Helper", role = ActorRole.AGENT)
        val now = Instant.parse("2026-03-04T05:06:07Z")

        data class Sent(
            val caseId: UUID,
            val actor: Actor,
            val content: List<MessageContent>,
            val transcriptExisted: Boolean,
        )

        class Fixture {
            val mount: Path = Files.createTempDirectory("continuation-mount")
            val exchange =
                ExchangeStorageService(ExchangeStorageConfigProperties(mountRoot = mount.toString()), listOf(GitMetadataEntries()))

            val source =
                Case(
                    metadata = EntityMetadata(id = UUID.randomUUID(), created = Instant.parse("2026-01-02T03:04:05Z")),
                    namespaceId = sourceNamespace.id,
                    title = "Billing migration",
                    status = io.whozoss.agentos.sdk.caseFlow.CaseStatus.RUNNING,
                )

            /** The cases `findById` knows, by id; a removed one is only found `withRemoved`. */
            val cases = mutableMapOf(source.id to source)
            val namespaces = mutableMapOf(sourceNamespace.id to sourceNamespace, targetNamespace.id to targetNamespace)
            var events: List<CaseEvent> = emptyList()
            val guests = mutableSetOf<UUID>()

            val created = mutableListOf<Case>()
            val sent = mutableListOf<Sent>()
            val deleted = mutableListOf<UUID>()
            var createFailure: Throwable? = null
            var grantFailure: Throwable? = null
            var sendFailure: Throwable? = null

            val permissionService = mockk<PermissionService>()
            val caseGuestPolicy = mockk<CaseGuestPolicy>()
            val caseEventService = mockk<CaseEventService>()
            val namespaceService = mockk<NamespaceService>()
            val broadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true)
            val caseService: CaseService =
                mockk {
                    every { findById(any(), any()) } answers {
                        cases[firstArg()]?.takeIf { secondArg<Boolean>() || !it.metadata.removed }
                    }
                    every { create(any(), any()) } answers {
                        createFailure?.let { throw it }
                        firstArg<Case>().also {
                            created += it
                            cases[it.id] = it
                        }
                    }
                    every { addMessage(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                        sendFailure?.let { throw it }
                        val case = cases.getValue(firstArg())
                        val transcript = exchange.caseRoot(case.namespaceId, case.id, case.metadata.created).resolve("transcript.md")
                        sent += Sent(arg(0), arg(1), arg(2), Files.exists(transcript))
                    }
                    every { delete(any()) } answers {
                        deleted += firstArg<UUID>()
                        true
                    }
                }

            val service =
                CaseContinuationService(
                    caseService = caseService,
                    caseEventService = caseEventService,
                    namespaceService = namespaceService,
                    permissionService = permissionService,
                    caseGuestPolicy = caseGuestPolicy,
                    exchangeStorageService = exchange,
                    caseListUpdateBroadcaster = broadcaster,
                    clock = Clock.fixed(now, ZoneOffset.UTC),
                )

            init {
                every { namespaceService.findById(any(), any()) } answers { namespaces[firstArg()] }
                every { caseEventService.findByParent(any()) } answers { events }
                every { caseGuestPolicy.isGuest(any(), any()) } answers { firstArg<UUID>() in guests }
                every { permissionService.hasPermission(any(), any(), any(), any()) } returns true
                every { permissionService.grantPermission(any(), any(), any(), any()) } answers {
                    grantFailure?.let { throw it }
                    Unit
                }
            }

            fun namespacePermission(
                namespace: Namespace,
                action: Action,
                allowed: Boolean,
            ) {
                every {
                    permissionService.hasPermission(caller.id.toString(), EntityType.NAMESPACE, namespace.id.toString(), action)
                } returns allowed
            }

            fun casePermission(
                caseId: UUID,
                action: Action,
                allowed: Boolean,
            ) {
                every {
                    permissionService.hasPermission(caller.id.toString(), EntityType.CASE, caseId.toString(), action)
                } returns allowed
            }

            fun transcriptOf(case: Case): String =
                Files.readString(exchange.caseRoot(case.namespaceId, case.id, case.metadata.created).resolve("transcript.md"))

            fun transcriptExists(case: Case): Boolean =
                Files.exists(exchange.caseRoot(case.namespaceId, case.id, case.metadata.created).resolve("transcript.md"))

            fun message(
                actor: Actor,
                text: String,
                rerunOf: UUID? = null,
            ) = MessageEvent(
                namespaceId = sourceNamespace.id,
                caseId = source.id,
                actor = actor,
                content = listOf(MessageContent.Text(text)),
                rerunOf = rerunOf,
            )

            fun continueCase(
                target: UUID = targetNamespace.id,
                requested: UUID? = null,
            ) = service.continueCase(source.id, target, requested, caller)
        }

        // -------------------------------------------------------------------------
        // The case it creates
        // -------------------------------------------------------------------------

        "creates a case in the target namespace that continues the source, without any origin or parent" {
            val f = Fixture()

            val result = f.continueCase()

            val case = f.created.single()
            result.created shouldBe true
            result.case.id shouldBe case.id
            case.namespaceId shouldBe targetNamespace.id
            case.title shouldBe "Continued: Billing migration"
            case.continuedFromCaseId shouldBe f.source.id
            case.originCaseId shouldBe null
            case.parentCaseId shouldBe null
            case.runCostThreshold shouldBe null
        }

        "the title is capped at 80 characters" {
            val f = Fixture()
            f.cases[f.source.id] = f.source.copy(title = "t".repeat(200))

            f.continueCase()

            f.created.single().title shouldBe "Continued: " + "t".repeat(69)
        }

        "the caller is given ADMIN on the new case" {
            val f = Fixture()

            f.continueCase()

            verify(exactly = 1) {
                f.permissionService.grantPermission(
                    caller.id.toString(),
                    EntityType.CASE,
                    f.created.single().id.toString(),
                    PermissionRelation.ADMIN,
                )
            }
        }

        "the transcript is written at the case root before the handoff message, which is sent as the caller" {
            val f = Fixture()
            f.events = listOf(f.message(author, "Where do we stand?"))

            f.continueCase()

            val case = f.created.single()
            f.sent.single().also {
                it.caseId shouldBe case.id
                it.actor shouldBe Actor(id = caller.id.toString(), displayName = "Cal Ler", role = ActorRole.USER)
                it.transcriptExisted shouldBe true
                val text = (it.content.single() as MessageContent.Text).content
                text shouldContain "Billing migration"
                text shouldContain "/agentos/home?ns=${sourceNamespace.id}&case=${f.source.id}"
                text shouldContain "transcript.md"
            }
            f.transcriptOf(case) shouldContain "Where do we stand?"
            f.transcriptOf(case) shouldContain "- Source namespace: Finance"
            f.transcriptOf(case) shouldContain "- Transcript generated: $now"
        }

        "the clients are told that the case list of the target changed" {
            val f = Fixture()

            f.continueCase()

            verify(exactly = 1) { f.broadcaster.publishCaseCreated(targetNamespace.id) }
        }

        // -------------------------------------------------------------------------
        // Transcript content
        // -------------------------------------------------------------------------

        "the transcript follows the effective conversation: a re-run message replaces what it re-ran" {
            val f = Fixture()
            val original = f.message(author, "ORIGINAL QUESTION")
            val reply = f.message(agent, "ANSWER TO THE ORIGINAL")
            val rerun = f.message(author, "CORRECTED QUESTION", rerunOf = original.id)
            f.events = listOf(original, reply, rerun)

            f.continueCase()

            val transcript = f.transcriptOf(f.created.single())
            transcript shouldContain "CORRECTED QUESTION"
            transcript shouldNotContain "ORIGINAL QUESTION"
            transcript shouldNotContain "ANSWER TO THE ORIGINAL"
        }

        "a tool output of the source never reaches the new case" {
            val f = Fixture()
            f.events =
                listOf(
                    f.message(author, "hello"),
                    ToolResponseEvent(
                        namespaceId = sourceNamespace.id,
                        caseId = f.source.id,
                        toolRequestId = "r",
                        toolName = "T",
                        output = MessageContent.Text("SECRET-OUTPUT"),
                    ),
                    AgentFinishedEvent(namespaceId = sourceNamespace.id, caseId = f.source.id, agentId = UUID.randomUUID(), agentName = "A"),
                )

            f.continueCase()

            f.transcriptOf(f.created.single()) shouldNotContain "SECRET-OUTPUT"
        }

        "a guest author of the source is flagged in the transcript" {
            val f = Fixture()
            val guest = Actor(id = UUID.randomUUID().toString(), displayName = "Gus", role = ActorRole.USER)
            f.guests += UUID.fromString(guest.id)
            f.events = listOf(f.message(guest, "hi from a guest"), f.message(author, "hi from the admin"))

            f.continueCase()

            val transcript = f.transcriptOf(f.created.single())
            transcript shouldContain "**Gus (Guest)**"
            transcript shouldContain "**Cal Ler**"
        }

        "an empty source continues with a transcript that says so" {
            val f = Fixture()

            f.continueCase()

            f.transcriptOf(f.created.single()) shouldContain "_No messages._"
            f.sent.size shouldBe 1
        }

        // -------------------------------------------------------------------------
        // Refusals: nothing is created, written or sent
        // -------------------------------------------------------------------------

        "a guest of the source is refused" {
            val f = Fixture()
            f.guests += caller.id

            shouldThrow<AccessDeniedException> { f.continueCase() }

            f.created shouldBe emptyList()
            f.sent shouldBe emptyList()
        }

        "a caller who cannot read the target namespace is refused" {
            val f = Fixture()
            f.namespacePermission(targetNamespace, Action.READ, false)

            shouldThrow<AccessDeniedException> { f.continueCase() }

            f.created shouldBe emptyList()
            verify(exactly = 0) { f.permissionService.grantPermission(any(), any(), any(), any()) }
        }

        "an unknown target namespace is a not found, with its id" {
            val f = Fixture()
            val unknown = UUID.randomUUID()

            shouldThrow<ResourceNotFoundException> { f.continueCase(target = unknown) }.message shouldBe
                "Namespace not found: $unknown"

            f.created shouldBe emptyList()
        }

        "the namespace of the source itself is refused" {
            val f = Fixture()

            shouldThrow<BadRequestException> { f.continueCase(target = sourceNamespace.id) }

            f.created shouldBe emptyList()
        }

        "an unknown source is a not found" {
            val f = Fixture()
            f.cases.clear()

            shouldThrow<ResourceNotFoundException> { f.continueCase() }

            f.created shouldBe emptyList()
        }

        // -------------------------------------------------------------------------
        // Idempotence
        // -------------------------------------------------------------------------

        "the requested id is the id of the new case" {
            val f = Fixture()
            val requested = UUID.randomUUID()

            f.continueCase(requested = requested).case.id shouldBe requested
        }

        "a replay with the id of this continuation returns it, and creates nothing more" {
            val f = Fixture()
            val requested = UUID.randomUUID()
            val first = f.continueCase(requested = requested)

            val second = f.continueCase(requested = requested)

            second.created shouldBe false
            second.case.id shouldBe first.case.id
            f.created.size shouldBe 1
            f.sent.size shouldBe 1
            verify(exactly = 1) { f.permissionService.grantPermission(any(), any(), any(), any()) }
        }

        "an id used by an unrelated case is a conflict, and nothing is created" {
            val f = Fixture()
            val other = Case(namespaceId = targetNamespace.id)
            f.cases[other.id] = other

            shouldThrow<ConflictException> { f.continueCase(requested = other.id) }

            f.created shouldBe emptyList()
        }

        "the id of a continuation of another source, or into another namespace, is a conflict" {
            val f = Fixture()
            val ofAnotherSource = Case(namespaceId = targetNamespace.id, continuedFromCaseId = UUID.randomUUID())
            val elsewhere = Case(namespaceId = UUID.randomUUID(), continuedFromCaseId = f.source.id)
            f.cases[ofAnotherSource.id] = ofAnotherSource
            f.cases[elsewhere.id] = elsewhere

            shouldThrow<ConflictException> { f.continueCase(requested = ofAnotherSource.id) }
            shouldThrow<ConflictException> { f.continueCase(requested = elsewhere.id) }
        }

        "the id of a deleted continuation is a conflict: it is never resurrected" {
            val f = Fixture()
            val deleted =
                Case(
                    metadata = EntityMetadata(removed = true),
                    namespaceId = targetNamespace.id,
                    continuedFromCaseId = f.source.id,
                )
            f.cases[deleted.id] = deleted

            shouldThrow<ConflictException> { f.continueCase(requested = deleted.id) }

            f.created shouldBe emptyList()
        }

        "a continuation the caller cannot write is a conflict, not a leak" {
            val f = Fixture()
            val theirs = Case(namespaceId = targetNamespace.id, continuedFromCaseId = f.source.id)
            f.cases[theirs.id] = theirs
            f.casePermission(theirs.id, Action.WRITE, false)

            shouldThrow<ConflictException> { f.continueCase(requested = theirs.id) }
        }

        "when a concurrent call wins the creation with the same id, its case is returned" {
            val f = Fixture()
            val requested = UUID.randomUUID()
            val winner = Case(metadata = EntityMetadata(id = requested), namespaceId = targetNamespace.id, continuedFromCaseId = f.source.id)
            every { f.caseService.create(any(), any()) } answers {
                f.cases[requested] = winner
                throw ConflictException("Duplicate entity id: $requested")
            }

            val result = f.continueCase(requested = requested)

            result.created shouldBe false
            result.case shouldBe winner
            f.sent shouldBe emptyList()
        }

        "a duplicate id that is not this continuation stays a conflict" {
            val f = Fixture()
            f.createFailure = ConflictException("Duplicate entity id")

            shouldThrow<ConflictException> { f.continueCase(requested = UUID.randomUUID()) }
        }

        // -------------------------------------------------------------------------
        // Compensation
        // -------------------------------------------------------------------------

        "when the ADMIN grant fails the new case is deleted, nothing is written or sent, and the failure is thrown" {
            val f = Fixture()
            f.grantFailure = RuntimeException("Neo4j unavailable")

            shouldThrow<RuntimeException> { f.continueCase() }.message shouldBe "Neo4j unavailable"

            f.deleted shouldBe listOf(f.created.single().id)
            f.transcriptExists(f.created.single()) shouldBe false
            f.sent shouldBe emptyList()
        }

        "when the transcript cannot be written the new case is deleted and no message is sent" {
            val f = Fixture()
            val failing = mockk<ExchangeStorageService>()
            every { failing.caseRoot(any(), any(), any()) } returns f.mount.resolve("x")
            every { failing.writeNew(any(), any(), any(), any()) } throws java.io.IOException("disk full")
            val service =
                CaseContinuationService(
                    caseService = f.caseService,
                    caseEventService = f.caseEventService,
                    namespaceService = f.namespaceService,
                    permissionService = f.permissionService,
                    caseGuestPolicy = f.caseGuestPolicy,
                    exchangeStorageService = failing,
                    caseListUpdateBroadcaster = f.broadcaster,
                    clock = Clock.fixed(now, ZoneOffset.UTC),
                )

            shouldThrow<java.io.IOException> { service.continueCase(f.source.id, targetNamespace.id, null, caller) }

            f.deleted shouldBe listOf(f.created.single().id)
            f.sent shouldBe emptyList()
        }

        "when the handoff message cannot be sent the new case is deleted and the failure is thrown" {
            val f = Fixture()
            f.sendFailure = IllegalStateException("boom")

            shouldThrow<IllegalStateException> { f.continueCase() }.message shouldBe "boom"

            f.deleted shouldBe listOf(f.created.single().id)
            verify(exactly = 0) { f.broadcaster.publishCaseCreated(any()) }
        }

        "the original failure is thrown even when deleting the half-created case fails too" {
            val f = Fixture()
            f.grantFailure = RuntimeException("grant failed")
            every { f.caseService.delete(any()) } throws RuntimeException("delete also failed")

            shouldThrow<RuntimeException> { f.continueCase() }.message shouldBe "grant failed"
        }

        "a failure to create the case is thrown as is, and nothing else happens" {
            val f = Fixture()
            f.createFailure = IllegalStateException("boom")

            shouldThrow<IllegalStateException> { f.continueCase() }.message shouldBe "boom"

            f.sent shouldBe emptyList()
            verify(exactly = 0) { f.permissionService.grantPermission(any(), any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // The source is only read
        // -------------------------------------------------------------------------

        "the source is never edited, messaged, deleted nor run: it stays as it was" {
            val f = Fixture()
            f.events = listOf(f.message(author, "hello"))

            f.continueCase()

            // The case service is strict: an edit, a runtime or a rewind would have failed the call above.
            f.deleted shouldBe emptyList()
            f.sent.none { it.caseId == f.source.id } shouldBe true
            f.cases.getValue(f.source.id) shouldBe f.source
            verify(exactly = 0) { f.caseService.getCaseRuntime(any()) }
            verify(exactly = 0) { f.caseService.edit(any(), any()) }
        }
    })
