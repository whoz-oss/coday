package io.whozoss.agentos.memory

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.exchange.ExchangeCapabilityService
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import java.nio.file.Files
import java.util.UUID

/**
 * What goes in the context of a run: the namespace memory for every case, the project memory for a case of a project,
 * each only for a user who can read its files, and nothing at all when a memory is empty or cannot be read.
 */
class AgentMemoryContextUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val projectId = UUID.randomUUID()
        val userId = UUID.randomUUID()

        class Fixture(
            maxChars: Int = 20_000,
        ) {
            val storage =
                ExchangeStorageService(
                    ExchangeStorageConfigProperties(mountRoot = Files.createTempDirectory("memory-test").toString()),
                    listOf(GitMetadataEntries()),
                )
            var readsNamespace = true
            var readsProject = true
            val capabilities =
                mockk<ExchangeCapabilityService> {
                    every { canRead(userId.toString(), EntityType.NAMESPACE, namespaceId.toString()) } answers { readsNamespace }
                }
            val policy = mockk<ProjectAccessPolicy> { every { canRead(userId, projectId) } answers { readsProject } }
            val memory = AgentMemoryContext(storage, capabilities, policy, MemoryConfigProperties(maxChars = maxChars))

            fun writeNamespace(content: String) {
                storage.writeNew(storage.namespaceRoot(namespaceId), "MEMORY.md", content.toByteArray(), ExchangeScope.NAMESPACE)
            }

            fun writeProject(content: String) {
                storage.writeNew(storage.projectRoot(namespaceId, projectId), "MEMORY.md", content.toByteArray(), ExchangeScope.PROJECT)
            }

            fun context(
                project: UUID? = null,
                user: UUID? = userId,
            ) = AgentExecutionContext(namespaceId = namespaceId, userId = user, projectId = project)
        }

        // ---------------------------------------------------------------------
        // what is given
        // ---------------------------------------------------------------------

        "a namespace-level case gets the namespace memory, framed as notes" {
            val f = Fixture()
            f.writeNamespace("The release is on Friday.")

            val sections = f.memory.sectionsFor(f.context())

            sections.shouldNotBeNull()
            sections shouldStartWith "## Namespace memory"
            sections shouldContain "Notes kept in `MEMORY.md` at the root of the namespace files"
            sections shouldContain "Take them into account."
            sections shouldContain "The release is on Friday."
            sections shouldNotContain "## Project memory"
        }

        "a project case gets the namespace memory first, then the project memory" {
            val f = Fixture()
            f.writeNamespace("namespace notes")
            f.writeProject("project notes")

            val sections = f.memory.sectionsFor(f.context(project = projectId))

            sections.shouldNotBeNull()
            sections shouldContain "namespace notes"
            sections shouldContain "project notes"
            (sections.indexOf("## Namespace memory") < sections.indexOf("## Project memory")) shouldBe true
            sections shouldContain "the project files, shared by the members of this project"
        }

        "a project case whose namespace memory is empty gets the project memory only" {
            val f = Fixture()
            f.writeNamespace("")
            f.writeProject("project notes")

            val sections = f.memory.sectionsFor(f.context(project = projectId))

            sections.shouldNotBeNull()
            sections shouldNotContain "## Namespace memory"
            sections shouldContain "## Project memory"
        }

        "a namespace-level case never gets a project memory, even when its namespace has projects" {
            val f = Fixture()
            f.writeProject("project notes")

            f.memory.sectionsFor(f.context()).shouldBeNull()
        }

        "the memory is read at every run: an edit is seen by the next one" {
            val f = Fixture()
            f.writeNamespace("first")
            f.memory.sectionsFor(f.context())!! shouldContain "first"

            f.storage.writeContent(f.storage.namespaceRoot(namespaceId), "MEMORY.md", "second", null)

            val sections = f.memory.sectionsFor(f.context())!!
            sections shouldContain "second"
            sections shouldNotContain "first"
        }

        // ---------------------------------------------------------------------
        // nothing to give
        // ---------------------------------------------------------------------

        "a missing, empty or blank memory adds nothing" {
            val missing = Fixture()
            missing.memory.sectionsFor(missing.context(project = projectId)).shouldBeNull()

            val empty = Fixture().also { it.writeNamespace(""); it.writeProject("") }
            empty.memory.sectionsFor(empty.context(project = projectId)).shouldBeNull()

            val blank = Fixture().also { it.writeNamespace(" \n\t \n"); it.writeProject("\n\n") }
            blank.memory.sectionsFor(blank.context(project = projectId)).shouldBeNull()
        }

        "a run with no identified user gets no memory, and nothing is read" {
            val f = Fixture()
            f.writeNamespace("notes")
            f.writeProject("notes")

            f.memory.sectionsFor(f.context(project = projectId, user = null)).shouldBeNull()
            verify(exactly = 0) { f.capabilities.canRead(any(), any(), any()) }
        }

        // ---------------------------------------------------------------------
        // who may read what
        // ---------------------------------------------------------------------

        "a user who cannot read the namespace gets no namespace memory, but still the project memory they read" {
            val f = Fixture()
            f.writeNamespace("namespace notes")
            f.writeProject("project notes")
            f.readsNamespace = false

            val sections = f.memory.sectionsFor(f.context(project = projectId))

            sections.shouldNotBeNull()
            sections shouldNotContain "namespace notes"
            sections shouldNotContain "## Namespace memory"
            sections shouldContain "project notes"
        }

        "a user who cannot read the project gets no project memory, but still the namespace one" {
            val f = Fixture()
            f.writeNamespace("namespace notes")
            f.writeProject("project notes")
            f.readsProject = false

            val sections = f.memory.sectionsFor(f.context(project = projectId))

            sections.shouldNotBeNull()
            sections shouldContain "namespace notes"
            sections shouldNotContain "project notes"
        }

        "a user who reads neither gets nothing" {
            val f = Fixture()
            f.writeNamespace("namespace notes")
            f.writeProject("project notes")
            f.readsNamespace = false
            f.readsProject = false

            f.memory.sectionsFor(f.context(project = projectId)).shouldBeNull()
        }

        // ---------------------------------------------------------------------
        // size and unreadable files
        // ---------------------------------------------------------------------

        "a memory longer than the limit is cut and tells the agent where to read the rest" {
            val f = Fixture(maxChars = 10)
            f.writeNamespace("0123456789ABCDEF")

            val sections = f.memory.sectionsFor(f.context())

            sections.shouldNotBeNull()
            sections shouldContain "0123456789"
            sections shouldNotContain "ABCDEF"
            sections shouldContain "(This memory is longer than what is shown: read `MEMORY.md` in the namespace files for the rest.)"
        }

        "a project memory over the limit points to the project files" {
            val f = Fixture(maxChars = 5)
            f.writeProject("0123456789")

            f.memory.sectionsFor(f.context(project = projectId))!! shouldContain "read `MEMORY.md` in the project files for the rest"
        }

        "a memory exactly at the limit is shown whole, with no notice" {
            val f = Fixture(maxChars = 10)
            f.writeNamespace("0123456789")

            val sections = f.memory.sectionsFor(f.context())!!

            sections shouldContain "0123456789"
            sections shouldNotContain "is longer than what is shown"
        }

        "a memory that is not valid UTF-8 is skipped without failing the run, and the other memory is kept" {
            val f = Fixture()
            f.storage.writeNew(f.storage.namespaceRoot(namespaceId), "MEMORY.md", byteArrayOf(0x80.toByte(), 0xFF.toByte()), ExchangeScope.NAMESPACE)
            f.writeProject("project notes")

            val sections = f.memory.sectionsFor(f.context(project = projectId))

            sections.shouldNotBeNull()
            sections shouldNotContain "## Namespace memory"
            sections shouldContain "project notes"
        }
    })
