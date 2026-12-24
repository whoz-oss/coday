package io.whozoss.agentos.casePlugin

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.caseFlow.SessionContextKeys
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.project.ProjectRepository
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextProvider
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/**
 * Unit tests for [CaseStarterService], all driven through its only entry point, [CaseStarterService.start]. The
 * service has five collaborators, so each test runs against a whole small world, and changes only what it is about.
 *
 * **The world of a test** (`Fixture`): a `caller` and an `other` user, both plain members of the namespace (READ,
 * nobody is ADMIN), both with the agent `Reporter` deployed, no `UserContextProvider`, and a calling case that is top-level and was not started.
 * A test changes a permission (`namespacePermission`), a deployment (`deployAgent`), a user lookup
 * (`userService.findById`), the provider (`resolverAnswering`, `provider`), or the cases the service can read
 * (`cases`). `request(...)` builds the start request, from the caller's case, for the caller by default.
 *
 * **What a test observes**: the fake `CaseService` of the fixture records what the service did (`created`, `sent`,
 * `deleted`), and can make each step fail (`createFailure`, `grantFailure`, `sendFailure`, `deleteFailure`).
 * `refusalOf { ... }` runs a start and returns the [CaseStarterRefusedException] it throws.
 *
 * **Sections**, in the order the service applies its rules:
 * 1. the case it creates: origin, scheduled prompt, first message, ADMIN grant;
 * 2. its title;
 * 3. its session context: the caller's, under the one resolved for the target user;
 * 4. start depth: a started case cannot start, nor can a case delegated from one;
 * 5. agent access and the calling user;
 * 6. another user: needs the caller to be ADMIN of the namespace;
 * 7. failures: thrown, never turned into refusals.
 *
 * A refusal never creates a case.
 */
class CaseStarterServiceUnitSpec :
    StringSpec({

        val namespaceId: UUID = UUID.randomUUID()
        val callerCaseId: UUID = UUID.randomUUID()

        val caller = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "caller", email = "caller@example.com")
        val other = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "other", email = "other@example.com")

        /** A message sent to a case, as `CaseService.addMessage` received it. */
        data class Sent(
            val caseId: UUID,
            val actor: Actor,
            val content: List<MessageContent>,
            val sessionContext: Map<String, Any?>?,
        )

        class Fixture(
            userSessionContextResolver: UserSessionContextResolver = UserSessionContextResolver(),
        ) {
            val created = mutableListOf<Case>()
            val sent = mutableListOf<Sent>()
            val deleted = mutableListOf<UUID>()
            var createFailure: Throwable? = null
            var grantFailure: Throwable? = null
            var sendFailure: Throwable? = null
            var deleteFailure: Throwable? = null

            /**
             * The cases `CaseService.findById` knows, by id: by default the calling case, top-level and not started.
             * A deleted one is only found when asked for `withRemoved`.
             */
            val cases = mutableMapOf(callerCaseId to Case(metadata = EntityMetadata(id = callerCaseId), namespaceId = namespaceId))

            val userService = mockk<UserService>()
            val agentConfigService = mockk<AgentConfigService>()
            val permissionService = mockk<PermissionService>()
            val projectAccessPolicy = mockk<ProjectAccessPolicy>()

            /** The projects the repository knows, by id: none by default. */
            val projects = mutableMapOf<UUID, Project>()
            val projectRepository =
                mockk<ProjectRepository> {
                    every { findByIds(any<Collection<UUID>>()) } answers { firstArg<Collection<UUID>>().mapNotNull { projects[it] } }
                    every { findByName(any(), any()) } answers {
                        projects.values.firstOrNull {
                            it.namespaceId == firstArg<UUID>() && !it.metadata.removed && it.nameKey == Project.nameKeyOf(secondArg())
                        }
                    }
                }

            val caseService =
                mockk<CaseService> {
                    every { findById(any(), any()) } answers {
                        cases[firstArg()]?.takeIf { secondArg<Boolean>() || !it.metadata.removed }
                    }
                    every { create(any()) } answers {
                        createFailure?.let { throw it }
                        firstArg<Case>().also { created += it }
                    }
                    every { addMessage(any(), any(), any(), any(), any()) } answers {
                        sendFailure?.let { throw it }
                        sent += Sent(arg(0), arg(1), arg(2), arg(4))
                    }
                    every { delete(any()) } answers {
                        deleteFailure?.let { throw it }
                        deleted += firstArg<UUID>()
                        true
                    }
                }
            val service =
                CaseStarterService(
                    caseService = caseService,
                    userService = userService,
                    agentConfigService = agentConfigService,
                    permissionService = permissionService,
                    userSessionContextResolver = userSessionContextResolver,
                    projectAccessPolicy = projectAccessPolicy,
                    projectRepository = projectRepository,
                )

            init {
                every { userService.findById(caller.id) } returns caller
                every { userService.findById(other.id) } returns other
                every { permissionService.grantPermission(any(), any(), any(), any()) } answers {
                    grantFailure?.let { throw it }
                    Unit
                }
                // Default world: both users read the namespace, nobody administers it, both have 'Reporter'.
                namespacePermission(caller, Action.READ, true)
                namespacePermission(caller, Action.WRITE, false)
                namespacePermission(other, Action.READ, true)
                namespacePermission(other, Action.WRITE, false)
                deployAgent(caller, "Reporter")
                deployAgent(other, "Reporter")
            }

            fun namespacePermission(
                user: User,
                action: Action,
                allowed: Boolean,
            ) {
                every {
                    permissionService.hasPermission(user.id.toString(), EntityType.NAMESPACE, namespaceId.toString(), action)
                } returns allowed
            }

            fun deployAgent(
                user: User,
                vararg names: String,
            ) {
                every {
                    agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, user.id, any())
                } returns names.map { AgentConfig(namespaceId = namespaceId, name = it) }
            }
        }

        fun request(
            agentName: String = "Reporter",
            prompt: String = "Summarise the week",
            targetUserId: UUID? = null,
            title: String? = null,
            sessionContext: Map<String, Any?>? = null,
            destination: CaseDestination = CaseDestination.SameAsCaller,
        ) = CaseStarterRequest(
            callerUserId = caller.id,
            callerNamespaceId = namespaceId,
            callerCaseId = callerCaseId,
            agentName = agentName,
            prompt = prompt,
            targetUserId = targetUserId,
            title = title,
            sessionContext = sessionContext,
            destination = destination,
        )

        /** Runs [start] and returns the refusal it throws; fails if it does not refuse. */
        fun refusalOf(start: () -> StartedCase): CaseStarterRefusedException = shouldThrow<CaseStarterRefusedException> { start() }

        /** A provider answering [answer] for any user; the calls it received are recorded in [asked]. */
        fun provider(
            asked: MutableList<Pair<String, UUID>> = mutableListOf(),
            answer: (String) -> UserContextResult,
        ): UserContextProvider =
            mockk {
                every { provideUserContext(any(), any()) } answers {
                    asked += firstArg<String>() to secondArg<UUID>()
                    answer(firstArg())
                }
            }

        /** A resolver whose provider answers [result] for any user. */
        fun resolverAnswering(result: UserContextResult) = UserSessionContextResolver(provider { result })

        // -------------------------------------------------------------------------
        // The case it creates
        // -------------------------------------------------------------------------

        "creates the case in the calling case's namespace, with the calling case as its origin, and returns its id" {
            val f = Fixture()

            val started = f.service.start(request())

            val case = f.created.single()
            started.caseId shouldBe case.id
            started.userId shouldBe caller.id
            case.originCaseId shouldBe callerCaseId
            case.namespaceId shouldBe namespaceId
        }

        "the new case is a top-level case, not a sub-case of the calling one" {
            val f = Fixture()

            f.service.start(request())

            f.created.single().parentCaseId shouldBe null
        }

        "the new case inherits the scheduled prompt of the calling case" {
            val f = Fixture()
            val scheduledPromptId = UUID.randomUUID()
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(scheduledPromptId = scheduledPromptId)

            f.service.start(request())

            f.created.single().scheduledPromptId shouldBe scheduledPromptId
        }

        "a calling case without a scheduled prompt starts a case without one" {
            val f = Fixture()

            f.service.start(request())

            f.created.single().scheduledPromptId shouldBe null
        }

        "the scheduled prompt is read on the calling case only, not on the case it was delegated from" {
            val f = Fixture()
            val parent = Case(namespaceId = namespaceId, scheduledPromptId = UUID.randomUUID())
            f.cases[parent.id] = parent
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(parentCaseId = parent.id)

            f.service.start(request())

            f.created.single().scheduledPromptId shouldBe null
        }

        "a calling case without originCaseId propagates its scheduled prompt (top-level scheduled run)" {
            val f = Fixture()
            val scheduledPromptId = UUID.randomUUID()
            // The calling case has a scheduledPromptId and no originCaseId: it is the scheduled run itself.
            // Its children (e.g. each case the AgentLoop starts) must inherit the link.
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(
                scheduledPromptId = scheduledPromptId,
                originCaseId = null,
            )

            f.service.start(request())

            f.created.single().scheduledPromptId shouldBe scheduledPromptId
        }

        "the first message is the prompt addressed to the agent, sent as the user the case runs for" {
            val f = Fixture()

            f.service.start(request(prompt = "Summarise the week"))

            f.sent.single().also {
                it.caseId shouldBe f.created.single().id
                it.actor.id shouldBe caller.id.toString()
                it.actor.role shouldBe ActorRole.USER
                it.content shouldBe listOf(MessageContent.Text("@Reporter Summarise the week"))
            }
        }

        "the user the case runs for is given ADMIN on it" {
            val f = Fixture()

            f.service.start(request())

            verify(exactly = 1) {
                f.permissionService.grantPermission(
                    caller.id.toString(),
                    EntityType.CASE,
                    f.created.single().id.toString(),
                    PermissionRelation.ADMIN,
                )
            }
        }

        "the agent is addressed by its canonical name, whatever the case it was requested in" {
            val f = Fixture()

            val started = f.service.start(request(agentName = "reporter"))

            f.sent.single().content shouldBe listOf(MessageContent.Text("@Reporter Summarise the week"))
            started.agentName shouldBe "Reporter"
        }

        // -------------------------------------------------------------------------
        // Title
        // -------------------------------------------------------------------------

        "the title is the given one" {
            val f = Fixture()

            f.service.start(request(title = "Weekly review"))

            f.created.single().title shouldBe "Weekly review"
        }

        "without a title, or with a blank one, it is derived from the prompt" {
            val f = Fixture()

            f.service.start(request(prompt = "Summarise the week"))
            f.service.start(request(prompt = "Summarise the week", title = "   "))

            f.created.map { it.title } shouldBe listOf("Summarise the week", "Summarise the week")
        }

        "the title is capped at 80 characters, given or derived" {
            val f = Fixture()

            f.service.start(request(title = "t".repeat(200)))
            f.service.start(request(prompt = "x".repeat(200)))

            f.created.map { it.title } shouldBe listOf("t".repeat(80), "x".repeat(80))
        }

        // -------------------------------------------------------------------------
        // Session context: the caller's, under the one resolved for the target user
        // -------------------------------------------------------------------------

        "without a context the first message carries no session context" {
            val f = Fixture()

            f.service.start(request())

            f.sent.single().sessionContext shouldBe null
        }

        "an empty context counts as none" {
            val f = Fixture()

            f.service.start(request(sessionContext = emptyMap()))

            f.sent.single().sessionContext shouldBe null
        }

        "when nothing is resolved, the context handed over is the session context of the first message, as given" {
            val f = Fixture()
            val callerContext =
                mapOf("activeContext" to listOf(mapOf("type" to "TALENT", "data" to mapOf("id" to "t42"))))

            f.service.start(request(sessionContext = callerContext))

            f.sent.single().sessionContext shouldBe callerContext
        }

        "the target user's context is resolved from the provider, in the namespace of the calling case" {
            val asked = mutableListOf<Pair<String, UUID>>()
            val providerContext = mapOf("userContext" to mapOf("talentId" to "t1"), "description" to "d")
            val f = Fixture(UserSessionContextResolver(provider(asked) { UserContextResult.Success(providerContext) }))

            f.service.start(request())

            asked shouldBe listOf(caller.externalId to namespaceId)
            f.sent.single().sessionContext shouldBe providerContext
        }

        "for another user it is the target's context that is resolved, not the caller's" {
            val asked = mutableListOf<Pair<String, UUID>>()
            val f =
                Fixture(
                    UserSessionContextResolver(
                        provider(asked) { externalId -> UserContextResult.Success(mapOf("who" to externalId)) },
                    ),
                )
            f.namespacePermission(caller, Action.WRITE, true)

            f.service.start(request(targetUserId = other.id))

            asked shouldBe listOf(other.externalId to namespaceId)
            f.sent.single().sessionContext shouldBe mapOf("who" to other.externalId)
        }

        "the preferred language of the user the case runs for is added to the context, without any provider" {
            val f = Fixture()
            every { f.userService.findById(other.id) } returns other.copy(preferredLanguage = "fr")
            f.namespacePermission(caller, Action.WRITE, true)

            f.service.start(request(targetUserId = other.id))

            f.sent.single().sessionContext shouldBe mapOf(SessionContextKeys.PREFERRED_LANGUAGE to "fr")
        }

        "the caller's context is kept next to the resolved one" {
            val f = Fixture(resolverAnswering(UserContextResult.Success(mapOf("userContext" to "u"))))
            val entity = mapOf("activeContext" to listOf(mapOf("type" to "TALENT", "data" to mapOf("id" to "t42"))))

            f.service.start(request(sessionContext = entity))

            f.sent.single().sessionContext shouldBe entity + mapOf("userContext" to "u")
        }

        "the resolved context wins over a key the caller also gives, and the caller's other keys are kept" {
            val f = Fixture(resolverAnswering(UserContextResult.Success(mapOf("userContext" to "real"))))
            every { f.userService.findById(caller.id) } returns caller.copy(preferredLanguage = "fr")
            val callerContext =
                mapOf("userContext" to "from the caller", SessionContextKeys.PREFERRED_LANGUAGE to "de", "kept" to 1)

            f.service.start(request(sessionContext = callerContext))

            f.sent.single().sessionContext shouldBe
                    mapOf("userContext" to "real", SessionContextKeys.PREFERRED_LANGUAGE to "fr", "kept" to 1)
        }

        "a key the resolution does not produce is passed on as the caller gave it" {
            // No provider answer and no preferred language: nothing overrides the caller's keys.
            val f = Fixture(resolverAnswering(UserContextResult.Success(null)))
            val callerContext =
                mapOf("userContext" to mapOf("firstName" to "Alice"), SessionContextKeys.PREFERRED_LANGUAGE to "de")

            f.service.start(request(sessionContext = callerContext))

            f.sent.single().sessionContext shouldBe callerContext
        }

        "the service does not look into the caller's context: any key and any shape is passed on as given" {
            val f = Fixture()
            val callerContext =
                mapOf(
                    "activeContext" to listOf("just a string", mapOf("type" to 42), null),
                    "anything" to mapOf("nested" to listOf(1, 2)),
                )

            f.service.start(request(sessionContext = callerContext))

            f.sent.single().sessionContext shouldBe callerContext
        }

        "a provider with nothing to say and no preferred language leaves no session context" {
            val f = Fixture(resolverAnswering(UserContextResult.Success(null)))

            f.service.start(request())

            f.sent.single().sessionContext shouldBe null
        }

        "the provider is never called for a start refused before it: it may be an external request" {
            val asked = mutableListOf<Pair<String, UUID>>()
            val f = Fixture(UserSessionContextResolver(provider(asked) { UserContextResult.Success(null) }))
            f.deployAgent(caller, "SomethingElse")

            refusalOf { f.service.start(request()) }.reason shouldBe CaseStarterRefusal.AGENT_NOT_AVAILABLE
            refusalOf { f.service.start(request(targetUserId = other.id)) }.reason shouldBe
                    CaseStarterRefusal.FORBIDDEN

            asked shouldBe emptyList()
        }

        // -------------------------------------------------------------------------
        // Start depth: a started case cannot start
        // -------------------------------------------------------------------------

        "a case that was itself started cannot start another one" {
            val f = Fixture()
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(originCaseId = UUID.randomUUID())

            refusalOf { f.service.start(request()) }.reason shouldBe CaseStarterRefusal.START_DEPTH_EXCEEDED
            f.created shouldBe emptyList()
        }

        "nor can a case delegated from a started case, at any depth" {
            val f = Fixture()
            val started = Case(namespaceId = namespaceId, originCaseId = UUID.randomUUID())
            val subCase = Case(namespaceId = namespaceId, parentCaseId = started.id)
            f.cases += listOf(started, subCase).associateBy { it.id }
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(parentCaseId = subCase.id)

            refusalOf { f.service.start(request()) }.reason shouldBe CaseStarterRefusal.START_DEPTH_EXCEEDED
            f.created shouldBe emptyList()
        }

        "nor can a case delegated from a started case that was deleted since: its origin does not go away" {
            val f = Fixture()
            val started =
                Case(metadata = EntityMetadata(removed = true), namespaceId = namespaceId, originCaseId = UUID.randomUUID())
            f.cases[started.id] = started
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(parentCaseId = started.id)

            refusalOf { f.service.start(request()) }.reason shouldBe CaseStarterRefusal.START_DEPTH_EXCEEDED
            f.created shouldBe emptyList()
        }

        "a case delegated from a case that was not started can start" {
            val f = Fixture()
            val parent = Case(namespaceId = namespaceId)
            f.cases[parent.id] = parent
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(parentCaseId = parent.id)

            f.service.start(request())

            f.created.size shouldBe 1
        }

        "a calling case that no longer exists is a bug, not a refusal: it is thrown" {
            val f = Fixture()
            f.cases.clear()

            shouldThrow<IllegalStateException> { f.service.start(request()) }
            f.created shouldBe emptyList()
        }

        // -------------------------------------------------------------------------
        // Agent access and calling user
        // -------------------------------------------------------------------------

        "refuses an agent that is not deployed to the user, including a prefix-only match" {
            val f = Fixture()
            f.deployAgent(caller, "Reporter-v2")

            refusalOf { f.service.start(request()) }.reason shouldBe CaseStarterRefusal.AGENT_NOT_AVAILABLE
            f.created shouldBe emptyList()
        }

        "a calling user that no longer exists is a bug, not a refusal: it is thrown" {
            val f = Fixture()
            every { f.userService.findById(caller.id) } returns null

            shouldThrow<IllegalStateException> { f.service.start(request()) }
            f.created shouldBe emptyList()
        }

        // -------------------------------------------------------------------------
        // Another user: the caller must be ADMIN of the namespace (federation)
        // -------------------------------------------------------------------------

        "a refusal carries its reason and a message for the LLM, and no stack trace: it is control flow" {
            val f = Fixture()
            f.deployAgent(caller, "SomethingElse")

            val refusal = refusalOf { f.service.start(request(agentName = "Reporter")) }

            refusal.reason shouldBe CaseStarterRefusal.AGENT_NOT_AVAILABLE
            refusal.message shouldContain "Reporter"
            refusal.stackTrace.size shouldBe 0
        }

        "a plain member cannot start a case for another user, and the target is not even looked up" {
            val f = Fixture()

            refusalOf { f.service.start(request(targetUserId = other.id)) }.reason shouldBe
                    CaseStarterRefusal.FORBIDDEN
            f.created shouldBe emptyList()
            verify(exactly = 0) { f.userService.findById(other.id) }
        }

        "an ADMIN of the namespace can start a case for another user, who is the one given ADMIN on it" {
            val f = Fixture()
            f.namespacePermission(caller, Action.WRITE, true)

            val started = f.service.start(request(targetUserId = other.id))

            started.userId shouldBe other.id
            f.sent.single().actor.id shouldBe other.id.toString()
            // The origin is still the calling case, whoever the new case runs for.
            f.created.single().originCaseId shouldBe callerCaseId
            verify(exactly = 1) {
                f.permissionService.grantPermission(
                    other.id.toString(),
                    EntityType.CASE,
                    f.created.single().id.toString(),
                    PermissionRelation.ADMIN,
                )
            }
            verify(exactly = 0) {
                f.permissionService.grantPermission(caller.id.toString(), any(), any(), any())
            }
        }

        "the target user must still read the namespace" {
            val f = Fixture()
            f.namespacePermission(caller, Action.WRITE, true)
            f.namespacePermission(other, Action.READ, false)

            refusalOf { f.service.start(request(targetUserId = other.id)) }.reason shouldBe
                    CaseStarterRefusal.TARGET_NO_ACCESS
            f.created shouldBe emptyList()
        }

        "the target user must still have the agent deployed to them" {
            val f = Fixture()
            f.namespacePermission(caller, Action.WRITE, true)
            f.deployAgent(other, "SomethingElse")

            refusalOf { f.service.start(request(targetUserId = other.id)) }.reason shouldBe
                    CaseStarterRefusal.AGENT_NOT_AVAILABLE
            f.created shouldBe emptyList()
        }

        "an unknown target user is refused" {
            val f = Fixture()
            f.namespacePermission(caller, Action.WRITE, true)
            val ghost = UUID.randomUUID()
            every { f.userService.findById(ghost) } returns null

            refusalOf { f.service.start(request(targetUserId = ghost)) }.reason shouldBe
                    CaseStarterRefusal.TARGET_USER_NOT_FOUND
            f.created shouldBe emptyList()
        }

        "naming the caller itself is not 'another user': it needs no ADMIN check" {
            val f = Fixture()

            f.service.start(request(targetUserId = caller.id))

            f.sent.single().actor.id shouldBe caller.id.toString()
            verify(exactly = 0) {
                f.permissionService.hasPermission(any(), EntityType.NAMESPACE, any(), any())
            }
        }

        // -------------------------------------------------------------------------
        // Projects
        // -------------------------------------------------------------------------

        "a case started from a project case belongs to the same project" {
            val f = Fixture()
            val projectId = UUID.randomUUID()
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(projectId = projectId)

            f.service.start(request())

            f.created.single().projectId shouldBe projectId
        }

        "a case started from a namespace-level case is a namespace-level case" {
            val f = Fixture()

            f.service.start(request())

            f.created.single().projectId shouldBe null
        }

        "a case started for another user in a project needs that user to contribute to the project" {
            val f = Fixture()
            val projectId = UUID.randomUUID()
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(projectId = projectId)
            f.namespacePermission(caller, Action.WRITE, true)
            every { f.projectAccessPolicy.canContribute(other.id, projectId) } returns false

            refusalOf { f.service.start(request(targetUserId = other.id)) }.reason shouldBe
                CaseStarterRefusal.TARGET_NO_ACCESS
            f.created shouldBe emptyList()
        }

        "a case started for another user who contributes to the project goes to that user" {
            val f = Fixture()
            val projectId = UUID.randomUUID()
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(projectId = projectId)
            f.namespacePermission(caller, Action.WRITE, true)
            every { f.projectAccessPolicy.canContribute(other.id, projectId) } returns true

            f.service.start(request(targetUserId = other.id))

            f.created.single().projectId shouldBe projectId
            f.sent.single().actor.id shouldBe other.id.toString()
        }

        // -------------------------------------------------------------------------
        // Destination: the project the case lands in
        // -------------------------------------------------------------------------

        /** A project of the namespace the fixture knows; [canContribute] and [canRead] are what [caller] may do in it. */
        fun Fixture.project(
            name: String = "Alpha",
            ns: UUID = namespaceId,
            removed: Boolean = false,
            canRead: Boolean = true,
            canContribute: Boolean = true,
        ): Project {
            val project = Project(metadata = EntityMetadata(removed = removed), namespaceId = ns, name = name)
            projects[project.id] = project
            every { projectAccessPolicy.canRead(caller.id, project.id) } returns canRead
            every { projectAccessPolicy.canContribute(caller.id, project.id) } returns canContribute
            return project
        }

        "the default destination keeps the project of the calling case and the result carries its id and name" {
            val f = Fixture()
            val project = f.project()
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(projectId = project.id)

            val started = f.service.start(request())

            f.created.single().projectId shouldBe project.id
            started.projectId shouldBe project.id
            started.projectName shouldBe "Alpha"
        }

        "the default destination from a project that cannot be loaded keeps its id, without a name" {
            val f = Fixture()
            val projectId = UUID.randomUUID()
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(projectId = projectId)

            val started = f.service.start(request())

            f.created.single().projectId shouldBe projectId
            started.projectId shouldBe projectId
            started.projectName shouldBe null
        }

        "the namespace level from a project case creates a namespace-level case" {
            val f = Fixture()
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(projectId = UUID.randomUUID())

            val started = f.service.start(request(destination = CaseDestination.NamespaceLevel))

            f.created.single().projectId shouldBe null
            started.projectId shouldBe null
            started.projectName shouldBe null
        }

        "the namespace level needs Namespace READ, else FORBIDDEN and nothing is created" {
            val f = Fixture()
            f.namespacePermission(caller, Action.READ, false)

            refusalOf { f.service.start(request(destination = CaseDestination.NamespaceLevel)) }.reason shouldBe
                CaseStarterRefusal.FORBIDDEN
            f.created shouldBe emptyList()
        }

        "a project is chosen by id, from a namespace-level case" {
            val f = Fixture()
            val project = f.project()

            val started = f.service.start(request(destination = CaseDestination.Project(project.id.toString())))

            f.created.single().projectId shouldBe project.id
            started.projectId shouldBe project.id
            started.projectName shouldBe "Alpha"
        }

        "a project is chosen by name, ignoring case and surrounding spaces, to leave another project" {
            val f = Fixture()
            val beta = f.project(name = "Beta")
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(projectId = f.project(name = "Alpha").id)

            val started = f.service.start(request(destination = CaseDestination.Project("  bETA ")))

            f.created.single().projectId shouldBe beta.id
            started.projectName shouldBe "Beta"
        }

        "an unknown project is PROJECT_NOT_FOUND, by name or by id, and nothing is created" {
            val f = Fixture()

            listOf("Nowhere", UUID.randomUUID().toString()).forEach { reference ->
                refusalOf { f.service.start(request(destination = CaseDestination.Project(reference))) }.reason shouldBe
                    CaseStarterRefusal.PROJECT_NOT_FOUND
            }
            f.created shouldBe emptyList()
            verify(exactly = 0) { f.caseService.create(any()) }
        }

        "a project of another namespace is PROJECT_NOT_FOUND" {
            val f = Fixture()
            val foreign = f.project(ns = UUID.randomUUID())

            refusalOf { f.service.start(request(destination = CaseDestination.Project(foreign.id.toString()))) }.reason shouldBe
                CaseStarterRefusal.PROJECT_NOT_FOUND
            f.created shouldBe emptyList()
        }

        "a removed project is PROJECT_NOT_FOUND" {
            val f = Fixture()
            val gone = f.project(removed = true)

            refusalOf { f.service.start(request(destination = CaseDestination.Project(gone.id.toString()))) }.reason shouldBe
                CaseStarterRefusal.PROJECT_NOT_FOUND
            f.created shouldBe emptyList()
        }

        "a project the caller cannot read is PROJECT_NOT_FOUND, with the same message as an unknown one" {
            val f = Fixture()
            val hidden = f.project(name = "Hidden", canRead = false, canContribute = false)

            val unreadable = refusalOf { f.service.start(request(destination = CaseDestination.Project("Hidden"))) }
            val unknown = refusalOf { f.service.start(request(destination = CaseDestination.Project("Nowhere"))) }

            unreadable.reason shouldBe CaseStarterRefusal.PROJECT_NOT_FOUND
            unreadable.message shouldBe "No project 'Hidden' that you can read in this namespace."
            unknown.message shouldBe "No project 'Nowhere' that you can read in this namespace."
            hidden.name shouldBe "Hidden"
            f.created shouldBe emptyList()
        }

        "a project the caller reads but cannot contribute to (a guest) is FORBIDDEN" {
            val f = Fixture()
            val project = f.project(canContribute = false)

            refusalOf { f.service.start(request(destination = CaseDestination.Project(project.id.toString()))) }.reason shouldBe
                CaseStarterRefusal.FORBIDDEN
            f.created shouldBe emptyList()
        }

        "for another user, the chosen project (not the one of the calling case) is the one the target must contribute to" {
            val f = Fixture()
            f.namespacePermission(caller, Action.WRITE, true)
            val project = f.project()
            val callerProject = f.project(name = "Beta")
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(projectId = callerProject.id)
            every { f.projectAccessPolicy.canContribute(other.id, project.id) } returns false
            every { f.projectAccessPolicy.canContribute(other.id, callerProject.id) } returns true

            refusalOf {
                f.service.start(request(targetUserId = other.id, destination = CaseDestination.Project(project.id.toString())))
            }.reason shouldBe CaseStarterRefusal.TARGET_NO_ACCESS
            f.created shouldBe emptyList()
        }

        "for another user, the namespace level needs no project access of the target" {
            val f = Fixture()
            f.namespacePermission(caller, Action.WRITE, true)
            f.cases[callerCaseId] = f.cases.getValue(callerCaseId).copy(projectId = UUID.randomUUID())

            val started = f.service.start(request(targetUserId = other.id, destination = CaseDestination.NamespaceLevel))

            started.userId shouldBe other.id
            f.created.single().projectId shouldBe null
        }

        // -------------------------------------------------------------------------
        // Failures: thrown as they are, never turned into a refusal
        // -------------------------------------------------------------------------

        "a failure to look a user up is thrown as is, before anything is created" {
            val f = Fixture()
            every { f.userService.findById(caller.id) } throws IllegalStateException("Neo4j unavailable")

            shouldThrow<IllegalStateException> { f.service.start(request()) }.message shouldBe "Neo4j unavailable"
            f.created shouldBe emptyList()
        }

        "a failure to create the case is thrown as is, and nothing else happens" {
            val f = Fixture()
            f.createFailure = IllegalStateException("boom")

            shouldThrow<IllegalStateException> { f.service.start(request()) }.message shouldBe "boom"
            f.sent shouldBe emptyList()
            verify(exactly = 0) { f.permissionService.grantPermission(any(), any(), any(), any()) }
        }

        "when the ADMIN grant fails the case is deleted, no message is sent, and the failure is thrown" {
            val f = Fixture()
            f.grantFailure = RuntimeException("Neo4j unavailable")

            shouldThrow<RuntimeException> { f.service.start(request()) }.message shouldBe "Neo4j unavailable"
            f.deleted shouldBe listOf(f.created.single().id)
            f.sent shouldBe emptyList()
        }

        "when the first message cannot be sent the case is deleted and the failure is thrown" {
            val f = Fixture()
            f.sendFailure = IllegalStateException("boom")

            shouldThrow<IllegalStateException> { f.service.start(request()) }.message shouldBe "boom"
            f.deleted shouldBe listOf(f.created.single().id)
        }

        "the original failure is thrown even when deleting the half-started case fails too" {
            val f = Fixture()
            f.grantFailure = RuntimeException("grant failed")
            f.deleteFailure = RuntimeException("delete also failed")

            shouldThrow<RuntimeException> { f.service.start(request()) }.message shouldBe "grant failed"
        }

        "a permanent failure to resolve the target user's context is thrown, before anything is created" {
            val f = Fixture(resolverAnswering(UserContextResult.PermanentFailure("404 secret upstream body")))

            val failure = shouldThrow<UserContextUnavailableException> { f.service.start(request()) }

            // the upstream reason is for the logs, not for the LLM, which sees the exception's message
            failure.message shouldNotContain "secret"
            f.created shouldBe emptyList()
            f.sent shouldBe emptyList()
            verify(exactly = 0) { f.permissionService.grantPermission(any(), any(), any(), any()) }
        }

        "a transient failure to resolve it is thrown too, and says it may succeed later" {
            val f = Fixture(resolverAnswering(UserContextResult.TransientFailure("503")))

            shouldThrow<UserContextUnavailableException> { f.service.start(request()) }.message shouldContain
                    "may succeed later"
            f.created shouldBe emptyList()
        }

        "a provider that throws fails the start the same way: the resolver turns it into a transient failure" {
            val throwing =
                mockk<UserContextProvider> {
                    every { provideUserContext(any(), any()) } throws RuntimeException("connection reset")
                }
            val f = Fixture(UserSessionContextResolver(throwing))

            shouldThrow<UserContextUnavailableException> { f.service.start(request()) }
            f.created shouldBe emptyList()
        }
    })
