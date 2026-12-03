package io.whozoss.agentos.exchange

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.git.GitMetadataEntries
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * Browsing one directory level at a time.
 *
 * This exists because the recursive manifest is unusable on a repository: an associated namespace
 * returns thousands of entries flat, on every open. Here the cost and the response are bounded by
 * one directory.
 */
class ExchangeDirectoryListingSpec :
    StringSpec({

        val service = ExchangeStorageService(ExchangeStorageConfigProperties(), listOf(GitMetadataEntries()))

        /** A scope shaped like a checkout: nested sources, a dotfile, and git metadata. */
        fun checkout(): Path {
            val root = Files.createTempDirectory("agentos-browse-")
            root.resolve("README.md").writeText("readme\n")
            root.resolve(".gitignore").writeText("node_modules/\n")
            root.resolve("src/main").createDirectories()
            root.resolve("src/main/app.ts").writeText("export const x = 1\n")
            root.resolve("src/index.ts").writeText("export * from './main/app'\n")
            root.resolve("docs").createDirectories()
            root.resolve("docs/guide.md").writeText("guide\n")
            root.resolve(".git/objects").createDirectories()
            root.resolve(".git/config").writeText("[core]\n")
            return root
        }

        "the root level lists its own children only, never the whole tree" {
            val (entries, total) = service.listDirectory(checkout(), "", 0, 100)

            // src/main/app.ts is two levels down and must not appear here.
            entries.map { it.path } shouldContainExactly listOf("docs", "src", ".gitignore", "README.md")
            total shouldBe 4
        }

        "directories come first, then files, each alphabetically" {
            val (entries, _) = service.listDirectory(checkout(), "", 0, 100)

            entries.map { it.directory } shouldContainExactly listOf(true, true, false, false)
        }

        "descending into a directory lists that level" {
            val (entries, total) = service.listDirectory(checkout(), "src", 0, 100)

            entries.map { it.path } shouldContainExactly listOf("src/main", "src/index.ts")
            total shouldBe 2
        }

        "a directory reports no size, a file reports its own" {
            val (entries, _) = service.listDirectory(checkout(), "", 0, 100)

            entries.first { it.name == "src" }.size shouldBe null
            (entries.first { it.name == "README.md" }.size ?: 0) shouldBe "readme\n".length.toLong()
        }

        "git metadata is never listed" {
            val (entries, _) = service.listDirectory(checkout(), "", 0, 100)

            entries.none { it.name == ".git" } shouldBe true
            shouldThrow<InvalidExchangePathException> { service.listDirectory(checkout(), ".git", 0, 100) }
        }

        "results are paginated, and the total counts the whole directory" {
            val root = Files.createTempDirectory("agentos-browse-many-")
            repeat(25) { root.resolve("file-%02d.txt".format(it)).writeText("x") }

            val (firstPage, total) = service.listDirectory(root, "", 0, 10)
            val (thirdPage, _) = service.listDirectory(root, "", 2, 10)

            firstPage.size shouldBe 10
            total shouldBe 25
            thirdPage.size shouldBe 5
            firstPage.first().name shouldBe "file-00.txt"
            thirdPage.last().name shouldBe "file-24.txt"
        }

        "a very large page is empty rather than overflowing its offset" {
            val (entries, total) = service.listDirectory(checkout(), "", Int.MAX_VALUE, 500)
            entries shouldBe emptyList()
            total shouldBe 4
        }

        "a symlink is skipped rather than followed out of the scope" {
            val root = checkout()
            val outside = Files.createTempDirectory("agentos-outside-")
            outside.resolve("secret.txt").writeText("not yours\n")
            val linked = runCatching { Files.createSymbolicLink(root.resolve("escape"), outside) }.isSuccess

            if (linked) {
                val (entries, _) = service.listDirectory(root, "", 0, 100)
                entries.none { it.name == "escape" } shouldBe true
            }
        }

        "listing a file rather than a directory is refused" {
            shouldThrow<NotDirectoryException> { service.listDirectory(checkout(), "README.md", 0, 100) }
        }

        "listing a missing directory is refused" {
            shouldThrow<NoSuchFileException> { service.listDirectory(checkout(), "nope", 0, 100) }
        }

        "traversal outside the scope is refused" {
            shouldThrow<InvalidExchangePathException> { service.listDirectory(checkout(), "../..", 0, 100) }
        }

        "sorted by modification time, directories come first then files, most recent first, ties by name" {
            val root = Files.createTempDirectory("agentos-browse-modified-")
            val base = Instant.parse("2026-01-01T00:00:00Z")

            fun touch(
                name: String,
                minutes: Long,
                directory: Boolean = false,
            ) {
                val path = root.resolve(name)
                if (directory) path.createDirectories() else path.writeText("x")
                Files.setLastModifiedTime(path, FileTime.from(base.plusSeconds(minutes * 60)))
            }
            touch("old-dir", 1, directory = true)
            touch("new-dir", 50, directory = true)
            touch("a-old.txt", 5)
            touch("z-newest.txt", 30)
            touch("b-tie.txt", 20)
            touch("a-tie.txt", 20)

            val (entries, total) = service.listDirectory(root, "", 0, 100, ExchangeDirectorySort.MODIFIED)

            entries.map { it.name } shouldContainExactly
                listOf("new-dir", "old-dir", "z-newest.txt", "a-tie.txt", "b-tie.txt", "a-old.txt")
            total shouldBe 6
        }

        "sorting by modification time happens before pagination" {
            val root = Files.createTempDirectory("agentos-browse-modified-pages-")
            val base = Instant.parse("2026-01-01T00:00:00Z")
            // file-00 is the oldest, file-24 the most recent: the reverse of the alphabetical order.
            repeat(25) {
                val file = root.resolve("file-%02d.txt".format(it))
                file.writeText("x")
                Files.setLastModifiedTime(file, FileTime.from(base.plusSeconds(it * 60L)))
            }

            val (firstPage, total) = service.listDirectory(root, "", 0, 10, ExchangeDirectorySort.MODIFIED)
            val (lastPage, _) = service.listDirectory(root, "", 2, 10, ExchangeDirectorySort.MODIFIED)

            total shouldBe 25
            firstPage.map { it.name } shouldContainExactly (24 downTo 15).map { "file-%02d.txt".format(it) }
            lastPage.map { it.name } shouldContainExactly (4 downTo 0).map { "file-%02d.txt".format(it) }
        }

        "the name order is the default and ignores modification times" {
            val root = Files.createTempDirectory("agentos-browse-default-")
            val base = Instant.parse("2026-01-01T00:00:00Z")
            listOf("a.txt" to 10L, "b.txt" to 1L).forEach { (name, minutes) ->
                val file = root.resolve(name)
                file.writeText("x")
                Files.setLastModifiedTime(file, FileTime.from(base.plusSeconds(minutes * 60)))
            }

            service.listDirectory(root, "", 0, 100).first.map { it.name } shouldContainExactly listOf("a.txt", "b.txt")
            service.listDirectory(root, "", 0, 100, ExchangeDirectorySort.NAME).first.map { it.name } shouldContainExactly
                listOf("a.txt", "b.txt")
        }

        "a scope that was never written to is empty rather than an error" {
            val never = Files.createTempDirectory("agentos-browse-").resolve("absent")

            service.listDirectory(never, "", 0, 100) shouldBe (emptyList<Any>() to 0)
        }
    })
