package io.whozoss.agentos.memory

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.exchange.FileExistsException
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

/**
 * The empty `MEMORY.md` of a namespace and of a project: created once, never over an existing file, and never a reason
 * for a creation to fail.
 */
class MemoryFileProvisionerUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val projectId = UUID.randomUUID()

        fun storage() =
            ExchangeStorageService(
                ExchangeStorageConfigProperties(mountRoot = Files.createTempDirectory("memory-provisioner").toString()),
                listOf(GitMetadataEntries()),
            )

        "a namespace gets an empty MEMORY.md at the root of its files" {
            val storage = storage()

            MemoryFileProvisioner(storage, MemoryConfigProperties()).ensureNamespaceMemory(namespaceId) shouldBe true

            storage.readContent(storage.namespaceRoot(namespaceId), "MEMORY.md").content shouldBe ""
        }

        "a project gets an empty MEMORY.md at the root of its files, and not in the namespace files" {
            val storage = storage()

            MemoryFileProvisioner(storage, MemoryConfigProperties()).ensureProjectMemory(namespaceId, projectId) shouldBe true

            storage.readContent(storage.projectRoot(namespaceId, projectId), "MEMORY.md").content shouldBe ""
            Files.exists(storage.namespaceRoot(namespaceId).resolve("MEMORY.md")) shouldBe false
        }

        "an existing memory is left untouched, and nothing is reported as created" {
            val storage = storage()
            storage.writeNew(storage.namespaceRoot(namespaceId), "MEMORY.md", "keep me".toByteArray(), ExchangeScope.NAMESPACE)
            storage.writeNew(storage.projectRoot(namespaceId, projectId), "MEMORY.md", "me too".toByteArray(), ExchangeScope.PROJECT)
            val provisioner = MemoryFileProvisioner(storage, MemoryConfigProperties())

            provisioner.ensureNamespaceMemory(namespaceId) shouldBe false
            provisioner.ensureProjectMemory(namespaceId, projectId) shouldBe false

            storage.readContent(storage.namespaceRoot(namespaceId), "MEMORY.md").content shouldBe "keep me"
            storage.readContent(storage.projectRoot(namespaceId, projectId), "MEMORY.md").content shouldBe "me too"
        }

        "asking twice creates it once" {
            val storage = storage()
            val provisioner = MemoryFileProvisioner(storage, MemoryConfigProperties())

            provisioner.ensureProjectMemory(namespaceId, projectId) shouldBe true
            provisioner.ensureProjectMemory(namespaceId, projectId) shouldBe false
        }

        "a storage failure is swallowed: the caller is never failed by a memory file" {
            val storage = mockk<ExchangeStorageService>()
            every { storage.namespaceRoot(any()) } returns Files.createTempDirectory("unused")
            every { storage.projectRoot(any(), any()) } returns Files.createTempDirectory("unused")
            every { storage.writeNew(any(), any(), any(), any()) } throws IOException("disk full")
            val provisioner = MemoryFileProvisioner(storage, MemoryConfigProperties())

            provisioner.ensureNamespaceMemory(namespaceId) shouldBe false
            provisioner.ensureProjectMemory(namespaceId, projectId) shouldBe false
        }

        "a file that appeared meanwhile is not an error" {
            val storage = mockk<ExchangeStorageService>()
            every { storage.namespaceRoot(any()) } returns Files.createTempDirectory("unused")
            every { storage.writeNew(any(), any(), any(), any()) } throws FileExistsException("File already exists: MEMORY.md")

            MemoryFileProvisioner(storage, MemoryConfigProperties()).ensureNamespaceMemory(namespaceId) shouldBe false
        }

        "with the feature off nothing is written" {
            val storage = mockk<ExchangeStorageService>()
            val provisioner = MemoryFileProvisioner(storage, MemoryConfigProperties(provisionFiles = false))

            provisioner.ensureNamespaceMemory(namespaceId) shouldBe false
            provisioner.ensureProjectMemory(namespaceId, projectId) shouldBe false

            verify(exactly = 0) { storage.writeNew(any(), any(), any(), any()) }
        }
    })
