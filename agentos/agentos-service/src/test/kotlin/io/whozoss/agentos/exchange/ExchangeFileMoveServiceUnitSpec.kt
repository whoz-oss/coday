package io.whozoss.agentos.exchange

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.project.InMemoryProjectRepository
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.project.ProjectService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.sdk.api.project.ExchangeFileMoveRequest
import io.whozoss.agentos.sdk.api.project.ExchangeLocation
import io.whozoss.agentos.sdk.api.project.ProjectVisibility
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.springframework.security.access.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The move of a file between the namespace files and the files of a project, or between two projects: the rights
 * matrix, the create-only copy, the rollback, and the preview of the references.
 */
class ExchangeFileMoveServiceUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val caller = UUID.randomUUID()

        class Fixture {
            val mount: Path = Files.createTempDirectory("agentos-file-move-")
            val storage =
                ExchangeStorageService(ExchangeStorageConfigProperties(mountRoot = mount.toString()), listOf(GitMetadataEntries()))
            val projects = InMemoryProjectRepository()
            val alpha = projects.save(Project(namespaceId = namespaceId, name = "Alpha"))
            val beta = projects.save(Project(namespaceId = namespaceId, name = "Beta"))
            val foreign = projects.save(Project(namespaceId = UUID.randomUUID(), name = "Foreign"))

            var administersNamespace = false
            var readsNamespace = true
            val readableProjects = mutableSetOf(alpha.id, beta.id)
            val administeredProjects = mutableSetOf<UUID>()
            val cases = mutableListOf<Case>()
            val messages = mutableListOf<MessageEvent>()

            val permissions =
                mockk<PermissionService> {
                    every { hasPermission(caller.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.WRITE) } answers {
                        administersNamespace
                    }
                    every { hasPermission(caller.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } answers {
                        readsNamespace
                    }
                }
            val policy =
                mockk<ProjectAccessPolicy> {
                    every { canRead(caller, any()) } answers { secondArg<UUID>() in readableProjects }
                    every { canAdminister(caller, any()) } answers { secondArg<UUID>() in administeredProjects }
                }
            val projectService = mockk<ProjectService> { every { findById(any(), any()) } answers { projects.findById(firstArg()) } }
            val namespaces =
                mockk<NamespaceService> {
                    every { findById(any(), any()) } answers {
                        Namespace(metadata = EntityMetadata(id = firstArg()), name = "ns").takeIf { firstArg<UUID>() == namespaceId }
                    }
                }
            val caseService =
                mockk<CaseService> {
                    every { findByProject(any()) } answers { cases.filter { it.projectId == firstArg<UUID>() } }
                    every { findByParent(namespaceId) } answers { cases.toList() }
                }
            val events =
                mockk<CaseEventService> {
                    every { searchMessages(any(), any(), any()) } answers {
                        val ids = firstArg<Collection<UUID>>()
                        val term = secondArg<String>()
                        messages.filter { it.caseId in ids && (it.content.single() as MessageContent.Text).content.contains(term) }
                    }
                }
            val service = ExchangeFileMoveService(storage, projectService, policy, namespaces, permissions, caseService, events)

            val namespaceRoot: Path get() = storage.namespaceRoot(namespaceId)

            fun projectRoot(project: Project): Path = storage.projectRoot(namespaceId, project.id)

            fun write(
                root: Path,
                path: String,
                text: String = "hello",
            ) {
                root.resolve(path).also { it.parent.createDirectories() }.writeText(text)
            }

            fun request(
                from: ExchangeLocation,
                to: ExchangeLocation,
            ) = ExchangeFileMoveRequest(from, to)

            fun namespaceAt(path: String = "doc.md") = ExchangeLocation(ExchangeScope.NAMESPACE, namespaceId, path)

            fun projectAt(
                project: Project,
                path: String = "",
            ) = ExchangeLocation(ExchangeScope.PROJECT, project.id, path)
        }

        "a namespace administrator moves a file from the namespace files to a project" {
            val f = Fixture()
            f.administersNamespace = true
            f.write(f.namespaceRoot, "docs/doc.md")

            val moved = f.service.move(caller, f.request(f.namespaceAt("docs/doc.md"), f.projectAt(f.alpha)))

            moved.scope shouldBe ExchangeScope.PROJECT
            moved.path shouldBe "docs/doc.md"
            f.projectRoot(f.alpha).resolve("docs/doc.md").readText() shouldBe "hello"
            f.namespaceRoot.resolve("docs/doc.md").exists() shouldBe false
        }

        "the file can be renamed on the way, and goes back from a project to the namespace" {
            val f = Fixture()
            f.administersNamespace = true
            f.write(f.projectRoot(f.alpha), "notes.md", "memo")

            f.service.move(caller, f.request(f.projectAt(f.alpha, "notes.md"), f.namespaceAt("shared/memo.md")))

            f.namespaceRoot.resolve("shared/memo.md").readText() shouldBe "memo"
            f.projectRoot(f.alpha).resolve("notes.md").exists() shouldBe false
        }

        "the administrator of both projects, who does not administer the namespace, moves a file between them" {
            val f = Fixture()
            f.administeredProjects += listOf(f.alpha.id, f.beta.id)
            f.write(f.projectRoot(f.alpha), "a.txt")

            f.service.move(caller, f.request(f.projectAt(f.alpha, "a.txt"), f.projectAt(f.beta)))

            f.projectRoot(f.beta).resolve("a.txt").exists() shouldBe true
            f.projectRoot(f.alpha).resolve("a.txt").exists() shouldBe false
        }

        "the administrator of only one of the two projects cannot move: 403, and nothing changes" {
            val f = Fixture()
            f.administeredProjects += f.alpha.id
            f.write(f.projectRoot(f.alpha), "a.txt")

            shouldThrow<AccessDeniedException> { f.service.move(caller, f.request(f.projectAt(f.alpha, "a.txt"), f.projectAt(f.beta))) }

            f.projectRoot(f.alpha).resolve("a.txt").exists() shouldBe true
            f.projectRoot(f.beta).resolve("a.txt").exists() shouldBe false
        }

        "a project administrator cannot move a file to or from the namespace files" {
            val f = Fixture()
            f.administeredProjects += f.alpha.id
            f.write(f.namespaceRoot, "doc.md")
            f.write(f.projectRoot(f.alpha), "p.md")

            shouldThrow<AccessDeniedException> { f.service.move(caller, f.request(f.namespaceAt("doc.md"), f.projectAt(f.alpha))) }
            shouldThrow<AccessDeniedException> { f.service.move(caller, f.request(f.projectAt(f.alpha, "p.md"), f.namespaceAt("p.md"))) }
        }

        "somebody who cannot read the source gets a 404, so that the place is not revealed" {
            val f = Fixture()
            f.administersNamespace = true
            f.readableProjects.clear()
            f.write(f.projectRoot(f.alpha), "a.txt")

            shouldThrow<ResourceNotFoundException> { f.service.move(caller, f.request(f.projectAt(f.alpha, "a.txt"), f.namespaceAt("a.txt"))) }
        }

        "an existing destination is a 409 and nothing is lost" {
            val f = Fixture()
            f.administersNamespace = true
            f.write(f.namespaceRoot, "doc.md", "from the namespace")
            f.write(f.projectRoot(f.alpha), "doc.md", "already there")

            shouldThrow<ConflictException> { f.service.move(caller, f.request(f.namespaceAt("doc.md"), f.projectAt(f.alpha))) }

            f.namespaceRoot.resolve("doc.md").readText() shouldBe "from the namespace"
            f.projectRoot(f.alpha).resolve("doc.md").readText() shouldBe "already there"
        }

        "a missing source file is a 404" {
            val f = Fixture()
            f.administersNamespace = true

            shouldThrow<ResourceNotFoundException> { f.service.move(caller, f.request(f.namespaceAt("nope.md"), f.projectAt(f.alpha))) }
        }

        "a folder is not a file to move: 404" {
            val f = Fixture()
            f.administersNamespace = true
            f.write(f.namespaceRoot, "folder/inside.md")

            shouldThrow<ResourceNotFoundException> { f.service.move(caller, f.request(f.namespaceAt("folder"), f.projectAt(f.alpha))) }
        }

        "a private project the caller cannot read is a 404 before any other rule, so that its existence is not revealed" {
            val f = Fixture()
            val secret = f.projects.save(Project(namespaceId = namespaceId, name = "Secret", visibility = ProjectVisibility.PRIVATE))
            f.write(f.namespaceRoot, "doc.md")

            // Not an administrator: a public project would answer 403, and a foreign one 400. Here, 404 as for an unknown id.
            shouldThrow<ResourceNotFoundException> { f.service.move(caller, f.request(f.namespaceAt("doc.md"), f.projectAt(secret))) }
            shouldThrow<ResourceNotFoundException> { f.service.preview(caller, f.request(f.namespaceAt("doc.md"), f.projectAt(secret))) }
            shouldThrow<ResourceNotFoundException> { f.service.preview(caller, f.request(f.projectAt(secret, "a.txt"), f.namespaceAt("a.txt"))) }
        }

        "a private project the caller reads is resolved like any other" {
            val f = Fixture()
            val secret = f.projects.save(Project(namespaceId = namespaceId, name = "Secret", visibility = ProjectVisibility.PRIVATE))
            f.readableProjects += secret.id
            f.administersNamespace = true
            f.write(f.namespaceRoot, "doc.md")

            f.service.move(caller, f.request(f.namespaceAt("doc.md"), f.projectAt(secret)))

            f.projectRoot(secret).resolve("doc.md").exists() shouldBe true
        }

        "the case scope is refused, and so is a move from a place to itself" {
            val f = Fixture()
            f.administersNamespace = true
            val caseLocation = ExchangeLocation(ExchangeScope.CASE, UUID.randomUUID(), "a.txt")

            shouldThrow<BadRequestException> { f.service.move(caller, f.request(caseLocation, f.projectAt(f.alpha))) }
            shouldThrow<BadRequestException> { f.service.move(caller, f.request(f.projectAt(f.alpha, "a.txt"), f.projectAt(f.alpha))) }
            shouldThrow<BadRequestException> { f.service.move(caller, f.request(f.namespaceAt(), f.namespaceAt("b.md"))) }
        }

        "a project of another namespace is refused: 400, and an unknown project is a 404" {
            val f = Fixture()
            f.administersNamespace = true
            f.write(f.namespaceRoot, "doc.md")

            shouldThrow<BadRequestException> { f.service.move(caller, f.request(f.namespaceAt("doc.md"), f.projectAt(f.foreign))) }
            shouldThrow<ResourceNotFoundException> {
                f.service.move(
                    caller,
                    f.request(f.namespaceAt("doc.md"), ExchangeLocation(ExchangeScope.PROJECT, UUID.randomUUID())),
                )
            }
        }

        "a source path is required" {
            val f = Fixture()
            f.administersNamespace = true

            shouldThrow<BadRequestException> { f.service.move(caller, f.request(f.namespaceAt("  "), f.projectAt(f.alpha))) }
        }

        "when the source cannot be removed, the copy is taken back and the failure is returned: never in both places" {
            val f = Fixture()
            f.administersNamespace = true
            f.write(f.namespaceRoot, "doc.md")
            // A storage whose delete of the source fails, the real one for everything else.
            val failing = io.mockk.spyk(f.storage)
            every { failing.delete(f.namespaceRoot, "doc.md") } throws java.io.IOException("read-only file system")
            val service =
                ExchangeFileMoveService(failing, f.projectService, f.policy, f.namespaces, f.permissions, f.caseService, f.events)

            shouldThrow<BadRequestException> { service.move(caller, f.request(f.namespaceAt("doc.md"), f.projectAt(f.alpha))) }

            f.namespaceRoot.resolve("doc.md").exists() shouldBe true
            f.projectRoot(f.alpha).resolve("doc.md").exists() shouldBe false
        }

        // -------------------------------------------------------------------------
        // Preview
        // -------------------------------------------------------------------------

        fun message(
            case: Case,
            text: String,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = case.id,
            actor = Actor(id = "u", displayName = "U", role = ActorRole.USER),
            content = listOf(MessageContent.Text(text)),
        )

        "the preview lists the cases of the source project whose messages mention the file" {
            val f = Fixture()
            f.administersNamespace = true
            f.write(f.projectRoot(f.alpha), "plan.md")
            val mentioning = Case(namespaceId = namespaceId, title = "Mentions it", projectId = f.alpha.id)
            val silent = Case(namespaceId = namespaceId, title = "Silent", projectId = f.alpha.id)
            val elsewhere = Case(namespaceId = namespaceId, title = "Elsewhere", projectId = f.beta.id)
            f.cases += listOf(mentioning, silent, elsewhere)
            f.messages += message(mentioning, "see plan.md for details")
            f.messages += message(silent, "nothing about it")
            f.messages += message(elsewhere, "plan.md again")

            val preview = f.service.preview(caller, f.request(f.projectAt(f.alpha, "plan.md"), f.namespaceAt("plan.md")))

            preview.referencingCases.map { it.title } shouldBe listOf("Mentions it")
            preview.referencingCaseCount shouldBe 1
            preview.truncated shouldBe false
        }

        "from the namespace files, the preview covers the namespace-level cases only" {
            val f = Fixture()
            f.administersNamespace = true
            val atNamespace = Case(namespaceId = namespaceId, title = "At namespace")
            val inProject = Case(namespaceId = namespaceId, title = "In a project", projectId = f.alpha.id)
            f.cases += listOf(atNamespace, inProject)
            f.messages += message(atNamespace, "uses doc.md")
            f.messages += message(inProject, "uses doc.md too")

            val preview = f.service.preview(caller, f.request(f.namespaceAt("doc.md"), f.projectAt(f.alpha)))

            preview.referencingCases.map { it.title } shouldBe listOf("At namespace")
        }

        "the preview lists at most 20 cases and gives the real total" {
            val f = Fixture()
            f.administersNamespace = true
            val many = (1..25).map { Case(namespaceId = namespaceId, title = "Case $it", projectId = f.alpha.id) }
            f.cases += many
            many.forEach { f.messages += message(it, "reads plan.md") }

            val preview = f.service.preview(caller, f.request(f.projectAt(f.alpha, "plan.md"), f.namespaceAt("plan.md")))

            preview.referencingCases.size shouldBe 20
            preview.referencingCaseCount shouldBe 25
            preview.truncated shouldBe true
        }

        "a preview obeys the refusals of the move and moves nothing" {
            val f = Fixture()
            f.write(f.namespaceRoot, "doc.md")

            shouldThrow<AccessDeniedException> { f.service.preview(caller, f.request(f.namespaceAt("doc.md"), f.projectAt(f.alpha))) }

            f.namespaceRoot.resolve("doc.md").exists() shouldBe true
        }
    })
