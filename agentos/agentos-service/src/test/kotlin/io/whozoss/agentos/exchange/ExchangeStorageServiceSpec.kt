package io.whozoss.agentos.exchange

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.time.Instant
import java.util.UUID

/**
 * Unit tests for [ExchangeStorageService] exercising write/list/read against a temporary
 * mount root, plus the two security-relevant invariants:
 * - the namespace-shared manifest never sees case-private files (physical separation);
 * - path traversal is rejected (the resolved path must stay within the scope root).
 */
class ExchangeStorageServiceSpec :
    StringSpec({

        fun newService(): ExchangeStorageService {
            val mountRoot = Files.createTempDirectory("exchange-test")
            return ExchangeStorageService(ExchangeStorageConfigProperties(mountRoot = mountRoot.toString()), listOf(GitMetadataEntries()))
        }

        val createdAt = Instant.parse("2025-12-15T10:30:00Z")

        "writeNew creates the file and returns its entry" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)

            val entry = service.writeNew(root, "report.txt", "hello".toByteArray(), ExchangeScope.CASE)

            entry.path shouldBe "report.txt"
            entry.filename shouldBe "report.txt"
            entry.size shouldBe 5L
            entry.scope shouldBe ExchangeScope.CASE
            (entry.etag != null) shouldBe true
            Files.exists(root.resolve("report.txt")) shouldBe true
            service.readContent(root, "report.txt").content shouldBe "hello"
        }

        "writeNew on an existing path throws FileExistsException" {
            val service = newService()
            val root = service.namespaceRoot(UUID.randomUUID())
            service.writeNew(root, "dup.txt", "one".toByteArray(), ExchangeScope.NAMESPACE)

            shouldThrow<FileExistsException> {
                service.writeNew(root, "dup.txt", "two".toByteArray(), ExchangeScope.NAMESPACE)
            }
            // original content is preserved
            service.readContent(root, "dup.txt").content shouldBe "one"
        }

        "reads use the requested path even when a local migration marker exists" {
            val service = newService()
            val namespaceId = UUID.randomUUID()
            val root = service.caseRoot(namespaceId, UUID.randomUUID(), createdAt)
            service.writeNew(root, "repo/report.txt", "source".toByteArray(), ExchangeScope.CASE)
            Files.writeString(service.namespaceRoot(namespaceId).parent.resolve(".exchange-repo-migration.json"), "{}")

            shouldThrow<NoSuchFileException> { service.readContent(root, "report.txt") }
            shouldThrow<NoSuchFileException> { service.readBytes(root, "report.txt") }
            service.readContent(root, "repo/report.txt").content shouldBe "source"
            service.readBytes(root, "repo/report.txt").first.toString(Charsets.UTF_8) shouldBe "source"

            service.writeNew(root, "report.txt", "document".toByteArray(), ExchangeScope.CASE)
            service.readContent(root, "report.txt").content shouldBe "document"
            service.readContent(root, "repo/report.txt").content shouldBe "source"
        }

        "listManifest lists files under a case root with correct relative paths" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(root, "a.txt", "a".toByteArray(), ExchangeScope.CASE)
            service.writeNew(root, "nested/b.txt", "b".toByteArray(), ExchangeScope.CASE)

            val files = service.listManifest(root, ExchangeScope.CASE)

            files.map { it.path } shouldContainExactlyInAnyOrder listOf("a.txt", "nested/b.txt")
            files.forEach { it.scope shouldBe ExchangeScope.CASE }
        }

        "listManifest returns empty for a root that does not exist" {
            val service = newService()
            val root = service.namespaceRoot(UUID.randomUUID())

            service.listManifest(root, ExchangeScope.NAMESPACE).shouldHaveSize(0)
        }

        "namespace shared listing does not include case-scoped files" {
            val service = newService()
            val namespaceId = UUID.randomUUID()
            val caseId = UUID.randomUUID()
            val sharedRoot = service.namespaceRoot(namespaceId)
            val caseRoot = service.caseRoot(namespaceId, caseId, createdAt)

            service.writeNew(sharedRoot, "shared.txt", "shared".toByteArray(), ExchangeScope.NAMESPACE)
            service.writeNew(caseRoot, "private.txt", "private".toByteArray(), ExchangeScope.CASE)

            val sharedFiles = service.listManifest(sharedRoot, ExchangeScope.NAMESPACE)

            sharedFiles.map { it.filename } shouldContainExactlyInAnyOrder listOf("shared.txt")
            // the case-private file must NOT leak into the namespace manifest
            sharedFiles.none { it.filename == "private.txt" } shouldBe true
        }

        "path traversal is rejected" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(root, "ok.txt", "ok".toByteArray(), ExchangeScope.CASE)

            shouldThrow<InvalidExchangePathException> {
                service.readContent(root, "../escape.txt")
            }
            shouldThrow<InvalidExchangePathException> {
                service.writeNew(root, "../escape.txt", "x".toByteArray(), ExchangeScope.CASE)
            }
        }

        "a blank relative path is rejected (would otherwise resolve to the scope root)" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(root, "ok.txt", "ok".toByteArray(), ExchangeScope.CASE)

            shouldThrow<InvalidExchangePathException> { service.delete(root, "") }
            shouldThrow<InvalidExchangePathException> { service.readContent(root, "   ") }
        }

        "caseRoot is sharded by the case creation date (UTC YYYY/MM/DD)" {
            val service = newService()
            val caseId = UUID.randomUUID()

            val root = service.caseRoot(UUID.randomUUID(), caseId, Instant.parse("2025-12-09T23:30:00Z"))

            root.fileName.toString() shouldBe caseId.toString()
            root.parent.fileName.toString() shouldBe "09"
            root.parent.parent.fileName
                .toString() shouldBe "12"
            root.parent.parent.parent.fileName
                .toString() shouldBe "2025"
            root.parent.parent.parent.parent.fileName
                .toString() shouldBe "cases"
        }

        "isUploadAllowed accepts a whitelisted extension and rejects others (case-insensitive)" {
            val service = newService()

            service.isUploadAllowed("report.txt") shouldBe true
            service.isUploadAllowed("data/report.PDF") shouldBe true
            service.isUploadAllowed("malware.exe") shouldBe false
            service.isUploadAllowed("noextension") shouldBe false
        }

        "isUploadAllowed allows any extension when the allow-list is empty" {
            val service =
                ExchangeStorageService(
                    ExchangeStorageConfigProperties(
                        mountRoot = Files.createTempDirectory("exchange-test").toString(),
                        allowedUploadExtensions = emptySet(),
                    ),
                    listOf(GitMetadataEntries()),
                )

            service.isUploadAllowed("malware.exe") shouldBe true
        }

        "isUploadAllowed derives the extension from the leaf filename only" {
            val service = newService()
            // a dot in a parent segment must not be mistaken for the extension
            service.isUploadAllowed("v1.2/report") shouldBe false
            service.isUploadAllowed("v1.2/report.txt") shouldBe true
            // a backslash is also treated as a path separator
            service.isUploadAllowed("dir\\report.pdf") shouldBe true
        }

        "isUploadAllowed matches case-insensitively against an uppercase operator override" {
            val service =
                ExchangeStorageService(
                    ExchangeStorageConfigProperties(
                        mountRoot = Files.createTempDirectory("exchange-test").toString(),
                        allowedUploadExtensions = setOf("PDF", "DOCX"),
                    ),
                    listOf(GitMetadataEntries()),
                )

            service.isUploadAllowed("report.pdf") shouldBe true
            service.isUploadAllowed("notes.DOCX") shouldBe true
            service.isUploadAllowed("evil.exe") shouldBe false
        }

        "a path with a NUL byte is rejected as an invalid path (not surfaced as a server error)" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(root, "ok.txt", "ok".toByteArray(), ExchangeScope.CASE)

            shouldThrow<InvalidExchangePathException> {
                service.readContent(root, "foo\u0000.txt")
            }
        }

        "reads reject a file larger than the configured read limit" {
            val service =
                ExchangeStorageService(
                    ExchangeStorageConfigProperties(
                        mountRoot = Files.createTempDirectory("exchange-test").toString(),
                        readMaxSizeBytes = 4,
                    ),
                    listOf(GitMetadataEntries()),
                )
            val root = service.namespaceRoot(UUID.randomUUID())
            service.writeNew(root, "big.txt", "hello".toByteArray(), ExchangeScope.NAMESPACE)

            shouldThrow<ExchangeFileTooLargeException> { service.readContent(root, "big.txt") }
            shouldThrow<ExchangeFileTooLargeException> { service.readBytes(root, "big.txt") }
        }

        "voice message recordings are stored under voice-messages/ whatever the audio extension, and read back intact" {
            // Server-generated path: writeNew applies no extension allow-list (that gate is the controller's, for
            // human uploads only), so the audio extensions are accepted as they are. The Content-Type of a
            // download comes from the extension and is not asserted: the client types its Blob from the
            // MessageContent.Audio mimeType instead.
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            val recording = ByteArray(1024) { it.toByte() }
            listOf("webm", "ogg", "m4a", "mp3", "wav").forEach { extension ->
                val path = "voice-messages/voice-20260101-120000-abcd1234.$extension"

                service.writeNew(root, path, recording, ExchangeScope.CASE).path shouldBe path

                service.readBytes(root, path).first.contentEquals(recording) shouldBe true
            }
            service.listManifest(root, ExchangeScope.CASE).size shouldBe 5
        }

        // -------------------------------------------------------------------------
        // writeContent — editing an existing file
        // -------------------------------------------------------------------------

        "writeContent overwrites an existing file and returns the new content metadata" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(root, "notes/doc.md", "old".toByteArray(), ExchangeScope.CASE)

            val written = service.writeContent(root, "notes/doc.md", "new content é", null)

            written.content shouldBe "new content é"
            written.size shouldBe "new content é".toByteArray().size.toLong()
            service.readContent(root, "notes/doc.md") shouldBe written
            // no temp staging file is left next to the target
            Files.newDirectoryStream(root.resolve("notes")).use { stream ->
                stream.map { it.fileName.toString() }
            } shouldContainExactlyInAnyOrder listOf("doc.md")
        }

        "writeContent accepts the etag that was read" {
            val service = newService()
            val root = service.namespaceRoot(UUID.randomUUID())
            service.writeNew(root, "a.txt", "one".toByteArray(), ExchangeScope.NAMESPACE)
            val etag = service.readContent(root, "a.txt").etag

            service.writeContent(root, "a.txt", "two", etag).content shouldBe "two"
        }

        "writeContent refuses a stale etag and keeps the file untouched" {
            val service = newService()
            val root = service.namespaceRoot(UUID.randomUUID())
            service.writeNew(root, "a.txt", "one".toByteArray(), ExchangeScope.NAMESPACE)

            shouldThrow<ExchangeEditConflictException> {
                service.writeContent(root, "a.txt", "two", "not-the-etag")
            }
            service.readContent(root, "a.txt").content shouldBe "one"
        }

        "writeContent on a missing file throws NoSuchFileException and creates nothing" {
            val service = newService()
            val root = service.namespaceRoot(UUID.randomUUID())
            service.writeNew(root, "a.txt", "one".toByteArray(), ExchangeScope.NAMESPACE)

            shouldThrow<NoSuchFileException> { service.writeContent(root, "missing.txt", "x", null) }
            Files.exists(root.resolve("missing.txt")) shouldBe false
        }

        "writeContent on a directory throws NoSuchFileException" {
            val service = newService()
            val root = service.namespaceRoot(UUID.randomUUID())
            service.writeNew(root, "dir/a.txt", "one".toByteArray(), ExchangeScope.NAMESPACE)

            shouldThrow<NoSuchFileException> { service.writeContent(root, "dir", "x", null) }
        }

        "writeContent rejects path traversal" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(root, "ok.txt", "ok".toByteArray(), ExchangeScope.CASE)

            shouldThrow<InvalidExchangePathException> { service.writeContent(root, "../escape.txt", "x", null) }
            shouldThrow<InvalidExchangePathException> { service.writeContent(root, "  ", "x", null) }
        }

        "writeContent refuses content above the read limit and keeps the file untouched" {
            val service =
                ExchangeStorageService(
                    ExchangeStorageConfigProperties(
                        mountRoot = Files.createTempDirectory("exchange-test").toString(),
                        readMaxSizeBytes = 4,
                    ),
                    listOf(GitMetadataEntries()),
                )
            val root = service.namespaceRoot(UUID.randomUUID())
            service.writeNew(root, "small.txt", "abc".toByteArray(), ExchangeScope.NAMESPACE)

            shouldThrow<ExchangeFileTooLargeException> { service.writeContent(root, "small.txt", "hello", null) }
            service.readContent(root, "small.txt").content shouldBe "abc"
        }

        // -------------------------------------------------------------------------
        // listFilesForCopy / copyFile — copying files to another exchange
        // -------------------------------------------------------------------------

        "listFilesForCopy returns the nested files with their relative paths and sizes, in path order" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(root, "b.txt", "bb".toByteArray(), ExchangeScope.CASE)
            service.writeNew(root, "docs/a.md", "aaa".toByteArray(), ExchangeScope.CASE)

            val files = service.listFilesForCopy(root, setOf("repo"))

            files.map { it.path } shouldBe listOf("b.txt", "docs/a.md")
            files.map { it.size } shouldBe listOf(2L, 3L)
        }

        "listFilesForCopy skips the excluded top-level folder without walking it, whatever its case, but keeps a nested one" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(root, "repo/src/main.kt", "x".toByteArray(), ExchangeScope.CASE)
            service.writeNew(root, "Repo/other.kt", "x".toByteArray(), ExchangeScope.CASE)
            service.writeNew(root, "docs/repo/x.md", "x".toByteArray(), ExchangeScope.CASE)
            service.writeNew(root, "keep.txt", "x".toByteArray(), ExchangeScope.CASE)

            service.listFilesForCopy(root, setOf("repo")).map { it.path } shouldBe listOf("docs/repo/x.md", "keep.txt")
        }

        "listFilesForCopy skips a top-level file with an excluded name, and .git at any depth" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            Files.createDirectories(root.resolve("docs/.git"))
            Files.writeString(root.resolve("repo"), "a file named repo")
            Files.writeString(root.resolve("docs/.git/config"), "secret")
            Files.writeString(root.resolve("docs/.git2"), "not reserved")
            Files.writeString(root.resolve("ok.txt"), "ok")

            service.listFilesForCopy(root, setOf("repo")).map { it.path } shouldBe listOf("docs/.git2", "ok.txt")
        }

        "listFilesForCopy skips links, file and folder, without following them" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            val outside = Files.createTempDirectory("outside")
            Files.writeString(outside.resolve("secret.txt"), "secret")
            Files.createDirectories(root)
            Files.writeString(root.resolve("real.txt"), "real")
            Files.createSymbolicLink(root.resolve("file-link"), outside.resolve("secret.txt"))
            Files.createSymbolicLink(root.resolve("dir-link"), outside)

            service.listFilesForCopy(root, setOf("repo")).map { it.path } shouldBe listOf("real.txt")
        }

        "listFilesForCopy of a root that does not exist is empty" {
            val service = newService()

            service.listFilesForCopy(service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt), setOf("repo")) shouldBe
                emptyList()
        }

        "copyFile copies the bytes, creating the folders, and leaves the source in place" {
            val service = newService()
            val source = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            val target = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            val bytes = ByteArray(2048) { it.toByte() }
            service.writeNew(source, "docs/deep/data.bin", bytes, ExchangeScope.CASE)

            val entry = service.copyFile(source, "docs/deep/data.bin", target, "docs/deep/data.bin")

            entry.path shouldBe "docs/deep/data.bin"
            entry.size shouldBe 2048L
            Files.readAllBytes(target.resolve("docs/deep/data.bin")).contentEquals(bytes) shouldBe true
            Files.readAllBytes(source.resolve("docs/deep/data.bin")).contentEquals(bytes) shouldBe true
        }

        "copyFile stores the file under another name when asked" {
            val service = newService()
            val source = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            val target = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(source, "transcript.md", "old".toByteArray(), ExchangeScope.CASE)

            service.copyFile(source, "transcript.md", target, "previous-transcript.md").path shouldBe "previous-transcript.md"

            service.readContent(target, "previous-transcript.md").content shouldBe "old"
        }

        "copyFile never replaces an existing target" {
            val service = newService()
            val source = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            val target = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(source, "a.txt", "new".toByteArray(), ExchangeScope.CASE)
            service.writeNew(target, "a.txt", "kept".toByteArray(), ExchangeScope.CASE)

            shouldThrow<FileExistsException> { service.copyFile(source, "a.txt", target, "a.txt") }

            service.readContent(target, "a.txt").content shouldBe "kept"
        }

        "copyFile refuses a link as a source, and a missing file or a folder" {
            val service = newService()
            val source = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            val target = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            val outside = Files.createTempDirectory("outside")
            Files.writeString(outside.resolve("secret.txt"), "secret")
            service.writeNew(source, "real.txt", "real".toByteArray(), ExchangeScope.CASE)
            Files.createSymbolicLink(source.resolve("link.txt"), outside.resolve("secret.txt"))
            Files.createSymbolicLink(source.resolve("inner-link.txt"), source.resolve("real.txt"))
            Files.createDirectories(source.resolve("folder"))

            // A link out of the root is a traversal; a link inside it is not a regular file. Neither is copied.
            shouldThrow<InvalidExchangePathException> { service.copyFile(source, "link.txt", target, "link.txt") }
            shouldThrow<NoSuchFileException> { service.copyFile(source, "inner-link.txt", target, "inner-link.txt") }
            shouldThrow<NoSuchFileException> { service.copyFile(source, "missing.txt", target, "missing.txt") }
            shouldThrow<NoSuchFileException> { service.copyFile(source, "folder", target, "folder") }
            Files.exists(target.resolve("link.txt")) shouldBe false
            Files.exists(target.resolve("inner-link.txt")) shouldBe false
        }

        "copyFile refuses a path that escapes its root, on either side, and a reserved entry" {
            val service = newService()
            val source = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            val target = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(source, "ok.txt", "ok".toByteArray(), ExchangeScope.CASE)

            shouldThrow<InvalidExchangePathException> { service.copyFile(source, "../escape.txt", target, "x.txt") }
            shouldThrow<InvalidExchangePathException> { service.copyFile(source, "ok.txt", target, "../escape.txt") }
            shouldThrow<InvalidExchangePathException> { service.copyFile(source, ".git/config", target, "x.txt") }
        }

        "writeNew stores the file directly with no leftover staging artifact" {
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(root, "report.txt", "hello".toByteArray(), ExchangeScope.CASE)

            // the file itself and nothing else: no .tmp / .staging staging artifact remains
            Files.newDirectoryStream(root).use { stream ->
                stream.map { it.fileName.toString() }
            } shouldContainExactlyInAnyOrder listOf("report.txt")
        }

        "an uploaded file whose path contains a .staging segment is listed (no hidden file)" {
            // Regression guard: uploads write straight to the target (no staging directory), so a file
            // stored under a `.staging` path segment is an ordinary file and must appear in the manifest.
            val service = newService()
            val root = service.caseRoot(UUID.randomUUID(), UUID.randomUUID(), createdAt)
            service.writeNew(root, ".staging/report.txt", "x".toByteArray(), ExchangeScope.CASE)

            service.listManifest(root, ExchangeScope.CASE).map { it.path } shouldContainExactlyInAnyOrder
                listOf(".staging/report.txt")
        }

        // ---------------------------------------------------------------------
        // The directory of a project: counted before a delete, removed with it
        // ---------------------------------------------------------------------

        "the directory of a project holds its root, and the namespace root is elsewhere" {
            val service = newService()
            val namespaceId = UUID.randomUUID()
            val projectId = UUID.randomUUID()

            service.projectRoot(namespaceId, projectId) shouldBe service.projectDirectory(namespaceId, projectId).resolve("shared")
            service.projectRoot(namespaceId, projectId).startsWith(service.namespaceRoot(namespaceId)) shouldBe false
        }

        "the file summary of a project counts its files and folders at any depth, and nothing for a project with no file" {
            val service = newService()
            val namespaceId = UUID.randomUUID()
            val projectId = UUID.randomUUID()
            service.projectFileSummary(namespaceId, projectId).also {
                it.files shouldBe 0
                it.directories shouldBe 0
            }
            val root = service.projectRoot(namespaceId, projectId)
            service.writeNew(root, "MEMORY.md", ByteArray(0), ExchangeScope.PROJECT)
            service.writeNew(root, "docs/a.md", "a".toByteArray(), ExchangeScope.PROJECT)
            service.writeNew(root, "docs/deep/b.md", "b".toByteArray(), ExchangeScope.PROJECT)

            service.projectFileSummary(namespaceId, projectId).also {
                it.files shouldBe 3
                it.directories shouldBe 2
            }
        }

        "deleting a project directory removes its files, and only its own" {
            val service = newService()
            val namespaceId = UUID.randomUUID()
            val gone = UUID.randomUUID()
            val kept = UUID.randomUUID()
            service.writeNew(service.projectRoot(namespaceId, gone), "docs/a.md", "a".toByteArray(), ExchangeScope.PROJECT)
            service.writeNew(service.projectRoot(namespaceId, kept), "b.md", "b".toByteArray(), ExchangeScope.PROJECT)
            service.writeNew(service.namespaceRoot(namespaceId), "shared.md", "s".toByteArray(), ExchangeScope.NAMESPACE)

            val removed = service.deleteProjectDirectory(namespaceId, gone)

            (removed > 0) shouldBe true
            Files.exists(service.projectDirectory(namespaceId, gone)) shouldBe false
            service.readContent(service.projectRoot(namespaceId, kept), "b.md").content shouldBe "b"
            service.readContent(service.namespaceRoot(namespaceId), "shared.md").content shouldBe "s"
        }

        "deleting a project directory removes a reserved entry too, because the whole project goes" {
            val service = newService()
            val namespaceId = UUID.randomUUID()
            val projectId = UUID.randomUUID()
            val root = service.projectRoot(namespaceId, projectId)
            Files.createDirectories(root.resolve("repo/.git"))
            Files.writeString(root.resolve("repo/.git/HEAD"), "ref")

            service.deleteProjectDirectory(namespaceId, projectId)

            Files.exists(service.projectDirectory(namespaceId, projectId)) shouldBe false
        }

        "deleting the directory of a project that has none removes nothing, and can be repeated" {
            val service = newService()
            val namespaceId = UUID.randomUUID()
            val projectId = UUID.randomUUID()

            service.deleteProjectDirectory(namespaceId, projectId) shouldBe 0
            service.deleteProjectDirectory(namespaceId, projectId) shouldBe 0
        }

        "deleting a project directory removes a link as a link and never follows it" {
            val service = newService()
            val namespaceId = UUID.randomUUID()
            val projectId = UUID.randomUUID()
            val outside = Files.createTempDirectory("outside")
            Files.writeString(outside.resolve("precious.txt"), "keep")
            val root = service.projectRoot(namespaceId, projectId)
            Files.createDirectories(root)
            Files.createSymbolicLink(root.resolve("link"), outside)

            service.deleteProjectDirectory(namespaceId, projectId)

            Files.exists(service.projectDirectory(namespaceId, projectId)) shouldBe false
            Files.readString(outside.resolve("precious.txt")) shouldBe "keep"
        }

        "deleting a case directory removes its files, a reserved entry included, and only its own" {
            val service = newService()
            val namespaceId = UUID.randomUUID()
            val gone = UUID.randomUUID()
            val kept = UUID.randomUUID()
            val goneRoot = service.caseRoot(namespaceId, gone, createdAt)
            service.writeNew(goneRoot, "docs/a.md", "a".toByteArray(), ExchangeScope.CASE)
            Files.createDirectories(goneRoot.resolve("repo/.git"))
            Files.writeString(goneRoot.resolve("repo/.git/HEAD"), "ref")
            // Another case created the same day, so in the same date folder.
            service.writeNew(service.caseRoot(namespaceId, kept, createdAt), "b.md", "b".toByteArray(), ExchangeScope.CASE)
            service.writeNew(service.namespaceRoot(namespaceId), "shared.md", "s".toByteArray(), ExchangeScope.NAMESPACE)

            val removed = service.deleteCaseDirectory(namespaceId, gone, createdAt)

            (removed > 0) shouldBe true
            Files.exists(goneRoot) shouldBe false
            service.readContent(service.caseRoot(namespaceId, kept, createdAt), "b.md").content shouldBe "b"
            service.readContent(service.namespaceRoot(namespaceId), "shared.md").content shouldBe "s"
        }

        "deleting the directory of a case that has none removes nothing, and can be repeated" {
            val service = newService()
            val namespaceId = UUID.randomUUID()
            val caseId = UUID.randomUUID()

            service.deleteCaseDirectory(namespaceId, caseId, createdAt) shouldBe 0
            service.deleteCaseDirectory(namespaceId, caseId, createdAt) shouldBe 0
        }

        "deleting a case directory removes a link as a link and never follows it" {
            val service = newService()
            val namespaceId = UUID.randomUUID()
            val caseId = UUID.randomUUID()
            val outside = Files.createTempDirectory("outside")
            Files.writeString(outside.resolve("precious.txt"), "keep")
            val root = service.caseRoot(namespaceId, caseId, createdAt)
            Files.createDirectories(root)
            Files.createSymbolicLink(root.resolve("link"), outside)

            service.deleteCaseDirectory(namespaceId, caseId, createdAt)

            Files.exists(root) shouldBe false
            Files.readString(outside.resolve("precious.txt")) shouldBe "keep"
        }
    })
