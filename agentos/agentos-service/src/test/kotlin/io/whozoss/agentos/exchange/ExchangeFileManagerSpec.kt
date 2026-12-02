package io.whozoss.agentos.exchange

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path

/**
 * The file-manager operations of [ExchangeStorageService]: upload into a folder, create folder, move / rename,
 * folder summary and recursive delete. They share one set of invariants: nothing leaves the scope root, `.git`
 * is never touched, nothing is overwritten, and a refused operation changes nothing.
 */
class ExchangeFileManagerSpec :
    StringSpec({

        fun newService(): ExchangeStorageService =
            ExchangeStorageService(
                ExchangeStorageConfigProperties(mountRoot = Files.createTempDirectory("exchange-manager-mount").toString()),
                listOf(GitMetadataEntries()),
            )

        /** A fresh scope root and its service. */
        fun fixture(): Pair<ExchangeStorageService, Path> {
            val service = newService()
            val root = Files.createTempDirectory("exchange-manager-root")
            return service to root
        }

        fun ExchangeStorageService.put(
            root: Path,
            path: String,
            text: String = "x",
        ) = writeNew(root, path, text.toByteArray(), ExchangeScope.CASE)

        /** A symlink, or null on a filesystem that cannot make one (then the test has nothing to assert). */
        fun link(
            at: Path,
            target: Path,
        ): Boolean = runCatching { Files.createSymbolicLink(at, target) }.isSuccess

        // -------------------------------------------------------------------------
        // Upload into a folder
        // -------------------------------------------------------------------------

        "writeNewIn writes into an existing sub-folder" {
            val (service, root) = fixture()
            service.put(root, "sub/keep.txt")

            val entry = service.writeNewIn(root, "sub", "a.txt", "hello".toByteArray(), ExchangeScope.CASE)

            entry.path shouldBe "sub/a.txt"
            Files.readString(root.resolve("sub/a.txt")) shouldBe "hello"
        }

        "writeNewIn with a blank folder writes at the root, creating the root" {
            val service = newService()
            val root = service.caseRoot(java.util.UUID.randomUUID(), java.util.UUID.randomUUID(), java.time.Instant.now())

            service.writeNewIn(root, "", "a.txt", "hello".toByteArray(), ExchangeScope.CASE).path shouldBe "a.txt"
            service.writeNewIn(root, " / ", "b.txt", "hello".toByteArray(), ExchangeScope.CASE).path shouldBe "b.txt"
        }

        "writeNewIn does not create a missing folder, and a file is not a folder" {
            val (service, root) = fixture()
            service.put(root, "file.txt")

            shouldThrow<NoSuchFileException> { service.writeNewIn(root, "missing", "a.txt", "x".toByteArray(), ExchangeScope.CASE) }
            shouldThrow<NotDirectoryException> { service.writeNewIn(root, "file.txt", "a.txt", "x".toByteArray(), ExchangeScope.CASE) }
            Files.exists(root.resolve("missing")) shouldBe false
        }

        "writeNewIn is create-only" {
            val (service, root) = fixture()
            service.put(root, "sub/a.txt", "one")

            shouldThrow<FileExistsException> { service.writeNewIn(root, "sub", "a.txt", "two".toByteArray(), ExchangeScope.CASE) }
            Files.readString(root.resolve("sub/a.txt")) shouldBe "one"
        }

        "writeNewIn refuses a file name that is not a plain name and writes nothing" {
            val (service, root) = fixture()
            service.put(root, "sub/keep.txt")

            listOf("a/b.txt", "a\\b.txt", "..", ".", "", "  ", ".git", ".GIT", "a\u0000b", "x".repeat(256)).forEach { name ->
                shouldThrow<InvalidExchangePathException> {
                    service.writeNewIn(root, "sub", name, "x".toByteArray(), ExchangeScope.CASE)
                }
            }
            Files.list(root.resolve("sub")).use { it.count() } shouldBe 1L
            Files.list(root).use { it.count() } shouldBe 1L
        }

        "writeNewIn refuses a folder that escapes the scope or is reserved" {
            val (service, root) = fixture()
            Files.createDirectories(root.resolve(".git"))
            val outside = Files.createTempDirectory("exchange-manager-outside")
            val linked = link(root.resolve("out"), outside)

            shouldThrow<InvalidExchangePathException> { service.writeNewIn(root, "../x", "a.txt", "x".toByteArray(), ExchangeScope.CASE) }
            shouldThrow<InvalidExchangePathException> { service.writeNewIn(root, ".git", "a.txt", "x".toByteArray(), ExchangeScope.CASE) }
            if (linked) {
                shouldThrow<InvalidExchangePathException> { service.writeNewIn(root, "out", "a.txt", "x".toByteArray(), ExchangeScope.CASE) }
                Files.exists(outside.resolve("a.txt")) shouldBe false
            }
        }

        // -------------------------------------------------------------------------
        // Create folder
        // -------------------------------------------------------------------------

        "createDirectory creates a folder and returns its entry" {
            val (service, root) = fixture()
            service.put(root, "docs/a.txt")

            val entry = service.createDirectory(root, "docs/new")

            entry.path shouldBe "docs/new"
            entry.name shouldBe "new"
            entry.directory shouldBe true
            Files.isDirectory(root.resolve("docs/new")) shouldBe true
        }

        "createDirectory at the root creates the root when nothing was written yet" {
            val service = newService()
            val root = Files.createTempDirectory("exchange-manager-root").resolve("not-yet")

            service.createDirectory(root, "first").path shouldBe "first"
        }

        "createDirectory refuses an existing name and a missing parent without creating anything" {
            val (service, root) = fixture()
            service.put(root, "docs/a.txt")

            shouldThrow<FileAlreadyExistsException> { service.createDirectory(root, "docs") }
            shouldThrow<FileAlreadyExistsException> { service.createDirectory(root, "docs/a.txt") }
            shouldThrow<NoSuchFileException> { service.createDirectory(root, "missing/child") }
            Files.exists(root.resolve("missing")) shouldBe false
        }

        "createDirectory refuses traversal, bad names and reserved names" {
            val (service, root) = fixture()
            service.put(root, "sub/a.txt")

            listOf("../x", "sub/..", "sub/.", ".git", "sub/.GIT", "", "  ", "sub/" + "x".repeat(256)).forEach { path ->
                shouldThrow<InvalidExchangePathException> { service.createDirectory(root, path) }
            }
            Files.list(root).use { it.count() } shouldBe 1L
        }

        // -------------------------------------------------------------------------
        // Move / rename
        // -------------------------------------------------------------------------

        "move renames a file" {
            val (service, root) = fixture()
            service.put(root, "docs/a.md", "content")

            val entry = service.move(root, "docs/a.md", "docs/b.md")

            entry.path shouldBe "docs/b.md"
            entry.directory shouldBe false
            Files.exists(root.resolve("docs/a.md")) shouldBe false
            Files.readString(root.resolve("docs/b.md")) shouldBe "content"
        }

        "move renames a folder with its content" {
            val (service, root) = fixture()
            service.put(root, "docs/deep/a.md", "content")

            val entry = service.move(root, "docs", "papers")

            entry.path shouldBe "papers"
            entry.directory shouldBe true
            Files.exists(root.resolve("docs")) shouldBe false
            Files.readString(root.resolve("papers/deep/a.md")) shouldBe "content"
        }

        "move can relocate into another existing folder" {
            val (service, root) = fixture()
            service.put(root, "a.md")
            Files.createDirectories(root.resolve("dest"))

            service.move(root, "a.md", "dest/a.md").path shouldBe "dest/a.md"
        }

        "move never overwrites: an existing destination is a conflict and both entries are unchanged" {
            val (service, root) = fixture()
            service.put(root, "a.md", "first")
            service.put(root, "b.md", "second")
            service.put(root, "d1/x.txt", "x")
            Files.createDirectories(root.resolve("d2"))

            shouldThrow<FileExistsException> { service.move(root, "a.md", "b.md") }
            shouldThrow<FileExistsException> { service.move(root, "d1", "d2") }
            shouldThrow<FileExistsException> { service.move(root, "a.md", "d2") }

            Files.readString(root.resolve("a.md")) shouldBe "first"
            Files.readString(root.resolve("b.md")) shouldBe "second"
            Files.readString(root.resolve("d1/x.txt")) shouldBe "x"
        }

        "move accepts a case-only rename of the same entry" {
            val (service, root) = fixture()
            service.put(root, "readme.md", "content")

            service.move(root, "readme.md", "README.md").path shouldBe "README.md"

            val names = Files.list(root).use { stream -> stream.map { it.fileName.toString() }.toList() }
            names shouldBe listOf("README.md")
            Files.readString(root.resolve("README.md")) shouldBe "content"
        }

        "move refuses the scope root, an unchanged name and a destination inside the source" {
            val (service, root) = fixture()
            service.put(root, "docs/sub/a.md")
            service.put(root, "b.md")

            shouldThrow<InvalidExchangePathException> { service.move(root, "docs", "docs") }
            shouldThrow<InvalidExchangePathException> { service.move(root, "docs", "docs/sub/docs") }
            shouldThrow<InvalidExchangePathException> { service.move(root, "docs", "docs/inner") }
            shouldThrow<InvalidExchangePathException> { service.move(root, ".", "x") }
            shouldThrow<InvalidExchangePathException> { service.move(root, "b.md", ".") }
            Files.exists(root.resolve("docs/sub/a.md")) shouldBe true
        }

        "move refuses a destination that escapes the scope, and an unsafe or reserved name" {
            val (service, root) = fixture()
            service.put(root, "a.md")
            Files.createDirectories(root.resolve(".git"))

            listOf("../a.md", "sub/../../a.md", ".git", "x/.GIT", "..", "", "y".repeat(256)).forEach { to ->
                shouldThrow<InvalidExchangePathException> { service.move(root, "a.md", to) }
            }
            Files.exists(root.resolve("a.md")) shouldBe true
        }

        "move refuses a reserved source" {
            val (service, root) = fixture()
            Files.createDirectories(root.resolve(".git"))
            Files.createDirectories(root.resolve("sub"))

            shouldThrow<InvalidExchangePathException> { service.move(root, ".git", "git2") }
            shouldThrow<InvalidExchangePathException> { service.move(root, ".GIT", "git2") }
            Files.isDirectory(root.resolve(".git")) shouldBe true
        }

        "move reports a missing source and a missing destination parent, and creates no parent" {
            val (service, root) = fixture()
            service.put(root, "a.md")

            shouldThrow<NoSuchFileException> { service.move(root, "missing.md", "b.md") }
            shouldThrow<NoSuchFileException> { service.move(root, "a.md", "nope/b.md") }
            Files.exists(root.resolve("nope")) shouldBe false
            Files.exists(root.resolve("a.md")) shouldBe true
        }

        "move refuses a destination whose parent is a file" {
            val (service, root) = fixture()
            service.put(root, "a.md")
            service.put(root, "file.txt")

            shouldThrow<NotDirectoryException> { service.move(root, "a.md", "file.txt/b.md") }
        }

        "move refuses a folder that holds git metadata, at any depth and in any case, and leaves it untouched" {
            val (service, root) = fixture()
            service.put(root, "project/src/a.txt")
            Files.createDirectories(root.resolve("project/nested/.git"))
            service.put(root, "worktree/ok.txt")
            Files.writeString(root.resolve("worktree/.GIT"), "gitdir: elsewhere")

            shouldThrow<InvalidExchangePathException> { service.move(root, "project", "renamed") }
            shouldThrow<InvalidExchangePathException> { service.move(root, "worktree", "renamed") }

            Files.exists(root.resolve("project/src/a.txt")) shouldBe true
            Files.exists(root.resolve("worktree/ok.txt")) shouldBe true
            Files.exists(root.resolve("renamed")) shouldBe false
        }

        "move refuses a folder that holds a symbolic link, and a symbolic link as the source" {
            val (service, root) = fixture()
            service.put(root, "folder/a.txt")
            service.put(root, "target.txt")
            val linked = link(root.resolve("folder/inner-link"), root.resolve("target.txt"))
            val sourceLinked = link(root.resolve("link-source"), root.resolve("target.txt"))

            if (linked) {
                shouldThrow<InvalidExchangePathException> { service.move(root, "folder", "renamed") }
                Files.exists(root.resolve("folder/a.txt")) shouldBe true
                Files.exists(root.resolve("renamed")) shouldBe false
            }
            if (sourceLinked) {
                shouldThrow<InvalidExchangePathException> { service.move(root, "link-source", "renamed") }
                Files.isSymbolicLink(root.resolve("link-source")) shouldBe true
            }
        }

        "move refuses a source that is reached through a symbolic link leaving the scope" {
            val (service, root) = fixture()
            val outside = Files.createTempDirectory("exchange-manager-outside")
            Files.writeString(outside.resolve("secret.txt"), "secret")
            val linked = link(root.resolve("out"), outside)

            if (linked) {
                shouldThrow<InvalidExchangePathException> { service.move(root, "out/secret.txt", "stolen.txt") }
                Files.exists(outside.resolve("secret.txt")) shouldBe true
                Files.exists(root.resolve("stolen.txt")) shouldBe false
            }
        }

        // -------------------------------------------------------------------------
        // Folder summary and recursive delete
        // -------------------------------------------------------------------------

        "folderSummary counts the files and folders of a nested tree, the folder excluded" {
            val (service, root) = fixture()
            service.put(root, "docs/a.md")
            service.put(root, "docs/sub/b.md")
            service.put(root, "docs/sub/deeper/c.md")
            Files.createDirectories(root.resolve("docs/empty"))

            val summary = service.folderSummary(root, "docs")

            summary.path shouldBe "docs"
            summary.files shouldBe 3
            summary.directories shouldBe 3
        }

        "folderSummary of an empty folder is zero" {
            val (service, root) = fixture()
            Files.createDirectories(root.resolve("empty"))

            service.folderSummary(root, "empty").let { it.files to it.directories } shouldBe (0 to 0)
        }

        "folderSummary and deleteDirectory refuse a blank path, the root, a file and a missing folder" {
            val (service, root) = fixture()
            service.put(root, "a.txt")
            service.put(root, "docs/b.txt")

            listOf("", "  ").forEach { path ->
                shouldThrow<InvalidExchangePathException> { service.folderSummary(root, path) }
                shouldThrow<InvalidExchangePathException> { service.deleteDirectory(root, path) }
            }
            shouldThrow<InvalidExchangePathException> { service.deleteDirectory(root, "docs/..") }
            shouldThrow<InvalidExchangePathException> { service.deleteDirectory(root, "../x") }
            shouldThrow<NotDirectoryException> { service.folderSummary(root, "a.txt") }
            shouldThrow<NotDirectoryException> { service.deleteDirectory(root, "a.txt") }
            shouldThrow<NoSuchFileException> { service.folderSummary(root, "missing") }
            shouldThrow<NoSuchFileException> { service.deleteDirectory(root, "missing") }
            Files.exists(root.resolve("a.txt")) shouldBe true
            Files.exists(root.resolve("docs/b.txt")) shouldBe true
        }

        "deleteDirectory removes a non-empty tree and returns the number of items" {
            val (service, root) = fixture()
            service.put(root, "docs/a.md")
            service.put(root, "docs/sub/b.md")
            service.put(root, "keep.txt")
            service.put(root, "docs-sibling/c.md")

            service.deleteDirectory(root, "docs") shouldBe 3

            Files.exists(root.resolve("docs")) shouldBe false
            Files.exists(root.resolve("keep.txt")) shouldBe true
            Files.exists(root.resolve("docs-sibling/c.md")) shouldBe true
        }

        "deleteDirectory removes an empty folder" {
            val (service, root) = fixture()
            Files.createDirectories(root.resolve("empty"))

            service.deleteDirectory(root, "empty") shouldBe 0

            Files.exists(root.resolve("empty")) shouldBe false
        }

        "a folder holding a nested .git is refused and NOTHING is deleted" {
            val (service, root) = fixture()
            service.put(root, "repo/a-first.txt")
            service.put(root, "repo/src/b.txt")
            Files.createDirectories(root.resolve("repo/z-last/.git"))
            Files.writeString(root.resolve("repo/z-last/.git/config"), "[core]")
            service.put(root, "linked/a.txt")
            Files.writeString(root.resolve("linked/.GIT"), "gitdir: elsewhere")

            shouldThrow<InvalidExchangePathException> { service.deleteDirectory(root, "repo") }
            shouldThrow<InvalidExchangePathException> { service.deleteDirectory(root, "linked") }
            shouldThrow<InvalidExchangePathException> { service.folderSummary(root, "repo") }

            Files.exists(root.resolve("repo/a-first.txt")) shouldBe true
            Files.exists(root.resolve("repo/src/b.txt")) shouldBe true
            Files.exists(root.resolve("repo/z-last/.git/config")) shouldBe true
            Files.exists(root.resolve("linked/a.txt")) shouldBe true
        }

        "deleting the reserved entry itself is refused" {
            val (service, root) = fixture()
            Files.createDirectories(root.resolve(".git"))

            shouldThrow<InvalidExchangePathException> { service.deleteDirectory(root, ".git") }
            shouldThrow<InvalidExchangePathException> { service.folderSummary(root, ".GIT") }
            Files.isDirectory(root.resolve(".git")) shouldBe true
        }

        "deleteDirectory removes a link inside the folder as a link and never touches its target" {
            val (service, root) = fixture()
            val outside = Files.createTempDirectory("exchange-manager-outside")
            Files.writeString(outside.resolve("secret.txt"), "secret")
            service.put(root, "folder/a.txt")
            val linkedDirectory = link(root.resolve("folder/out"), outside)
            val linkedFile = link(root.resolve("folder/secret-link"), outside.resolve("secret.txt"))

            if (linkedDirectory || linkedFile) {
                service.deleteDirectory(root, "folder")

                Files.exists(root.resolve("folder")) shouldBe false
                Files.readString(outside.resolve("secret.txt")) shouldBe "secret"
            }
        }

        "deleteDirectory refuses a folder that is a symbolic link" {
            val (service, root) = fixture()
            val outside = Files.createTempDirectory("exchange-manager-outside")
            Files.writeString(outside.resolve("secret.txt"), "secret")
            val linked = link(root.resolve("out"), outside)

            if (linked) {
                shouldThrow<InvalidExchangePathException> { service.deleteDirectory(root, "out") }
                Files.readString(outside.resolve("secret.txt")) shouldBe "secret"
            }
        }
    })
