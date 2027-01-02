package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID

/**
 * Shared case persistence contract tests.
 *
 * Subclasses activate a specific persistence mode (Testcontainers or embedded)
 * and inherit all test cases, ensuring both modes satisfy the same contract.
 *
 * A [Namespace] node must exist before [Case] nodes are saved because
 * [io.whozoss.agentos.caseFlow.CaseNodeNeo4jRepository.findActiveByNamespaceId] traverses the BELONGS_TO
 * edge to the Namespace node. [namespaceRepo] is used to pre-create namespaces.
 */
abstract class AbstractCasePersistenceSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired
    lateinit var repo: CaseRepository

    @Autowired
    lateinit var namespaceRepo: NamespaceRepository

    @Autowired
    lateinit var driver: Driver

    fun namespace() = Namespace(metadata = EntityMetadata(), name = "test-ns")

    fun case(
        namespaceId: UUID,
        status: CaseStatus = CaseStatus.CREATED,
    ) = Case(metadata = EntityMetadata(), namespaceId = namespaceId, status = status)

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "lastModifiedByProject gives the latest modification of the non-removed cases of each project" {
            val ns = namespaceRepo.save(namespace())
            val busy = UUID.randomUUID()
            val quiet = UUID.randomUUID()
            val empty = UUID.randomUUID()
            val first = repo.save(case(ns.id).copy(projectId = busy))
            val second = repo.save(case(ns.id).copy(projectId = busy))
            repo.save(case(ns.id).copy(projectId = quiet))
            // A removed case of the project no longer counts.
            val removed = repo.save(case(ns.id).copy(projectId = quiet))
            repo.delete(removed.id)
            repo.save(case(ns.id))

            val result = repo.lastModifiedByProject(listOf(busy, quiet, empty))

            result.keys shouldBe setOf(busy, quiet)
            result.getValue(busy) shouldBe listOf(first, second).maxOf { it.metadata.modified }
        }

        "lastModifiedByProject of no project is empty" {
            repo.lastModifiedByProject(emptyList()).size shouldBe 0
        }

        "save and findByIds returns the same case" {
            val ns = namespaceRepo.save(namespace())
            val saved = repo.save(case(ns.id))
            val found = repo.findByIds(listOf(saved.id))
            found shouldHaveSize 1
            found.first().id shouldBe saved.id
            found.first().status shouldBe CaseStatus.CREATED
        }

        "save and findByIds round-trips reasoningEffort, absent by default" {
            val ns = namespaceRepo.save(namespace())
            val withEffort = repo.save(case(ns.id).copy(reasoningEffort = ReasoningEffort.MAX))
            val withoutEffort = repo.save(case(ns.id))

            val found = repo.findByIds(listOf(withEffort.id, withoutEffort.id)).associateBy { it.id }

            found.getValue(withEffort.id).reasoningEffort shouldBe ReasoningEffort.MAX
            found.getValue(withoutEffort.id).reasoningEffort.shouldBeNull()
        }

        "save and findByIds round-trips modelName, absent by default" {
            val ns = namespaceRepo.save(namespace())
            val withModel = repo.save(case(ns.id).copy(modelName = "BIG"))
            val withoutModel = repo.save(case(ns.id))

            val found = repo.findByIds(listOf(withModel.id, withoutModel.id)).associateBy { it.id }

            found.getValue(withModel.id).modelName shouldBe "BIG"
            found.getValue(withoutModel.id).modelName.shouldBeNull()
        }

        "save and findByIds round-trips summary and summaryMessageCount, absent by default" {
            val ns = namespaceRepo.save(namespace())
            val summarized = repo.save(case(ns.id).copy(summary = "Billing migration, in progress.", summaryMessageCount = 4))
            val plain = repo.save(case(ns.id))

            val found = repo.findByIds(listOf(summarized.id, plain.id)).associateBy { it.id }

            found.getValue(summarized.id).summary shouldBe "Billing migration, in progress."
            found.getValue(summarized.id).summaryMessageCount shouldBe 4
            found.getValue(plain.id).summary.shouldBeNull()
            found.getValue(plain.id).summaryMessageCount.shouldBeNull()
        }

        "save and findByIds round-trips usedPersonalIntegration, false by default and stored only when true" {
            val ns = namespaceRepo.save(namespace())
            val used = repo.save(case(ns.id).copy(usedPersonalIntegration = true))
            val plain = repo.save(case(ns.id))

            val found = repo.findByIds(listOf(used.id, plain.id)).associateBy { it.id }

            found.getValue(used.id).usedPersonalIntegration.shouldBeTrue()
            found.getValue(plain.id).usedPersonalIntegration.shouldBeFalse()
            // A case saved before the property existed has no such property at all: it must read as false.
            driver.session().use {
                val stored = it.run("MATCH (c:Case {id: \$id}) RETURN c.usedPersonalIntegration AS flag", mapOf("id" to plain.id.toString()))
                stored.single()["flag"].isNull shouldBe true
            }
        }

        "save and findByIds round-trips invitedAgentNames in order, empty by default" {
            val ns = namespaceRepo.save(namespace())
            val withRoom = repo.save(case(ns.id).copy(invitedAgentNames = listOf("qa-architect", "security")))
            val withoutRoom = repo.save(case(ns.id))

            val found = repo.findByIds(listOf(withRoom.id, withoutRoom.id)).associateBy { it.id }

            found.getValue(withRoom.id).invitedAgentNames shouldBe listOf("qa-architect", "security")
            found.getValue(withoutRoom.id).invitedAgentNames shouldBe emptyList()
        }

        "findByParent returns cases for that namespace only" {
            val ns1 = namespaceRepo.save(namespace())
            val ns2 = namespaceRepo.save(namespace())
            repo.save(case(ns1.id))
            repo.save(case(ns1.id))
            repo.save(case(ns2.id))
            repo.findByParent(ns1.id) shouldHaveSize 2
            repo.findByParent(ns2.id) shouldHaveSize 1
        }

        "update: save with same id replaces the node" {
            val ns = namespaceRepo.save(namespace())
            val c = repo.save(case(ns.id))
            repo.save(c.copy(status = CaseStatus.RUNNING))
            val found = repo.findByIds(listOf(c.id))
            found.first().status shouldBe CaseStatus.RUNNING
        }

        "soft delete removes case from findByIds" {
            val ns = namespaceRepo.save(namespace())
            val c = repo.save(case(ns.id))
            repo.delete(c.id).shouldBeTrue()
            repo.findByIds(listOf(c.id)).shouldBeEmpty()
        }

        "double delete returns false" {
            val ns = namespaceRepo.save(namespace())
            val c = repo.save(case(ns.id))
            repo.delete(c.id).shouldBeTrue()
            repo.delete(c.id).shouldBeFalse()
        }

        "saving a case does not overwrite Namespace node properties" {
            // Regression: NamespaceNode.stub() used to write empty name/description
            // onto the existing Namespace node when the BELONGS_TO edge was saved
            // via the @Relationship field.
            val ns = namespaceRepo.save(Namespace(metadata = EntityMetadata(), name = "my-namespace", description = "important"))
            repo.save(case(ns.id))
            repo.save(case(ns.id))
            val found = namespaceRepo.findByIds(listOf(ns.id))
            found shouldHaveSize 1
            found.first().name shouldBe "my-namespace"
            found.first().description shouldBe "important"
        }

        "findActiveDescendants returns empty list when case has no children" {
            val ns = namespaceRepo.save(namespace())
            val root = repo.save(case(ns.id))
            repo.findActiveDescendants(root.id).shouldBeEmpty()
        }

        "findActiveDescendants returns direct children" {
            val ns = namespaceRepo.save(namespace())
            val root = repo.save(case(ns.id))
            val child1 = repo.save(case(ns.id).copy(parentCaseId = root.id))
            val child2 = repo.save(case(ns.id).copy(parentCaseId = root.id))
            repo.linkParentToChild(root.id, child1.id)
            repo.linkParentToChild(root.id, child2.id)
            val descendants = repo.findActiveDescendants(root.id)
            descendants shouldHaveSize 2
            descendants.map { it.id }.toSet() shouldBe setOf(child1.id, child2.id)
        }

        "findActiveDescendants returns multi-level descendants leaves first" {
            val ns = namespaceRepo.save(namespace())
            val root = repo.save(case(ns.id))
            val child = repo.save(case(ns.id).copy(parentCaseId = root.id))
            val grandchild = repo.save(case(ns.id).copy(parentCaseId = child.id))
            repo.linkParentToChild(root.id, child.id)
            repo.linkParentToChild(child.id, grandchild.id)
            val descendants = repo.findActiveDescendants(root.id)
            descendants shouldHaveSize 2
            // grandchild is at depth 2, child at depth 1 — grandchild must come first
            descendants.first().id shouldBe grandchild.id
            descendants.last().id shouldBe child.id
        }

        "findActiveDescendants excludes terminal-status descendants" {
            val ns = namespaceRepo.save(namespace())
            val root = repo.save(case(ns.id))
            val active = repo.save(case(ns.id).copy(parentCaseId = root.id))
            val killed = repo.save(case(ns.id, CaseStatus.KILLED).copy(parentCaseId = root.id))
            val errored = repo.save(case(ns.id, CaseStatus.ERROR).copy(parentCaseId = root.id))
            repo.linkParentToChild(root.id, active.id)
            repo.linkParentToChild(root.id, killed.id)
            repo.linkParentToChild(root.id, errored.id)
            val descendants = repo.findActiveDescendants(root.id)
            descendants shouldHaveSize 1
            descendants.first().id shouldBe active.id
        }

        "findActiveDescendants excludes soft-deleted descendants" {
            val ns = namespaceRepo.save(namespace())
            val root = repo.save(case(ns.id))
            val child = repo.save(case(ns.id).copy(parentCaseId = root.id))
            repo.linkParentToChild(root.id, child.id)
            repo.delete(child.id)
            repo.findActiveDescendants(root.id).shouldBeEmpty()
        }

        "findActiveDescendants does not include the root case itself" {
            val ns = namespaceRepo.save(namespace())
            val root = repo.save(case(ns.id))
            val child = repo.save(case(ns.id).copy(parentCaseId = root.id))
            repo.linkParentToChild(root.id, child.id)
            val descendants = repo.findActiveDescendants(root.id)
            descendants.map { it.id } shouldBe listOf(child.id)
        }

        "findDescendants returns empty list when case has no children" {
            val ns = namespaceRepo.save(namespace())
            val root = repo.save(case(ns.id))
            repo.findDescendants(root.id).shouldBeEmpty()
        }

        "findDescendants returns multi-level descendants whatever their status, leaves first" {
            val ns = namespaceRepo.save(namespace())
            val root = repo.save(case(ns.id))
            val child = repo.save(case(ns.id).copy(parentCaseId = root.id))
            val killed = repo.save(case(ns.id, CaseStatus.KILLED).copy(parentCaseId = root.id))
            val grandchild = repo.save(case(ns.id, CaseStatus.ERROR).copy(parentCaseId = child.id))
            repo.linkParentToChild(root.id, child.id)
            repo.linkParentToChild(root.id, killed.id)
            repo.linkParentToChild(child.id, grandchild.id)

            val descendants = repo.findDescendants(root.id)

            descendants.map { it.id }.toSet() shouldBe setOf(child.id, killed.id, grandchild.id)
            descendants shouldHaveSize 3
            // grandchild is at depth 2: it must come before its parent
            descendants.indexOfFirst { it.id == grandchild.id } shouldBe 0
        }

        "findDescendants excludes soft-deleted descendants and the root itself" {
            val ns = namespaceRepo.save(namespace())
            val root = repo.save(case(ns.id))
            val kept = repo.save(case(ns.id).copy(parentCaseId = root.id))
            val removed = repo.save(case(ns.id).copy(parentCaseId = root.id))
            repo.linkParentToChild(root.id, kept.id)
            repo.linkParentToChild(root.id, removed.id)
            repo.delete(removed.id)

            repo.findDescendants(root.id).map { it.id } shouldBe listOf(kept.id)
        }

        "findDescendants does not reach the siblings or the parent of the case" {
            val ns = namespaceRepo.save(namespace())
            val root = repo.save(case(ns.id))
            val child = repo.save(case(ns.id).copy(parentCaseId = root.id))
            val sibling = repo.save(case(ns.id).copy(parentCaseId = root.id))
            val grandchild = repo.save(case(ns.id).copy(parentCaseId = child.id))
            repo.linkParentToChild(root.id, child.id)
            repo.linkParentToChild(root.id, sibling.id)
            repo.linkParentToChild(child.id, grandchild.id)

            repo.findDescendants(child.id).map { it.id } shouldBe listOf(grandchild.id)
        }

        "scheduledPromptId round-trips through toDomain/fromDomain" {
            val ns = namespaceRepo.save(namespace())
            val spId = UUID.randomUUID()
            val saved = repo.save(case(ns.id).copy(scheduledPromptId = spId))
            val found = repo.findByIds(listOf(saved.id))
            found shouldHaveSize 1
            found.first().scheduledPromptId shouldBe spId
        }

        "scheduledPromptId is null when not set" {
            val ns = namespaceRepo.save(namespace())
            val saved = repo.save(case(ns.id))
            val found = repo.findByIds(listOf(saved.id))
            found.first().scheduledPromptId shouldBe null
        }

        "originCaseId round-trips, and a started case stays out of its origin's tree" {
            val ns = namespaceRepo.save(namespace())
            val origin = repo.save(case(ns.id))
            val started = repo.save(case(ns.id).copy(originCaseId = origin.id))

            val found = repo.findByIds(listOf(started.id)).single()
            found.originCaseId shouldBe origin.id
            found.parentCaseId shouldBe null
            repo.findActiveDescendants(origin.id) shouldBe emptyList()
            repo.countAncestorDepth(started.id) shouldBe 0
        }

        "continuedFromCaseId round-trips, absent by default, and is not an origin" {
            val ns = namespaceRepo.save(namespace())
            val source = repo.save(case(ns.id))
            val continued = repo.save(case(ns.id).copy(continuedFromCaseId = source.id))
            val plain = repo.save(case(ns.id))

            val found = repo.findByIds(listOf(continued.id, plain.id)).associateBy { it.id }

            found.getValue(continued.id).continuedFromCaseId shouldBe source.id
            found.getValue(continued.id).originCaseId.shouldBeNull()
            found.getValue(continued.id).parentCaseId.shouldBeNull()
            found.getValue(plain.id).continuedFromCaseId.shouldBeNull()
        }

        "save stamps modified on every write and the value round-trips correctly" {
            val ns = namespaceRepo.save(namespace())
            val first = repo.save(case(ns.id))

            // modified is set by Neo4jCaseRepository.save() from the injected Clock —
            // not by the caller. It must be non-null after the first save.
            first.metadata.modified shouldNotBe null

            val second = repo.save(first.copy(status = CaseStatus.RUNNING))

            second.metadata.modified shouldNotBe null
            second.status shouldBe CaseStatus.RUNNING

            // Verify the value persisted and round-trips through toDomain().
            val found = repo.findByIds(listOf(first.id)).first()
            found.metadata.modified shouldBe second.metadata.modified
        }

        "deleteByParent removes all cases in namespace without touching others" {
            val ns1 = namespaceRepo.save(namespace())
            val ns2 = namespaceRepo.save(namespace())
            repo.save(case(ns1.id))
            repo.save(case(ns1.id))
            val survivor = repo.save(case(ns2.id))
            val deleted = repo.deleteByParent(ns1.id)
            deleted shouldBe 2
            repo.findByParent(ns1.id).shouldBeEmpty()
            repo.findByParent(ns2.id) shouldHaveSize 1
            repo.findByParent(ns2.id).first().id shouldBe survivor.id
        }
    }
}
