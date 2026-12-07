package io.whozoss.agentos.app

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.CaseResourceBinding
import io.whozoss.agentos.git.CaseResourceStatus
import io.whozoss.agentos.git.CaseWorkspaceAccess
import io.whozoss.agentos.git.CaseWorkspaceResolver
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.git.InMemoryCaseResourceBindingService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpStatus
import org.springframework.security.access.AccessDeniedException
import org.springframework.web.server.ResponseStatusException
import java.nio.file.Files
import java.util.UUID

/** Where a case family's worktree is, for an app granted `caseWorkspaces` only, and only once READY. */
class AppCaseWorkspaceControllerSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val user = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "owner@example.com")
        val root = Case(metadata = EntityMetadata(), namespaceId = namespaceId, title = "Factory run")
        val step = Case(metadata = EntityMetadata(), namespaceId = namespaceId, title = "step", parentCaseId = root.id)
        val properties =
            AppProperties(
                listOf(
                    AppProperties.Registration(name = "factory", key = "factory-secret", caseWorkspaces = true),
                    AppProperties.Registration(name = "coday-durable", key = "durable-secret"),
                ),
            )

        class Fixture(
            val controller: AppCaseWorkspaceController,
            val bindings: InMemoryCaseResourceBindingService,
            val access: CaseWorkspaceAccess,
        )

        fun fixture(gitWorkspaces: Boolean = true): Fixture {
            val storage =
                ExchangeStorageService(
                    ExchangeStorageConfigProperties(mountRoot = Files.createTempDirectory("agentos-app-ws-").toString()),
                    listOf(GitMetadataEntries()),
                )
            val byId = listOf(root, step).associateBy { it.id }
            val cases = mockk<CaseRepository> { every { findByIds(any(), any()) } answers { firstArg<Collection<UUID>>().mapNotNull { byId[it] } } }
            val bindings = InMemoryCaseResourceBindingService()
            val resolver = CaseWorkspaceResolver(cases, bindings, storage)
            val provider = mockk<ObjectProvider<CaseWorkspaceResolver>> { every { ifAvailable } returns resolver.takeIf { gitWorkspaces } }
            val access = mockk<CaseWorkspaceAccess>(relaxed = true)
            val accessProvider = mockk<ObjectProvider<CaseWorkspaceAccess>> { every { ifAvailable } returns access.takeIf { gitWorkspaces } }
            return Fixture(AppCaseWorkspaceController(properties, provider, accessProvider), bindings, access)
        }

        fun equip(
            f: Fixture,
            status: CaseResourceStatus,
        ) = f.bindings.create(
            CaseResourceBinding(
                rootCaseId = root.id,
                namespaceId = namespaceId,
                integrationConfigId = UUID.randomUUID(),
                status = status,
                baseSha = "abc123",
                failureReason = if (status == CaseResourceStatus.FAILED) "clone failed" else null,
            ),
        )

        "a READY family gives the root case's worktree path, from any case of the family" {
            val f = fixture()
            equip(f, CaseResourceStatus.READY)

            val view = f.controller.get("factory-secret", user, step.id)

            view.equipped shouldBe true
            view.rootCaseId shouldBe root.id
            view.status shouldBe CaseResourceStatus.READY
            view.repositoryPath!! shouldEndWith "/repo"
            view.repositoryPath!!.contains(root.id.toString()) shouldBe true
            view.baseSha shouldBe "abc123"
            verify { f.access.require(user.id.toString(), match { it.ownerCaseId == root.id }, Action.READ) }
        }

        "no path while the workspace is preparing or failed" {
            for (status in listOf(CaseResourceStatus.PREPARING, CaseResourceStatus.FAILED)) {
                val f = fixture()
                equip(f, status)

                val view = f.controller.get("factory-secret", user, root.id)

                view.status shouldBe status
                view.repositoryPath shouldBe null
            }
        }

        "an ordinary family, or Git workspaces disabled, is not equipped" {
            fixture().controller.get("factory-secret", user, root.id).equipped shouldBe false
            fixture(gitWorkspaces = false).controller.get("factory-secret", user, root.id).equipped shouldBe false
        }

        "an unknown key is 401, an app without caseWorkspaces is 403" {
            val f = fixture()
            equip(f, CaseResourceStatus.READY)

            shouldThrow<ResponseStatusException> { f.controller.get(null, user, root.id) }.statusCode shouldBe HttpStatus.UNAUTHORIZED
            shouldThrow<ResponseStatusException> { f.controller.get("guess", user, root.id) }.statusCode shouldBe HttpStatus.UNAUTHORIZED
            shouldThrow<ResponseStatusException> { f.controller.get("durable-secret", user, root.id) }.statusCode shouldBe HttpStatus.FORBIDDEN
        }

        "a caller without access to the family's owner case is refused" {
            val f = fixture()
            equip(f, CaseResourceStatus.READY)
            every { f.access.require(any(), any(), any()) } throws AccessDeniedException("Case workspace access denied")

            shouldThrow<AccessDeniedException> { f.controller.get("factory-secret", user, step.id) }
        }
    })
