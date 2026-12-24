package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.exchange.ExchangeCapabilityService
import io.whozoss.agentos.exchange.ExchangeRootResolver
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.exchange.ResolvedExchangeRoot
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.user.User
import org.springframework.security.access.AccessDeniedException
import java.io.IOException
import java.io.RandomAccessFile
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
            val projectAccessPolicy = mockk<ProjectAccessPolicy>()

            /** Where the files of the source live: its own case root, unless a test says another directory owns them. */
            var sourceRoot: (Case) -> ResolvedExchangeRoot = { case ->
                ResolvedExchangeRoot(exchange.caseRoot(case.namespaceId, case.id, case.metadata.created), case.id)
            }
            val exchangeRootResolver =
                mockk<ExchangeRootResolver> {
                    every { resolve(any<Case>()) } answers { sourceRoot(firstArg()) }
                }
            val exchangeCapabilityService = mockk<ExchangeCapabilityService>(relaxed = true)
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

            fun newService(storage: ExchangeStorageService = exchange) =
                CaseContinuationService(
                    caseService = caseService,
                    caseEventService = caseEventService,
                    namespaceService = namespaceService,
                    permissionService = permissionService,
                    caseGuestPolicy = caseGuestPolicy,
                    exchangeStorageService = storage,
                    exchangeRootResolver = exchangeRootResolver,
                    exchangeCapabilityService = exchangeCapabilityService,
                    caseListUpdateBroadcaster = broadcaster,
                    clock = Clock.fixed(now, ZoneOffset.UTC),
                    projectAccessPolicy = projectAccessPolicy,
                )

            val service = newService()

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
                includeFiles: Boolean = false,
            ) = service.continueCase(source.id, target, requested, includeFiles, caller)

            /** Puts a file in the files of the source, where the files panel of the source shows it. */
            fun sourceFile(
                path: String,
                content: String = path,
            ) {
                exchange.writeNew(
                    sourceRoot(source).path,
                    path,
                    content.toByteArray(),
                    ExchangeScope.CASE,
                )
            }

            fun targetFile(
                case: Case,
                path: String,
            ): Path = exchange.caseRoot(case.namespaceId, case.id, case.metadata.created).resolve(path)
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
                text shouldContain "(agentos://case/${f.source.id})"
                text shouldNotContain "/agentos/home"
                text shouldContain "transcript.md"
            }
            f.transcriptOf(case) shouldContain "Where do we stand?"
            f.transcriptOf(case) shouldContain "- Source case: [Billing migration](agentos://case/${f.source.id})"
            f.transcriptOf(case) shouldContain "- Source namespace: Finance"
            f.transcriptOf(case) shouldContain "- Transcript generated: $now"
        }

        "the clients are told that the case list of the target changed" {
            val f = Fixture()

            f.continueCase()

            verify(exactly = 1) { f.broadcaster.publishCaseCreated(targetNamespace.id) }
        }

        // -------------------------------------------------------------------------
        // Projects: a continuation stays in the project of its source, in the same namespace
        // -------------------------------------------------------------------------

        "a project case continued in its own namespace stays in its project" {
            val f = Fixture()
            val projectId = UUID.randomUUID()
            f.cases[f.source.id] = f.source.copy(projectId = projectId)
            every { f.projectAccessPolicy.canContribute(caller.id, projectId) } returns true

            val result = f.continueCase(target = sourceNamespace.id)

            result.case.projectId shouldBe projectId
            f.created.single().projectId shouldBe projectId
            f.created.single().namespaceId shouldBe sourceNamespace.id
        }

        "a project case continued in another namespace is a namespace-level case, and no project right is asked" {
            val f = Fixture()
            f.cases[f.source.id] = f.source.copy(projectId = UUID.randomUUID())

            f.continueCase(target = targetNamespace.id)

            f.created.single().projectId shouldBe null
            verify(exactly = 0) { f.projectAccessPolicy.canContribute(any(), any()) }
        }

        "a namespace-level case continued in its own namespace stays at the namespace level" {
            val f = Fixture()

            f.continueCase(target = sourceNamespace.id)

            f.created.single().projectId shouldBe null
            verify(exactly = 0) { f.projectAccessPolicy.canContribute(any(), any()) }
        }

        "a caller who cannot contribute to the project of the source cannot continue it in its namespace, and nothing is written" {
            val f = Fixture()
            val projectId = UUID.randomUUID()
            f.cases[f.source.id] = f.source.copy(projectId = projectId)
            every { f.projectAccessPolicy.canContribute(caller.id, projectId) } returns false

            shouldThrow<AccessDeniedException> { f.continueCase(target = sourceNamespace.id) }

            f.created shouldBe emptyList()
            f.sent shouldBe emptyList()
            verify(exactly = 0) { f.permissionService.grantPermission(any(), any(), any(), any()) }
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

        "continues in the namespace of the source" {
            val f = Fixture()
            f.events = listOf(f.message(author, "Where do we stand?"))

            val result = f.continueCase(target = sourceNamespace.id)

            val case = f.created.single()
            result.created shouldBe true
            case.namespaceId shouldBe sourceNamespace.id
            case.continuedFromCaseId shouldBe f.source.id
            case.id shouldNotBe f.source.id
            verify(exactly = 1) {
                f.permissionService.grantPermission(
                    caller.id.toString(),
                    EntityType.CASE,
                    case.id.toString(),
                    PermissionRelation.ADMIN,
                )
            }
            f.transcriptOf(case) shouldContain "Where do we stand?"
            f.sent.single().caseId shouldBe case.id
            verify(exactly = 1) { f.broadcaster.publishCaseCreated(sourceNamespace.id) }
            f.cases.getValue(f.source.id) shouldBe f.source
        }

        "a replay with the same requested id in the namespace of the source returns the same case" {
            val f = Fixture()
            val requested = UUID.randomUUID()
            val first = f.continueCase(target = sourceNamespace.id, requested = requested)

            val second = f.continueCase(target = sourceNamespace.id, requested = requested)

            second.created shouldBe false
            second.case.id shouldBe first.case.id
            f.created.size shouldBe 1
            f.sent.size shouldBe 1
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
            val service = f.newService(failing)

            shouldThrow<java.io.IOException> { service.continueCase(f.source.id, targetNamespace.id, null, false, caller) }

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

        // -------------------------------------------------------------------------
        // The files of the source
        // -------------------------------------------------------------------------

        "with includeFiles the files are copied, folders and content included, but never repo/, and the transcript lists them" {
            val f = Fixture()
            f.sourceFile("a.txt", "alpha")
            f.sourceFile("docs/b.md", "bravo")
            f.sourceFile("repo/c.kt", "charlie")
            f.sourceFile("Repo/d.kt", "delta")

            f.continueCase(includeFiles = true)

            val case = f.created.single()
            Files.readString(f.targetFile(case, "a.txt")) shouldBe "alpha"
            Files.readString(f.targetFile(case, "docs/b.md")) shouldBe "bravo"
            Files.exists(f.targetFile(case, "repo")) shouldBe false
            Files.exists(f.targetFile(case, "Repo")) shouldBe false
            val transcript = f.transcriptOf(case)
            transcript shouldContain "## Files copied from the source case"
            transcript shouldContain "- `a.txt`"
            transcript shouldContain "- `docs/b.md`"
            transcript shouldNotContain "c.kt"
            transcript shouldNotContain "d.kt"
            transcript shouldNotContain "were not copied"
        }

        "the files are copied before the transcript and the handoff message, so the agent finds them" {
            val f = Fixture()
            f.sourceFile("a.txt")

            f.continueCase(includeFiles = true)

            f.sent.single().transcriptExisted shouldBe true
            Files.exists(f.targetFile(f.created.single(), "a.txt")) shouldBe true
        }

        "without includeFiles no file is copied, the files of the source are not even resolved, and the transcript says so" {
            val f = Fixture()
            f.sourceFile("a.txt")

            f.continueCase(includeFiles = false)

            val case = f.created.single()
            Files.exists(f.targetFile(case, "a.txt")) shouldBe false
            f.transcriptOf(case) shouldContain "The files of the source case were not copied."
            verify(exactly = 0) { f.exchangeRootResolver.resolve(any<Case>()) }
        }

        "a source without files says so in the transcript" {
            val f = Fixture()

            f.continueCase(includeFiles = true)

            f.transcriptOf(f.created.single()) shouldContain "_The source case had no files._"
        }

        "the files of the source stay, byte for byte, and its transcript is not touched" {
            val f = Fixture()
            f.sourceFile("a.txt", "alpha")
            f.sourceFile("docs/b.md", "bravo")
            val before = Files.readAllBytes(f.sourceRoot(f.source).path.resolve("docs/b.md"))

            f.continueCase(includeFiles = true)

            Files.readString(f.sourceRoot(f.source).path.resolve("a.txt")) shouldBe "alpha"
            Files.readAllBytes(f.sourceRoot(f.source).path.resolve("docs/b.md")).contentEquals(before) shouldBe true
            Files.exists(f.sourceRoot(f.source).path.resolve("transcript.md")) shouldBe false
        }

        "a transcript.md of the source is stored as previous-transcript.md, and the new transcript.md is the generated one" {
            val f = Fixture()
            f.sourceFile("transcript.md", "THE OLD TRANSCRIPT")
            f.sourceFile("previous-transcript.md", "AN OLDER ONE")

            f.continueCase(includeFiles = true)

            val case = f.created.single()
            Files.readString(f.targetFile(case, "previous-transcript.md")) shouldBe "AN OLDER ONE"
            Files.readString(f.targetFile(case, "previous-transcript-2.md")) shouldBe "THE OLD TRANSCRIPT"
            val transcript = f.transcriptOf(case)
            transcript shouldContain "# Transcript of \"Billing migration\""
            transcript shouldNotContain "THE OLD TRANSCRIPT"
            transcript shouldContain "- `transcript.md` (stored as `previous-transcript-2.md`)"
            transcript shouldContain "- `previous-transcript.md`"
        }

        "files over 50 MiB are refused with a 422, and nothing is created" {
            val f = Fixture()
            val root = f.sourceRoot(f.source).path
            Files.createDirectories(root)
            // A sparse file: it weighs 51 MiB for the service, not on the disk.
            RandomAccessFile(root.resolve("big.bin").toFile(), "rw").use { it.setLength(51L * 1024 * 1024) }

            val failure = shouldThrow<UnprocessableEntityException> { f.continueCase(includeFiles = true) }

            failure.message shouldBe
                "The files of this case total 51 MB, above the 50 MB limit. Continue without copying the files."
            f.created shouldBe emptyList()
            f.sent shouldBe emptyList()
            verify(exactly = 0) { f.permissionService.grantPermission(any(), any(), any(), any()) }
        }

        "files of exactly 50 MiB are copied, and the same files are not looked at without includeFiles" {
            val f = Fixture()
            val root = f.sourceRoot(f.source).path
            Files.createDirectories(root)
            RandomAccessFile(root.resolve("limit.bin").toFile(), "rw").use { it.setLength(CaseContinuationService.MAX_COPIED_BYTES) }

            f.continueCase(includeFiles = true)

            Files.size(f.targetFile(f.created.single(), "limit.bin")) shouldBe CaseContinuationService.MAX_COPIED_BYTES
        }

        "a checkout in repo/ never counts towards the limit" {
            val f = Fixture()
            val root = f.sourceRoot(f.source).path
            Files.createDirectories(root.resolve("repo"))
            RandomAccessFile(root.resolve("repo/huge.bin").toFile(), "rw").use { it.setLength(80L * 1024 * 1024) }
            f.sourceFile("a.txt")

            f.continueCase(includeFiles = true)

            Files.exists(f.targetFile(f.created.single(), "a.txt")) shouldBe true
        }

        "the oversized files do not matter when they are not asked for" {
            val f = Fixture()
            val root = f.sourceRoot(f.source).path
            Files.createDirectories(root)
            RandomAccessFile(root.resolve("big.bin").toFile(), "rw").use { it.setLength(51L * 1024 * 1024) }

            f.continueCase(includeFiles = false)

            f.created.size shouldBe 1
        }

        "files owned by another case of the family that the caller cannot read are refused, nothing is created" {
            val f = Fixture()
            val owner = UUID.randomUUID()
            f.sourceRoot = { case -> ResolvedExchangeRoot(f.exchange.caseRoot(case.namespaceId, owner, case.metadata.created), owner) }
            every {
                f.exchangeCapabilityService.requireCaseAccess(caller.id.toString(), f.source.id, any(), Action.READ)
            } throws AccessDeniedException("Case exchange access denied")

            shouldThrow<AccessDeniedException> { f.continueCase(includeFiles = true) }

            f.created shouldBe emptyList()
            f.sent shouldBe emptyList()
        }

        "files owned by another case of the family are copied when the caller can read that case" {
            val f = Fixture()
            val owner = UUID.randomUUID()
            f.sourceRoot = { case -> ResolvedExchangeRoot(f.exchange.caseRoot(case.namespaceId, owner, case.metadata.created), owner) }
            f.sourceFile("shared.txt", "from the family")

            f.continueCase(includeFiles = true)

            Files.readString(f.targetFile(f.created.single(), "shared.txt")) shouldBe "from the family"
            verify(exactly = 1) { f.exchangeCapabilityService.requireCaseAccess(caller.id.toString(), f.source.id, any(), Action.READ) }
        }

        "the files of a case that owns them are not subject to a second access check" {
            val f = Fixture()

            f.continueCase(includeFiles = true)

            verify(exactly = 0) { f.exchangeCapabilityService.requireCaseAccess(any(), any(), any(), any()) }
        }

        "an unusable Git workspace is a 409 with the message to show, and nothing is created" {
            val f = Fixture()
            f.sourceRoot = { case ->
                ResolvedExchangeRoot(
                    path = f.exchange.caseRoot(case.namespaceId, case.id, case.metadata.created),
                    ownerCaseId = case.id,
                    unavailableReason = "The workspace for this case is still being prepared.",
                )
            }

            shouldThrow<ConflictException> { f.continueCase(includeFiles = true) }.message shouldBe
                "The files of this case are not available right now. Retry, or continue without the files."

            f.created shouldBe emptyList()
            f.sent shouldBe emptyList()
        }

        "an unusable Git workspace does not matter when the files are not asked for" {
            val f = Fixture()
            f.sourceRoot = { case ->
                ResolvedExchangeRoot(f.exchange.caseRoot(case.namespaceId, case.id, case.metadata.created), case.id, "preparing")
            }

            f.continueCase(includeFiles = false)

            f.created.size shouldBe 1
        }

        "a replay returns the existing continuation whatever includeFiles says, and copies nothing again" {
            val f = Fixture()
            f.sourceFile("a.txt")
            val requested = UUID.randomUUID()
            val first = f.continueCase(requested = requested, includeFiles = true)
            Files.delete(f.targetFile(first.case, "a.txt"))

            val second = f.continueCase(requested = requested, includeFiles = false)

            second.created shouldBe false
            second.case.id shouldBe first.case.id
            Files.exists(f.targetFile(first.case, "a.txt")) shouldBe false
        }

        "when copying a file fails the new case is deleted, no message is sent and the failure is thrown" {
            val f = Fixture()
            f.sourceFile("a.txt")
            val failing = spyk(f.exchange)
            every { failing.copyFile(any(), any(), any(), any()) } throws IOException("disk full")
            val service = f.newService(failing)

            shouldThrow<IOException> { service.continueCase(f.source.id, targetNamespace.id, null, true, caller) }

            f.deleted shouldBe listOf(f.created.single().id)
            f.sent shouldBe emptyList()
            f.transcriptExists(f.created.single()) shouldBe false
            verify(exactly = 0) { f.broadcaster.publishCaseCreated(any()) }
        }

        "a file that vanished since the listing is skipped, and not listed in the transcript" {
            val f = Fixture()
            f.sourceFile("a.txt")
            f.sourceFile("gone.txt")
            val flaky = spyk(f.exchange)
            every { flaky.copyFile(any(), "gone.txt", any(), any()) } throws java.nio.file.NoSuchFileException("gone.txt")
            val service = f.newService(flaky)

            val result = service.continueCase(f.source.id, targetNamespace.id, null, true, caller)

            val case = f.created.single()
            val transcript = f.transcriptOf(case)
            transcript shouldContain "- `a.txt`"
            transcript shouldNotContain "gone.txt"
            f.deleted shouldBe emptyList()
            result.copiedFiles shouldBe 1
        }

        // -------------------------------------------------------------------------
        // WRITE on the source, owned by the service
        // -------------------------------------------------------------------------

        "a caller without WRITE on the source is refused, and nothing is created" {
            val f = Fixture()
            f.casePermission(f.source.id, Action.WRITE, false)
            f.sourceFile("a.txt")

            val failure = shouldThrow<AccessDeniedException> { f.continueCase(includeFiles = true) }

            failure.message shouldContain "No write access"
            f.created shouldBe emptyList()
            f.sent shouldBe emptyList()
            verify(exactly = 0) { f.permissionService.grantPermission(any(), any(), any(), any()) }
            verify(exactly = 0) { f.broadcaster.publishCaseCreated(any()) }
        }

        "a guest is refused as a guest, before the WRITE check" {
            val f = Fixture()
            f.guests += caller.id
            f.casePermission(f.source.id, Action.WRITE, false)

            shouldThrow<AccessDeniedException> { f.continueCase() }.message shouldContain "guest"

            f.created shouldBe emptyList()
        }

        "the WRITE refusal comes before the target is looked up" {
            val f = Fixture()
            f.casePermission(f.source.id, Action.WRITE, false)

            shouldThrow<AccessDeniedException> { f.continueCase(target = UUID.randomUUID()) }
        }

        // -------------------------------------------------------------------------
        // copiedFiles
        // -------------------------------------------------------------------------

        "copiedFiles is the number of files copied when the case is created" {
            val f = Fixture()
            f.sourceFile("a.txt")
            f.sourceFile("docs/b.md")
            f.sourceFile("repo/c.kt")

            f.continueCase(includeFiles = true).copiedFiles shouldBe 2
        }

        "copiedFiles is 0 without includeFiles" {
            val f = Fixture()
            f.sourceFile("a.txt")

            f.continueCase(includeFiles = false).copiedFiles shouldBe 0
        }

        "copiedFiles is 0 on a replay" {
            val f = Fixture()
            f.sourceFile("a.txt")
            val requested = UUID.randomUUID()
            f.continueCase(requested = requested, includeFiles = true).copiedFiles shouldBe 1

            val replay = f.continueCase(requested = requested, includeFiles = true)

            replay.created shouldBe false
            replay.copiedFiles shouldBe 0
        }

        // -------------------------------------------------------------------------
        // isAnsweringHandoff
        // -------------------------------------------------------------------------

        "a case that is not a continuation is not answering a handoff" {
            val f = Fixture()
            f.events = listOf(f.message(author, "hello"))

            f.service.isAnsweringHandoff(f.source.id) shouldBe false
        }

        "an unknown case is not answering a handoff" {
            val f = Fixture()

            f.service.isAnsweringHandoff(UUID.randomUUID()) shouldBe false
        }

        "a continuation with only its handoff message, and agent messages, is answering a handoff" {
            val f = Fixture()
            val continuation = Case(namespaceId = targetNamespace.id, continuedFromCaseId = f.source.id)
            f.cases[continuation.id] = continuation
            f.events = listOf(f.message(author, "handoff"), f.message(agent, "summary"))

            f.service.isAnsweringHandoff(continuation.id) shouldBe true
        }

        "a continuation is no longer answering a handoff once a second user message exists" {
            val f = Fixture()
            val continuation = Case(namespaceId = targetNamespace.id, continuedFromCaseId = f.source.id)
            f.cases[continuation.id] = continuation
            f.events = listOf(f.message(author, "handoff"), f.message(agent, "summary"), f.message(author, "next"))

            f.service.isAnsweringHandoff(continuation.id) shouldBe false
        }

        "a sub-case answers a handoff when its top-level case is such a continuation" {
            val f = Fixture()
            val continuation = Case(namespaceId = targetNamespace.id, continuedFromCaseId = f.source.id)
            val child = Case(namespaceId = targetNamespace.id, parentCaseId = continuation.id)
            val grandChild = Case(namespaceId = targetNamespace.id, parentCaseId = child.id)
            f.cases[continuation.id] = continuation
            f.cases[child.id] = child
            f.cases[grandChild.id] = grandChild
            f.events = listOf(f.message(author, "handoff"))

            f.service.isAnsweringHandoff(grandChild.id) shouldBe true
        }

        "a removed parent is still walked up to the continuation" {
            val f = Fixture()
            val continuation =
                Case(metadata = EntityMetadata(removed = true), namespaceId = targetNamespace.id, continuedFromCaseId = f.source.id)
            val child = Case(namespaceId = targetNamespace.id, parentCaseId = continuation.id)
            f.cases[continuation.id] = continuation
            f.cases[child.id] = child
            f.events = listOf(f.message(author, "handoff"))

            f.service.isAnsweringHandoff(child.id) shouldBe true
        }

        "a re-run of the handoff message still counts as one user message" {
            val f = Fixture()
            val continuation = Case(namespaceId = targetNamespace.id, continuedFromCaseId = f.source.id)
            f.cases[continuation.id] = continuation
            val handoff = f.message(author, "handoff")
            f.events = listOf(handoff, f.message(agent, "summary"), f.message(author, "handoff again", rerunOf = handoff.id))

            f.service.isAnsweringHandoff(continuation.id) shouldBe true
        }

        // -------------------------------------------------------------------------
        // readableNamespaces
        // -------------------------------------------------------------------------

        "a super-admin can continue in every namespace, sorted by name" {
            val f = Fixture()
            val admin = caller.copy(isAdmin = true)
            every { f.namespaceService.findAll() } returns listOf(sourceNamespace, targetNamespace)

            f.service.readableNamespaces(admin).map { it.name } shouldBe listOf("Finance", "Personal")

            verify(exactly = 0) { f.namespaceService.findIdsVisibleTo(any(), any()) }
        }

        "a member can continue only in the namespaces they can read, sorted by name ignoring the case" {
            val f = Fixture()
            val lower = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "alpha")
            every { f.namespaceService.findIdsVisibleTo(caller.id.toString(), Action.READ) } returns
                listOf(targetNamespace.id, lower.id)
            every { f.namespaceService.findByIds(listOf(targetNamespace.id, lower.id), any()) } returns
                listOf(targetNamespace, lower)

            f.service.readableNamespaces(caller).map { it.name } shouldBe listOf("alpha", "Personal")

            verify(exactly = 0) { f.namespaceService.findAll() }
        }

        "a caller who reads no namespace gets an empty list, without reading any" {
            val f = Fixture()
            every { f.namespaceService.findIdsVisibleTo(caller.id.toString(), Action.READ) } returns emptyList()

            f.service.readableNamespaces(caller) shouldBe emptyList()

            verify(exactly = 0) { f.namespaceService.findByIds(any(), any()) }
        }

        "a removed namespace is not readable" {
            val f = Fixture()
            val gone = Namespace(metadata = EntityMetadata(removed = true), name = "Gone")
            every { f.namespaceService.findIdsVisibleTo(caller.id.toString(), Action.READ) } returns listOf(gone.id)
            every { f.namespaceService.findByIds(any(), any()) } returns listOf(gone)

            f.service.readableNamespaces(caller) shouldBe emptyList()
        }
    })
