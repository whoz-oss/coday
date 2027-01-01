package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseContinuationService
import io.whozoss.agentos.caseFlow.ContinuedCase
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/**
 * Unit tests for the wiring of [CasePluginConfiguration]: it holds no business logic, so what is checked here is
 * that the plugin it produces reads cases through [CaseToolService], starts them through [CaseStarterService] and
 * shares them through [CaseSharingService]. The guards of the read side (existence, namespace, Case READ) are in
 * [CaseToolServiceUnitSpec].
 */
class CasePluginConfigurationUnitSpec :
    StringSpec({

        val namespaceId: UUID = UUID.randomUUID()
        val userId: UUID = UUID.randomUUID()

        fun context(user: UUID?) =
            ToolContext(namespaceId = namespaceId, userId = user, userExternalId = null, caseEvents = emptyList())

        fun configuration(
            caseToolService: CaseToolService,
            properties: CasePluginConfigProperties = CasePluginConfigProperties(forUserEnabled = true),
            caseContinuationService: CaseContinuationService = mockk(),
            userService: UserService = mockk(),
        ) = CasePluginConfiguration(
            caseToolService,
            mockk<CaseStarterService>(),
            mockk<CaseSharingService>(),
            mockk<CaseHistoryService>(),
            caseContinuationService,
            userService,
            properties,
        )

        "ReadCase reads through the CaseToolService, with the namespace, the user and the current case of the ToolContext" {
            val caseId = UUID.randomUUID()
            val currentCaseId = UUID.randomUUID()
            val caseToolService = mockk<CaseToolService>()
            every { caseToolService.findCaseEvents(caseId, namespaceId, userId, currentCaseId) } returns
                CaseLookup.Found(emptyList<CaseEvent>())
            val plugin = configuration(caseToolService).caseToolPlugin() as CaseToolPlugin
            val ctx = context(userId).copy(runCaseId = currentCaseId)
            val readCase = plugin.provideTools(config = null, context = ctx).filterIsInstance<ReadCaseTool>().single()

            val result = readCase.execute(ReadCaseTool.Input(caseId = caseId.toString()), ctx)

            result.success shouldBe true
            verify(exactly = 1) { caseToolService.findCaseEvents(caseId, namespaceId, userId, currentCaseId) }
        }

        "a not found from the CaseToolService is the NOT_FOUND of ReadCase, whatever the reason" {
            val caseId = UUID.randomUUID()
            val caseToolService = mockk<CaseToolService>()
            every { caseToolService.findCaseEvents(any(), any(), any(), any()) } returns CaseLookup.NotFound
            val plugin = configuration(caseToolService).caseToolPlugin() as CaseToolPlugin
            val ctx = context(userId)
            val readCase = plugin.provideTools(config = null, context = ctx).filterIsInstance<ReadCaseTool>().single()

            val result = readCase.execute(ReadCaseTool.Input(caseId = caseId.toString()), ctx)

            result.success shouldBe false
            result.errorType shouldBe "NOT_FOUND"
        }

        "an anonymous run hands a null user to the CaseToolService, which decides" {
            val caseId = UUID.randomUUID()
            val caseToolService = mockk<CaseToolService>()
            every { caseToolService.findCaseEvents(caseId, namespaceId, null, null) } returns CaseLookup.NotFound
            val plugin = configuration(caseToolService).caseToolPlugin() as CaseToolPlugin
            val ctx = context(null)
            val readCase = plugin.provideTools(config = null, context = ctx).filterIsInstance<ReadCaseTool>().single()

            readCase.execute(ReadCaseTool.Input(caseId = caseId.toString()), ctx).errorType shouldBe "NOT_FOUND"

            verify(exactly = 1) { caseToolService.findCaseEvents(caseId, namespaceId, null, null) }
        }

        "ShareCase shares through the CaseSharingService of the configuration" {
            val caseId = UUID.randomUUID()
            val caseSharingService = mockk<CaseSharingService>()
            every { caseSharingService.share(any()) } returns emptyList()
            val plugin =
                CasePluginConfiguration(
                    mockk<CaseToolService>(),
                    mockk<CaseStarterService>(),
                    caseSharingService,
                    mockk<CaseHistoryService>(),
                    mockk<CaseContinuationService>(),
                    mockk<UserService>(),
                    CasePluginConfigProperties(),
                ).caseToolPlugin() as CaseToolPlugin
            val ctx = context(userId)
            val shareCase = plugin.provideTools(config = null, context = ctx).filterIsInstance<ShareCaseTool>().single()

            val result =
                shareCase.execute(
                    ShareCaseTool.Input(caseId = caseId.toString(), members = listOf(ShareCaseTool.Member(externalId = "a@b.c"))),
                    ctx,
                )

            result.success shouldBe true
            verify(exactly = 1) { caseSharingService.share(match { it.caseId == caseId && it.callerUserId == userId }) }
        }

        "ListCases lists through the CaseHistoryService of the configuration, for the user and the namespace of the ToolContext" {
            val caseHistoryService = mockk<CaseHistoryService>()
            every { caseHistoryService.listCases(any(), any(), any(), any(), any(), any()) } returns CaseListing(emptyList(), 0)
            val plugin =
                CasePluginConfiguration(
                    mockk<CaseToolService>(),
                    mockk<CaseStarterService>(),
                    mockk<CaseSharingService>(),
                    caseHistoryService,
                    mockk<CaseContinuationService>(),
                    mockk<UserService>(),
                    CasePluginConfigProperties(),
                ).caseToolPlugin() as CaseToolPlugin
            val ctx = context(userId)
            val listCases = plugin.provideTools(config = null, context = ctx).filterIsInstance<ListCasesTool>().single()

            listCases.execute(ListCasesTool.Input(), ctx).success shouldBe true

            verify(exactly = 1) { caseHistoryService.listCases(userId, namespaceId, any(), any(), any(), any()) }
        }

        "GetCase gets the card through the CaseToolService of the configuration, with the namespace, the user and the current case of the ToolContext" {
            val caseId = UUID.randomUUID()
            val caseToolService = mockk<CaseToolService>()
            every { caseToolService.findCaseCard(caseId, namespaceId, userId, any()) } returns CaseLookup.NotFound
            val plugin = configuration(caseToolService).caseToolPlugin() as CaseToolPlugin
            val ctx = context(userId)
            val getCase = plugin.provideTools(config = null, context = ctx).filterIsInstance<GetCaseTool>().single()

            val result = getCase.execute(GetCaseTool.Input(case = "agentos://case/$caseId"), ctx)

            result.errorType shouldBe "NOT_FOUND"
            verify(exactly = 1) { caseToolService.findCaseCard(caseId, namespaceId, userId, any()) }
        }

        "ContinueInNewCase continues through the CaseContinuationService of the configuration, for the user and the case of the ToolContext" {
            val caller = User(metadata = EntityMetadata(id = userId), externalId = "caller")
            val currentCaseId = UUID.randomUUID()
            val newCase = Case(namespaceId = namespaceId, title = "Continued: x", continuedFromCaseId = currentCaseId)
            val userService = mockk<UserService>()
            every { userService.findById(userId) } returns caller
            val continuationService = mockk<CaseContinuationService>()
            every { continuationService.isAnsweringHandoff(currentCaseId) } returns false
            every { continuationService.continueCase(currentCaseId, namespaceId, null, false, caller) } returns
                ContinuedCase(newCase, created = true)
            every { continuationService.readableNamespaces(caller) } returns emptyList()
            val plugin =
                configuration(
                    mockk<CaseToolService>(),
                    caseContinuationService = continuationService,
                    userService = userService,
                ).caseToolPlugin() as CaseToolPlugin
            val ctx = context(userId).copy(runCaseId = currentCaseId)
            val continueInNewCase = plugin.provideTools(config = null, context = ctx).filterIsInstance<ContinueInNewCaseTool>().single()

            val result = continueInNewCase.execute(ContinueInNewCaseTool.Input(), ctx)

            result.success shouldBe true
            verify(exactly = 1) { continuationService.continueCase(currentCaseId, namespaceId, null, false, caller) }
        }

        "the plugin it produces is the CASE integration, with its eleven tools when starting for another user is enabled" {
            val plugin = configuration(mockk<CaseToolService>()).caseToolPlugin()

            plugin.integrationType shouldBe CaseToolPlugin.INTEGRATION_TYPE
            plugin.provideTools(config = null, context = context(userId)).map { it.name } shouldBe
                listOf(
                    "ReadCase",
                    "FreeCaseStarter",
                    "FreeCaseStarterForUser",
                    "ShareCase",
                    "ClearContext",
                    "CompactContext",
                    "CurrentCase",
                    "GetCase",
                    "ListCases",
                    "SearchCases",
                    "ContinueInNewCase",
                )
        }

        "FreeCaseStarterForUser is off by default: the properties as shipped give a plugin without it" {
            CasePluginConfigProperties().forUserEnabled shouldBe false
            val plugin = configuration(mockk<CaseToolService>(), CasePluginConfigProperties()).caseToolPlugin()

            plugin.provideTools(config = null, context = context(userId)).map { it.name } shouldBe
                listOf(
                    "ReadCase",
                    "FreeCaseStarter",
                    "ShareCase",
                    "ClearContext",
                    "CompactContext",
                    "CurrentCase",
                    "GetCase",
                    "ListCases",
                    "SearchCases",
                    "ContinueInNewCase",
                )
        }
    })
