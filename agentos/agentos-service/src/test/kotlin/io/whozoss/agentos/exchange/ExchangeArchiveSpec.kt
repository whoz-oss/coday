package io.whozoss.agentos.exchange

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import java.io.IOException
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Zip archives in the file exchange: browsing and reading in place, and extraction. They share one set of
 * invariants: an archive is never modified, nothing leaves the scope root, `.git` is never reached, an unsafe
 * archive is refused or contained, and a refused or failed extraction leaves nothing behind.
 */
class ExchangeArchiveSpec :
    StringSpec({

        fun newService(
            readMaxSizeBytes: Long = 100L * 1024 * 1024,
            extract: ExchangeExtractProperties = ExchangeExtractProperties(),
        ): ExchangeStorageService =
            ExchangeStorageService(
                ExchangeStorageConfigProperties(
                    mountRoot = Files.createTempDirectory("exchange-archive-mount").toString(),
                    readMaxSizeBytes = readMaxSizeBytes,
                    extract = extract,
                ),
                listOf(GitMetadataEntries()),
            )

        fun newRoot(): Path = Files.createTempDirectory("exchange-archive-root")

        /** Write a zip at [path] (under [root]) made by [block]. Names are written as given, even unsafe ones. */
        fun zip(
            root: Path,
            path: String,
            charset: Charset = StandardCharsets.UTF_8,
            block: ZipOutputStream.() -> Unit,
        ) {
            val file = root.resolve(path)
            file.parent?.let { Files.createDirectories(it) }
            ZipOutputStream(Files.newOutputStream(file), charset).use { it.block() }
        }

        fun ZipOutputStream.bytes(
            name: String,
            content: ByteArray,
            time: FileTime? = null,
        ) {
            putNextEntry(ZipEntry(name).also { entry -> time?.let { entry.lastModifiedTime = it } })
            write(content)
            closeEntry()
        }

        fun ZipOutputStream.file(
            name: String,
            text: String = "x",
            time: FileTime? = null,
        ) = bytes(name, text.toByteArray(), time)

        fun ZipOutputStream.dir(name: String) {
            putNextEntry(ZipEntry(name))
            closeEntry()
        }

        fun names(entries: List<io.whozoss.agentos.sdk.api.exchange.ExchangeDirectoryEntry>) = entries.map { it.name }

        /** Every file and folder under [directory], relative, sorted. */
        fun tree(directory: Path): List<String> =
            Files.walk(directory).use { stream ->
                stream.filter { it != directory }.map { directory.relativize(it).joinToString("/") }.sorted().toList()
            }

        // -------------------------------------------------------------------------
        // Browsing
        // -------------------------------------------------------------------------

        "an archive is browsed as folders first, then files, with archive-relative paths" {
            val service = newService()
            val root = newRoot()
            zip(root, "docs/report.zip") {
                file("readme.md", "hello")
                file("sub/notes.md", "notes")
                file("sub/deep/a.txt")
                file("zeta.txt")
            }

            val (atRoot, total) = service.listArchiveDirectory(root, "docs/report.zip", "", 0, 50)
            names(atRoot) shouldContainExactly listOf("sub", "readme.md", "zeta.txt")
            total shouldBe 3
            atRoot.first().directory shouldBe true
            atRoot.first().path shouldBe "sub"
            atRoot.first().size shouldBe null
            atRoot[1].size shouldBe 5L

            val (inSub, _) = service.listArchiveDirectory(root, "docs/report.zip", "sub", 0, 50)
            inSub.map { it.path } shouldContainExactly listOf("sub/deep", "sub/notes.md")
            service.listArchiveDirectory(root, "docs/report.zip", "/sub/deep/", 0, 50).first.map { it.path } shouldContainExactly
                listOf("sub/deep/a.txt")
        }

        "folders the zip does not name are synthesized, and an explicit empty folder is listed" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") {
                file("x/y/z.txt")
                dir("empty/")
            }

            val (entries, _) = service.listArchiveDirectory(root, "a.zip", "", 0, 50)
            names(entries) shouldContainExactly listOf("empty", "x")
            service.listArchiveDirectory(root, "a.zip", "empty", 0, 50).first shouldBe emptyList()
            names(service.listArchiveDirectory(root, "a.zip", "x", 0, 50).first) shouldContainExactly listOf("y")
        }

        "the archive is listed with the requested sort and paginated" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") {
                file("old.txt", time = FileTime.fromMillis(1_000_000_000_000))
                file("new.txt", time = FileTime.fromMillis(1_700_000_000_000))
                file("mid.txt", time = FileTime.fromMillis(1_500_000_000_000))
            }

            names(service.listArchiveDirectory(root, "a.zip", "", 0, 50, ExchangeDirectorySort.NAME).first) shouldContainExactly
                listOf("mid.txt", "new.txt", "old.txt")
            names(service.listArchiveDirectory(root, "a.zip", "", 0, 50, ExchangeDirectorySort.MODIFIED).first) shouldContainExactly
                listOf("new.txt", "mid.txt", "old.txt")

            val (firstPage, total) = service.listArchiveDirectory(root, "a.zip", "", 0, 2)
            val (secondPage, _) = service.listArchiveDirectory(root, "a.zip", "", 1, 2)
            total shouldBe 3
            names(firstPage) shouldContainExactly listOf("mid.txt", "new.txt")
            names(secondPage) shouldContainExactly listOf("old.txt")
        }

        "archiver noise, git entries and unsafe entry names are hidden while browsing" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") {
                file("ok.txt")
                file("__MACOSX/._ok.txt")
                file(".DS_Store")
                file("sub/.DS_Store")
                file(".git/config")
                file("../evil.txt")
                file("/abs.txt")
                file("C:/x.txt")
            }

            names(service.listArchiveDirectory(root, "a.zip", "", 0, 50).first) shouldContainExactly listOf("ok.txt")
        }

        "a request path that is unsafe or reserved is refused" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") {
                file(".git/config", "secret")
                file("ok.txt")
            }

            listOf("../x", "a/../b", ".git", ".GIT/config", "a\\b", "a\u0000b", "x".repeat(256)).forEach { path ->
                shouldThrow<InvalidExchangePathException> { service.listArchiveDirectory(root, "a.zip", path, 0, 50) }
            }
            shouldThrow<InvalidExchangePathException> { service.readArchiveContent(root, "a.zip", ".git/config") }
            shouldThrow<InvalidExchangePathException> { service.readArchiveBytes(root, "a.zip", "../ok.txt") }
        }

        "the archive path is checked: traversal, a text file, a folder, a missing file, garbage" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") { file("ok.txt") }
            service.writeNew(root, "notes.txt", "x".toByteArray(), ExchangeScope.CASE)
            Files.createDirectories(root.resolve("folder.zip"))
            Files.writeString(root.resolve("garbage.zip"), "this is not a zip")
            Files.write(root.resolve("empty.zip"), ByteArray(0))

            shouldThrow<InvalidExchangePathException> { service.listArchiveDirectory(root, "../../outside.zip", "", 0, 50) }
            shouldThrow<InvalidExchangePathException> { service.listArchiveDirectory(root, "", "", 0, 50) }
            shouldThrow<ExchangeArchiveException> { service.listArchiveDirectory(root, "notes.txt", "", 0, 50) }
                .message shouldBe "Not a zip archive"
            shouldThrow<ExchangeArchiveException> { service.listArchiveDirectory(root, "folder.zip/", "", 0, 50) }
            shouldThrow<NoSuchFileException> { service.listArchiveDirectory(root, "missing.zip", "", 0, 50) }
            shouldThrow<ExchangeArchiveException> { service.listArchiveDirectory(root, "garbage.zip", "", 0, 50) }
                .message shouldBe "Not a valid zip archive"
            shouldThrow<ExchangeArchiveException> { service.readArchiveContent(root, "empty.zip", "ok.txt") }
            shouldThrow<ExchangeArchiveException> { service.extractArchive(root, "notes.txt") }
        }

        "an archive reached through a symbolic link is not read" {
            val service = newService()
            val root = newRoot()
            val outside = newRoot()
            zip(outside, "real.zip") { file("ok.txt") }
            val linked = runCatching { Files.createSymbolicLink(root.resolve("link.zip"), outside.resolve("real.zip")) }.isSuccess
            if (linked) {
                shouldThrow<Exception> { service.listArchiveDirectory(root, "link.zip", "", 0, 50) }
            }
        }

        "names are decoded as UTF-8, with a CP437 fallback" {
            val service = newService()
            val root = newRoot()
            zip(root, "utf8.zip") { file("日本.txt") }
            zip(root, "cp437.zip", Charset.forName("IBM437")) { file("café.txt") }

            names(service.listArchiveDirectory(root, "utf8.zip", "", 0, 50).first) shouldContainExactly listOf("日本.txt")
            names(service.listArchiveDirectory(root, "cp437.zip", "", 0, 50).first) shouldContainExactly listOf("café.txt")
            service.readArchiveContent(root, "cp437.zip", "café.txt").content shouldBe "x"
        }

        "a nested archive is a plain file" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") { file("inner.zip", "PK-not-opened") }

            val (entries, _) = service.listArchiveDirectory(root, "a.zip", "", 0, 50)
            entries.single().directory shouldBe false
            entries.single().name shouldBe "inner.zip"
            shouldThrow<NotDirectoryException> { service.listArchiveDirectory(root, "a.zip", "inner.zip", 0, 50) }
        }

        "listing a path that names a file or nothing fails like a real folder" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") { file("sub/f.txt") }

            shouldThrow<NotDirectoryException> { service.listArchiveDirectory(root, "a.zip", "sub/f.txt", 0, 50) }
            shouldThrow<NoSuchFileException> { service.listArchiveDirectory(root, "a.zip", "nope", 0, 50) }
            shouldThrow<NoSuchFileException> { service.listArchiveDirectory(root, "a.zip", "sub/nope", 0, 50) }
        }

        // -------------------------------------------------------------------------
        // Reading
        // -------------------------------------------------------------------------

        "an entry is read as text and as bytes, exactly as written" {
            val service = newService()
            val root = newRoot()
            val binary = byteArrayOf(0, 1, 2, -1, -2, 127)
            zip(root, "a.zip") {
                file("sub/notes.txt", "héllo")
                bytes("bin/data.png", binary)
            }

            val content = service.readArchiveContent(root, "a.zip", "sub/notes.txt")
            content.content shouldBe "héllo"
            content.size shouldBe "héllo".toByteArray().size.toLong()
            content.mimeType shouldBe "text/plain"

            val (bytes, mime) = service.readArchiveBytes(root, "a.zip", "bin/data.png")
            bytes.toList() shouldBe binary.toList()
            mime shouldBe "image/png"
        }

        "reading a folder of the archive is a 400-class failure, and a missing entry a 404-class one" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") {
                file("sub/f.txt")
                dir("empty/")
            }

            shouldThrow<IOException> { service.readArchiveContent(root, "a.zip", "sub") }.message shouldBe "Entry is a directory"
            shouldThrow<IOException> { service.readArchiveBytes(root, "a.zip", "empty") }
            shouldThrow<InvalidExchangePathException> { service.readArchiveBytes(root, "a.zip", "") }
            shouldThrow<NoSuchFileException> { service.readArchiveContent(root, "a.zip", "sub/missing.txt") }
        }

        "a highly compressed entry is refused on its decompressed size" {
            val service = newService(readMaxSizeBytes = 64 * 1024)
            val root = newRoot()
            zip(root, "a.zip") {
                bytes("bomb.txt", ByteArray(2 * 1024 * 1024))
                file("small.txt", "ok")
            }
            // The zip itself is tiny, far below the cap: only the decompressed size can tell.
            (Files.size(root.resolve("a.zip")) < 64 * 1024) shouldBe true

            shouldThrow<ExchangeFileTooLargeException> { service.readArchiveContent(root, "a.zip", "bomb.txt") }
            shouldThrow<ExchangeFileTooLargeException> { service.readArchiveBytes(root, "a.zip", "bomb.txt") }
            service.readArchiveContent(root, "a.zip", "small.txt").content shouldBe "ok"
        }

        "an entry that is not UTF-8 text fails to decode but downloads as bytes" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") { bytes("b.bin", byteArrayOf(-1, -2, -3)) }

            shouldThrow<java.nio.charset.CharacterCodingException> { service.readArchiveContent(root, "a.zip", "b.bin") }
            service.readArchiveBytes(root, "a.zip", "b.bin").first.size shouldBe 3
        }

        "browsing and reading never modify the archive" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") { file("sub/f.txt") }
            val before = Files.readAllBytes(root.resolve("a.zip"))

            service.listArchiveDirectory(root, "a.zip", "", 0, 50)
            service.readArchiveContent(root, "a.zip", "sub/f.txt")
            service.readArchiveBytes(root, "a.zip", "sub/f.txt")

            Files.readAllBytes(root.resolve("a.zip")).toList() shouldBe before.toList()
            tree(root) shouldContainExactly listOf("a.zip")
        }

        // -------------------------------------------------------------------------
        // Extraction
        // -------------------------------------------------------------------------

        "extraction creates the sibling folder with the full content and keeps the archive" {
            val service = newService()
            val root = newRoot()
            zip(root, "docs/report.zip") {
                file("readme.md", "hello")
                file("sub/deep/a.txt", "deep")
                dir("empty/")
                file("__MACOSX/._readme.md")
                file(".DS_Store")
            }
            val before = Files.readAllBytes(root.resolve("docs/report.zip"))

            val entry = service.extractArchive(root, "docs/report.zip")

            entry.path shouldBe "docs/report"
            entry.name shouldBe "report"
            entry.directory shouldBe true
            tree(root.resolve("docs/report")) shouldContainExactlyInAnyOrder
                listOf("readme.md", "sub", "sub/deep", "sub/deep/a.txt", "empty")
            Files.readString(root.resolve("docs/report/readme.md")) shouldBe "hello"
            Files.readString(root.resolve("docs/report/sub/deep/a.txt")) shouldBe "deep"
            Files.readAllBytes(root.resolve("docs/report.zip")).toList() shouldBe before.toList()
            tree(root.resolve("docs")) shouldContainExactlyInAnyOrder
                listOf("report.zip", "report", "report/readme.md", "report/sub", "report/sub/deep", "report/sub/deep/a.txt", "report/empty")
        }

        "extraction names the folder after the archive whatever the case of the extension" {
            val service = newService()
            val root = newRoot()
            zip(root, "Bundle.ZIP") { file("a.txt") }

            service.extractArchive(root, "Bundle.ZIP").path shouldBe "Bundle"
            Files.exists(root.resolve("Bundle/a.txt")) shouldBe true
        }

        "extraction never overwrites an existing folder" {
            val service = newService()
            val root = newRoot()
            zip(root, "docs/report.zip") { file("new.txt") }
            service.writeNew(root, "docs/report/old.txt", "old".toByteArray(), ExchangeScope.CASE)

            shouldThrow<FileExistsException> { service.extractArchive(root, "docs/report.zip") }
                .message shouldBe "A folder named \"report\" already exists"

            tree(root.resolve("docs")) shouldContainExactlyInAnyOrder listOf("report.zip", "report", "report/old.txt")
            Files.readString(root.resolve("docs/report/old.txt")) shouldBe "old"
        }

        "extracting twice conflicts the second time" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") { file("f.txt") }

            service.extractArchive(root, "a.zip")
            shouldThrow<FileExistsException> { service.extractArchive(root, "a.zip") }
        }

        "an archive without a base name cannot be extracted" {
            val service = newService()
            val root = newRoot()
            zip(root, ".zip") { file("f.txt") }

            shouldThrow<InvalidExchangePathException> { service.extractArchive(root, ".zip") }
            tree(root) shouldContainExactly listOf(".zip")
        }

        "an archive that would be extracted into a reserved name is refused" {
            val service = newService()
            val root = newRoot()
            zip(root, ".git.zip") { file("f.txt") }

            shouldThrow<InvalidExchangePathException> { service.extractArchive(root, ".git.zip") }
        }

        "an unsafe or reserved entry name refuses the whole extraction and leaves no residue" {
            listOf("../evil.txt", "/tmp/x.txt", "C:/x.txt", ".git/config", "a/../../evil.txt", "sub/.GIT/HEAD").forEach { bad ->
                val service = newService()
                val root = newRoot()
                zip(root, "docs/report.zip") {
                    file("ok.txt")
                    file(bad)
                }

                val failure = shouldThrow<ExchangeArchiveException> { service.extractArchive(root, "docs/report.zip") }
                failure.message shouldBe "Archive contains an unsafe entry name"
                failure.message!! shouldNotContain root.toString()
                tree(root) shouldContainExactlyInAnyOrder listOf("docs", "docs/report.zip")
            }
        }

        "nothing is written outside the scope root by a zip-slip entry" {
            val service = newService()
            val container = Files.createTempDirectory("exchange-archive-container")
            val root = Files.createDirectories(container.resolve("scope"))
            zip(root, "report.zip") { file("../evil.txt") }

            shouldThrow<ExchangeArchiveException> { service.extractArchive(root, "report.zip") }

            tree(container) shouldContainExactlyInAnyOrder listOf("scope", "scope/report.zip")
        }

        "too many entries is refused as a limit, with no residue" {
            val service = newService(extract = ExchangeExtractProperties(maxEntries = 3))
            val root = newRoot()
            zip(root, "a.zip") { (1..4).forEach { file("f$it.txt") } }

            shouldThrow<ExchangeExtractLimitException> { service.extractArchive(root, "a.zip") }
                .message shouldBe "Archive exceeds the extraction limit of 3 entries"
            tree(root) shouldContainExactly listOf("a.zip")
        }

        "too many written bytes is refused whatever the compression ratio, with no residue" {
            val service = newService(extract = ExchangeExtractProperties(maxTotalSizeBytes = 1024 * 1024))
            val root = newRoot()
            zip(root, "a.zip") {
                bytes("first.bin", ByteArray(700 * 1024))
                bytes("second.bin", ByteArray(700 * 1024))
            }
            // 1.4 MB of zeros compresses to a few KB: the declared sizes are not what is limited.
            (Files.size(root.resolve("a.zip")) < 64 * 1024) shouldBe true

            shouldThrow<ExchangeExtractLimitException> { service.extractArchive(root, "a.zip") }
                .message shouldBe "Archive exceeds the extraction limit of 1048576 bytes"
            tree(root) shouldContainExactly listOf("a.zip")
        }

        "a too deep entry is refused as a limit, with no residue" {
            val service = newService(extract = ExchangeExtractProperties(maxDepth = 3))
            val root = newRoot()
            zip(root, "a.zip") {
                file("a/b/c.txt")
                file("a/b/c/d.txt")
            }

            shouldThrow<ExchangeExtractLimitException> { service.extractArchive(root, "a.zip") }
                .message shouldBe "Archive exceeds the extraction depth of 3 folders"
            tree(root) shouldContainExactly listOf("a.zip")
        }

        "entries of the same normalized name, or a file that is also a folder, are refused with no residue" {
            val duplicate: ZipOutputStream.() -> Unit = {
                file("dir/x.txt", "one")
                file("dir\\x.txt", "two")
            }
            val fileAndFolder: ZipOutputStream.() -> Unit = {
                file("a", "file")
                file("a/b.txt", "inside")
            }
            val folderThenFile: ZipOutputStream.() -> Unit = {
                dir("a/")
                file("a", "file")
            }
            listOf(duplicate, fileAndFolder, folderThenFile).forEach { block ->
                val service = newService()
                val root = newRoot()
                zip(root, "a.zip", block = block)

                shouldThrow<ExchangeArchiveException> { service.extractArchive(root, "a.zip") }
                    .message shouldBe "Archive contains conflicting entries"
                tree(root) shouldContainExactly listOf("a.zip")
            }
        }

        "everything extracted is a regular file or a folder, never a link" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") {
                // What `zip -y` stores for a link: the link text as the content.
                file("link", "../../etc/passwd")
                file("sub/f.txt")
            }

            service.extractArchive(root, "a.zip")

            Files.walk(root.resolve("a")).use { stream ->
                stream.forEach { path ->
                    Files.isSymbolicLink(path) shouldBe false
                    (Files.isRegularFile(path) || Files.isDirectory(path)) shouldBe true
                }
            }
            Files.readString(root.resolve("a/link")) shouldBe "../../etc/passwd"
        }

        "an extracted archive can be browsed as an ordinary folder" {
            val service = newService()
            val root = newRoot()
            zip(root, "a.zip") { file("sub/f.txt", "hi") }

            service.extractArchive(root, "a.zip")

            service.listDirectory(root, "a", 0, 50).first.map { it.name } shouldContainExactly listOf("sub")
            service.readContent(root, "a/sub/f.txt").content shouldBe "hi"
        }
    })
