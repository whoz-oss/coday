package io.whozoss.agentos.memory

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.project.ProjectService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID

/** The backfill gives every existing namespace and project its memory file, and a failure on one never stops the rest. */
class MemoryFileBackfillUnitSpec :
    StringSpec({
        fun namespace(removed: Boolean = false) =
            Namespace(metadata = EntityMetadata(id = UUID.randomUUID(), removed = removed), name = "ns-${UUID.randomUUID()}")

        fun project(namespaceId: UUID) = Project(namespaceId = namespaceId, name = "p-${UUID.randomUUID()}")

        "every active namespace and every project of it gets its memory file" {
            val first = namespace()
            val second = namespace()
            val inFirst = listOf(project(first.id), project(first.id))
            val inSecond = listOf(project(second.id))
            val namespaces = mockk<NamespaceService> { every { findAll() } returns listOf(first, second) }
            val projects =
                mockk<ProjectService> {
                    every { findByNamespace(first.id) } returns inFirst
                    every { findByNamespace(second.id) } returns inSecond
                }
            val provisioner = mockk<MemoryFileProvisioner> { every { ensureNamespaceMemory(any()) } returns true }
            every { provisioner.ensureProjectMemory(any(), any()) } returns true

            val created = MemoryFileBackfill(namespaces, projects, provisioner, MemoryConfigProperties()).run()

            created shouldBe 5
            verify(exactly = 1) { provisioner.ensureNamespaceMemory(first.id) }
            verify(exactly = 1) { provisioner.ensureNamespaceMemory(second.id) }
            inFirst.forEach { verify(exactly = 1) { provisioner.ensureProjectMemory(first.id, it.id) } }
            inSecond.forEach { verify(exactly = 1) { provisioner.ensureProjectMemory(second.id, it.id) } }
        }

        "only the files that were missing count as created" {
            val ns = namespace()
            val existing = project(ns.id)
            val missing = project(ns.id)
            val namespaces = mockk<NamespaceService> { every { findAll() } returns listOf(ns) }
            val projects = mockk<ProjectService> { every { findByNamespace(ns.id) } returns listOf(existing, missing) }
            val provisioner = mockk<MemoryFileProvisioner> { every { ensureNamespaceMemory(ns.id) } returns false }
            every { provisioner.ensureProjectMemory(ns.id, existing.id) } returns false
            every { provisioner.ensureProjectMemory(ns.id, missing.id) } returns true

            MemoryFileBackfill(namespaces, projects, provisioner, MemoryConfigProperties()).run() shouldBe 1
        }

        "a removed namespace is skipped" {
            val active = namespace()
            val removed = namespace(removed = true)
            val namespaces = mockk<NamespaceService> { every { findAll() } returns listOf(active, removed) }
            val projects = mockk<ProjectService> { every { findByNamespace(any()) } returns emptyList() }
            val provisioner = mockk<MemoryFileProvisioner> { every { ensureNamespaceMemory(any()) } returns true }

            MemoryFileBackfill(namespaces, projects, provisioner, MemoryConfigProperties()).run() shouldBe 1

            verify(exactly = 0) { provisioner.ensureNamespaceMemory(removed.id) }
            verify(exactly = 0) { projects.findByNamespace(removed.id) }
        }

        "a failure on one namespace is logged and the others are still done" {
            val broken = namespace()
            val fine = namespace()
            val namespaces = mockk<NamespaceService> { every { findAll() } returns listOf(broken, fine) }
            val projects = mockk<ProjectService> { every { findByNamespace(any()) } returns emptyList() }
            val provisioner = mockk<MemoryFileProvisioner>()
            every { provisioner.ensureNamespaceMemory(broken.id) } throws IllegalStateException("Neo4j unavailable")
            every { provisioner.ensureNamespaceMemory(fine.id) } returns true

            MemoryFileBackfill(namespaces, projects, provisioner, MemoryConfigProperties()).run() shouldBe 1

            verify(exactly = 1) { provisioner.ensureNamespaceMemory(fine.id) }
        }

        "with the feature off nothing is started" {
            val namespaces = mockk<NamespaceService>()
            val projects = mockk<ProjectService>()
            val provisioner = mockk<MemoryFileProvisioner>()

            MemoryFileBackfill(namespaces, projects, provisioner, MemoryConfigProperties(provisionFiles = false)).onReady()

            verify(exactly = 0) { namespaces.findAll() }
        }
    })
