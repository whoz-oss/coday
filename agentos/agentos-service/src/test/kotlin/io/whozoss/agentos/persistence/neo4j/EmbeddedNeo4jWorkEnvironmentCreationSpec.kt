package io.whozoss.agentos.persistence.neo4j

import com.ninjasquad.springmockk.MockkBean
import com.ninjasquad.springmockk.SpykBean
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.git.CaseWorkspaceWorker
import io.whozoss.agentos.git.GitAvailability
import io.whozoss.agentos.git.GitRepositoryAssociationService
import io.whozoss.agentos.git.GitRepositorySettings
import io.whozoss.agentos.git.WorkEnvironmentService
import io.whozoss.agentos.git.WorktreeAutomation
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.util.UUID

/**
 * Creating a case allocates its work environment **before** the case is written, in the transaction that creates the
 * case (#2242, step 2). So a case write that fails must take the environment with it, and an environment must never
 * exist for a case that does not. Real Spring transactions on embedded Neo4j, with the case repository spied to fail
 * after the allocation.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@TestPropertySource(properties = ["agentos.git.workspaces.enabled=true"])
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jWorkEnvironmentCreationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var namespaces: NamespaceRepository

    @Autowired lateinit var caseService: CaseService

    @Autowired lateinit var environments: WorkEnvironmentService

    @Autowired lateinit var driver: Driver

    @SpykBean lateinit var cases: CaseRepository

    @MockkBean(relaxed = true)
    lateinit var associations: GitRepositoryAssociationService

    @MockkBean(relaxed = true)
    lateinit var gitAvailability: GitAvailability

    @MockkBean(relaxed = true)
    lateinit var worker: CaseWorkspaceWorker

    private fun environmentNodes(): Int =
        driver.session().use { it.run("MATCH (e:WorkEnvironment) RETURN count(e) AS n").single()["n"].asInt() }

    private fun caseNodes(): Int = driver.session().use { it.run("MATCH (c:Case) RETURN count(c) AS n").single()["n"].asInt() }

    init {
        beforeEach {
            Neo4jContainerSupport.clearDatabase(driver)
            every { gitAvailability.isAvailable() } returns true
        }

        fun automationOn(namespaceId: UUID) {
            every { associations.worktreeAutomation(namespaceId) } returns WorktreeAutomation.ENABLED
            every { associations.findAutomaticSettings(namespaceId) } returns
                GitRepositorySettings(
                    configId = UUID.randomUUID(),
                    namespaceId = namespaceId,
                    repositoryUrl = "https://forge.example/org/project.git",
                    mainBranch = "main",
                    serviceAuthSettingId = UUID.randomUUID(),
                    autoWorktreeForRootCases = true,
                    setupCommand = null,
                    gitRootPath = "/srv/work/clone",
                )
        }

        "a case created under automation carries the environment allocated for it, both stored" {
            val ns = namespaces.save(Namespace(name = "allocation"))
            automationOn(ns.id)

            val created = caseService.create(Case(namespaceId = ns.id, title = "Equipped"))

            created.environmentId shouldBe created.id
            environments.findActiveById(created.id)!!.createdForCaseId shouldBe created.id
            caseService.findById(created.id)!!.environmentId shouldBe created.id
        }

        "a case write that fails after the allocation rolls the environment back" {
            val ns = namespaces.save(Namespace(name = "rollback"))
            automationOn(ns.id)
            val caseId = UUID.randomUUID()
            every { cases.save(match { it.id == caseId }) } throws IllegalStateException("the case write failed")

            shouldThrow<IllegalStateException> {
                caseService.create(Case(metadata = EntityMetadata(id = caseId), namespaceId = ns.id))
            }

            environments.findByIds(listOf(caseId), withRemoved = true) shouldBe emptyList()
            environmentNodes() shouldBe 0
            caseNodes() shouldBe 0
        }

        "a case id already taken is refused as a conflict, and nothing is allocated" {
            val ns = namespaces.save(Namespace(name = "taken"))
            automationOn(ns.id)
            val first = caseService.create(Case(namespaceId = ns.id))

            shouldThrow<ConflictException> {
                caseService.create(Case(metadata = EntityMetadata(id = first.id), namespaceId = ns.id))
            }

            environmentNodes() shouldBe 1
            caseNodes() shouldBe 1
        }

        "a case on the namespace root writes no environment, and no read of the environments is needed to know it" {
            val ns = namespaces.save(Namespace(name = "root"))
            every { associations.worktreeAutomation(ns.id) } returns WorktreeAutomation.DISABLED

            caseService.create(Case(namespaceId = ns.id)).environmentId shouldBe null

            environmentNodes() shouldBe 0
        }
    }
}
