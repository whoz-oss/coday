package io.whozoss.agentos.plugin.filesystem

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

const val WAIT_DELAY_MS = 5000L

class FilesystemYamlCacheUnitSpec :
    StringSpec({

        fun tempDir(): Path = Files.createTempDirectory("yaml-cache-test")

        fun writeYaml(
            dir: Path,
            filename: String,
            content: String,
        ): Path = dir.resolve(filename).also { Files.writeString(it, content) }

        // Simple parser: reads the file content as a trimmed string, returns null if blank.
        val stringParser: (Path) -> String? = { file ->
            Files.readString(file).trim().takeIf { it.isNotBlank() }
        }

        // Counting parser: tracks how many times it has been invoked.
        fun countingParser(counter: MutableList<Path>): (Path) -> String? =
            { file ->
                counter.add(file)
                Files.readString(file).trim().takeIf { it.isNotBlank() }
            }

        // Failing parser: always throws.
        val failingParser: (Path) -> String? = { throw RuntimeException("parse error") }

        "getAll returns parsed items from a valid directory" {
            val dir = tempDir()
            writeYaml(dir, "a.yaml", "hello")
            writeYaml(dir, "b.yml", "world")

            val cache = FilesystemYamlCache(dir, stringParser)
            val result = cache.getAll()

            result shouldHaveSize 2
            result.toSet() shouldBe setOf("hello", "world")
        }

        "getAll returns empty list when directory does not exist" {
            val nonExistent = Path.of("/tmp/does-not-exist-${System.nanoTime()}")

            val cache = FilesystemYamlCache(nonExistent, stringParser)

            cache.getAll().shouldBeEmpty()
        }

        "getAll returns empty list when path is a file not a directory" {
            val file = Files.createTempFile("not-a-dir", ".yaml")
            Files.writeString(file, "content")

            val cache = FilesystemYamlCache(file, stringParser)

            cache.getAll().shouldBeEmpty()
        }

        "getAll ignores files whose parsing fails and returns the rest" {
            val dir = tempDir()
            writeYaml(dir, "good.yaml", "ok")
            writeYaml(dir, "bad.yaml", "will-fail")

            var callCount = 0
            val partiallyFailingParser: (Path) -> String? = { file ->
                callCount++
                if (file.fileName.toString() == "bad.yaml") throw RuntimeException("intentional")
                Files.readString(file).trim()
            }

            val cache = FilesystemYamlCache(dir, partiallyFailingParser)
            val result = cache.getAll()

            result shouldHaveSize 1
            result.first() shouldBe "ok"
        }

        "getAll returns empty list when directory is empty" {
            val dir = tempDir()

            val cache = FilesystemYamlCache(dir, stringParser)

            cache.getAll().shouldBeEmpty()
        }

        "getAll ignores non-yaml files" {
            val dir = tempDir()
            writeYaml(dir, "agent.yaml", "yaml-content")
            dir.resolve("readme.txt").also { Files.writeString(it, "ignored") }
            dir.resolve("config.json").also { Files.writeString(it, "ignored") }

            val cache = FilesystemYamlCache(dir, stringParser)
            val result = cache.getAll()

            result shouldHaveSize 1
            result.first() shouldBe "yaml-content"
        }

        "getAll calls parser only once within TTL on successive calls" {
            val dir = tempDir()
            writeYaml(dir, "a.yaml", "item")

            val invocations = mutableListOf<Path>()
            val cache = FilesystemYamlCache(dir, countingParser(invocations), ttl = Duration.ofMinutes(5))

            cache.getAll()
            cache.getAll()
            cache.getAll()

            invocations shouldHaveSize 1
        }

        "getAll reloads after TTL expiry" {
            val dir = tempDir()
            writeYaml(dir, "a.yaml", "v1")

            val invocations = mutableListOf<Path>()
            val cache = FilesystemYamlCache(dir, countingParser(invocations), ttl = Duration.ofMillis(200))

            cache.getAll()
            Thread.sleep(WAIT_DELAY_MS)
            cache.getAll()

            invocations shouldHaveSize 2
        }

        "getAll with custom filePredicate matches only matching files and ignores yaml files" {
            val dir = tempDir()
            writeYaml(dir, "SKILL.md", "skill-content")
            dir.resolve("notes.yaml").also { Files.writeString(it, "yaml-content") }
            dir.resolve("README.md").also { Files.writeString(it, "readme") }

            val skillPredicate: (Path) -> Boolean = { it.fileName.toString() == "SKILL.md" }
            val cache = FilesystemYamlCache(dir, stringParser, filePredicate = skillPredicate)
            val result = cache.getAll()

            result shouldHaveSize 1
            result.first() shouldBe "skill-content"
        }

        "getAll with default predicate still ignores non-yaml files after predicate parameter addition" {
            val dir = tempDir()
            writeYaml(dir, "agent.yaml", "yaml-content")
            dir.resolve("SKILL.md").also { Files.writeString(it, "skill-content") }

            // Default predicate: only .yaml/.yml
            val cache = FilesystemYamlCache(dir, stringParser)
            val result = cache.getAll()

            result shouldHaveSize 1
            result.first() shouldBe "yaml-content"
        }

        "getAll reflects updated file content after TTL expiry" {
            val dir = tempDir()
            val file = writeYaml(dir, "a.yaml", "original")

            val cache = FilesystemYamlCache(dir, stringParser, ttl = Duration.ofMillis(200))

            cache.getAll().first() shouldBe "original"

            Files.writeString(file, "updated")
            Thread.sleep(WAIT_DELAY_MS)

            cache.getAll().first() shouldBe "updated"
        }

        "getAll with default maxDepth scans nested subdirectories (unbounded, backward compatible)" {
            val dir = tempDir()
            writeYaml(dir, "top.yaml", "top")
            val nested = dir.resolve("a").resolve("b").also { Files.createDirectories(it) }
            writeYaml(nested, "deep.yaml", "deep")

            val cache = FilesystemYamlCache(dir, stringParser)
            val result = cache.getAll()

            result.toSet() shouldBe setOf("top", "deep")
        }

        "getAll with explicit maxDepth stops traversal before reaching deeper files" {
            val dir = tempDir()
            writeYaml(dir, "top.yaml", "top") // depth 1
            val nested = dir.resolve("a").also { Files.createDirectories(it) } // depth 1 directory
            writeYaml(nested, "shallow.yaml", "shallow") // depth 2
            val deeper = nested.resolve("b").also { Files.createDirectories(it) } // depth 2 directory
            writeYaml(deeper, "deep.yaml", "deep") // depth 3

            // maxDepth = 2: root is depth 0; \"top.yaml\" and directory \"a\" are depth 1;
            // \"shallow.yaml\" and directory \"a/b\" are depth 2 (last depth visited);
            // \"deep.yaml\" at depth 3 is never visited.
            val cache = FilesystemYamlCache(dir, stringParser, maxDepth = 2)
            val result = cache.getAll()

            result.toSet() shouldBe setOf("top", "shallow")
        }

        "getAll with maxDepth of 1 only scans files directly in the root directory" {
            val dir = tempDir()
            writeYaml(dir, "top.yaml", "top")
            val nested = dir.resolve("a").also { Files.createDirectories(it) }
            writeYaml(nested, "nested.yaml", "nested")

            val cache = FilesystemYamlCache(dir, stringParser, maxDepth = 1)
            val result = cache.getAll()

            result shouldBe listOf("top")
        }

        "FilesystemYamlCacheRegistry forwards maxDepth to each per-directory cache" {
            val dir = tempDir()
            writeYaml(dir, "top.yaml", "top")
            val nested = dir.resolve("a").also { Files.createDirectories(it) }
            writeYaml(nested, "nested.yaml", "nested")

            val registry =
                FilesystemYamlCacheRegistry<String>(
                    parser = { _, file -> Files.readString(file).trim().takeIf { it.isNotBlank() } },
                    maxDepth = 1,
                )
            val result = registry.getAll(dir)

            result shouldBe listOf("top")
        }

        "getEntries returns each parsed item with the file it was read from" {
            val dir = tempDir()
            val top = writeYaml(dir, "top.yaml", "top")
            val nested = writeYaml(dir.resolve("a").also { Files.createDirectories(it) }, "nested.yaml", "nested")
            writeYaml(dir, "blank.yaml", "  ")

            val registry = FilesystemYamlCacheRegistry<String>(parser = { _, file -> stringParser(file) })

            registry.getEntries(dir).map { it.value to it.file }.toSet() shouldBe setOf("top" to top, "nested" to nested)
            registry.getAll(dir).toSet() shouldBe setOf("top", "nested")
        }

        "invalidate makes the next read scan the directory again, whatever the ttl" {
            val dir = tempDir()
            writeYaml(dir, "a.yaml", "a")
            val cache = FilesystemYamlCache(dir, stringParser, ttl = Duration.ofHours(1))
            cache.getAll() shouldBe listOf("a")
            writeYaml(dir, "a.yaml", "changed")

            cache.getAll() shouldBe listOf("a")
            cache.invalidate()
            cache.getAll() shouldBe listOf("changed")
        }

        "clearAll makes a registry read a modified file again without waiting for the TTL" {
            val dir = tempDir()
            val file = writeYaml(dir, "a.yaml", "original")
            val registry =
                FilesystemYamlCacheRegistry<String>(
                    parser = { _, f -> Files.readString(f).trim().takeIf { it.isNotBlank() } },
                    ttl = Duration.ofMinutes(5),
                )
            registry.getAll(dir) shouldBe listOf("original")

            Files.writeString(file, "updated")
            registry.getAll(dir) shouldBe listOf("original")

            FilesystemYamlCacheRegistry.clearAll()

            registry.getAll(dir) shouldBe listOf("updated")
        }

        "clearAll clears every registry and counts the directories it forgot" {
            val dirA = tempDir().also { writeYaml(it, "a.yaml", "a") }
            val dirB = tempDir().also { writeYaml(it, "b.yaml", "b") }
            val dirC = tempDir().also { writeYaml(it, "c.yaml", "c") }
            val parser: (Path, Path) -> String? = { _, f -> Files.readString(f).trim() }
            val first = FilesystemYamlCacheRegistry(parser)
            val second = FilesystemYamlCacheRegistry(parser)
            first.getAll(dirA)
            first.getAll(dirB)
            second.getAll(dirC)

            // Other registries of the process may hold directories too: at least ours are counted.
            (FilesystemYamlCacheRegistry.clearAll() >= 3) shouldBe true

            first.clear() shouldBe 0
            second.clear() shouldBe 0
        }

        "clear forgets the directories of one registry only" {
            val dirA = tempDir().also { writeYaml(it, "a.yaml", "a") }
            val dirB = tempDir().also { writeYaml(it, "b.yaml", "b") }
            val parser: (Path, Path) -> String? = { _, f -> Files.readString(f).trim() }
            val first = FilesystemYamlCacheRegistry(parser)
            val second = FilesystemYamlCacheRegistry(parser)
            first.getAll(dirA)
            first.getAll(dirB)
            second.getAll(dirA)

            first.clear() shouldBe 2

            second.clear() shouldBe 1
        }

        // --- Reporting of unparsable files: once per version of the file and per day ---

        /** The WARN lines of the cache while [block] runs. */
        fun parseWarnings(block: () -> Unit): List<String> {
            val logger = LoggerFactory.getLogger(FilesystemYamlCache::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            try {
                block()
            } finally {
                logger.detachAppender(appender)
                appender.stop()
            }
            return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        }

        // Fails like Jackson: the location of the error on a second line of the message.
        val jacksonLikeParser: (Path) -> String? = { file ->
            val content = Files.readString(file).trim()
            if (content.startsWith("bad")) {
                throw RuntimeException("Cannot deserialize value of type `ArrayList`\n at [Source: (File); line: 6, column: 5]")
            }
            content
        }

        "an unparsable file is reported once, by name, with the parser message at DEBUG only" {
            val dir = tempDir()
            writeYaml(dir, "bad.yaml", "bad")
            val cache = FilesystemYamlCache(dir, jacksonLikeParser, ttl = Duration.ZERO)

            val warnings = parseWarnings { repeat(3) { cache.getAll() } }

            warnings shouldHaveSize 1
            warnings.single() shouldContain "bad.yaml"
            // not the directory, which holds the OS user name, and not what Jackson quotes of the file
            warnings.single() shouldNotContain dir.toString()
            warnings.single() shouldNotContain "Cannot deserialize value of type"
            warnings.single() shouldContain "RuntimeException"
        }

        "an unparsable file is reported again once it changed, and forgotten once it parses" {
            val dir = tempDir()
            val file = writeYaml(dir, "agent.yaml", "bad one")
            val cache = FilesystemYamlCache(dir, jacksonLikeParser, ttl = Duration.ZERO)
            fun touch(content: String) {
                Files.writeString(file, content)
                // Some file systems keep the modification time to the second: make the change visible.
                Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 2_000))
            }

            val warnings =
                parseWarnings {
                    cache.getAll()
                    touch("bad two")
                    cache.getAll()
                    touch("good")
                    cache.getAll() shouldBe listOf("good")
                    touch("bad three")
                    cache.getAll()
                }

            warnings shouldHaveSize 3
        }

        "an unparsable file is reported again on the next day, so each day's log says it is skipped" {
            val dir = tempDir()
            writeYaml(dir, "bad.yaml", "bad")
            var now = Instant.parse("2026-12-18T10:00:00Z")
            val clock =
                object : Clock() {
                    override fun getZone(): ZoneId = ZoneOffset.UTC

                    override fun withZone(zone: ZoneId): Clock = this

                    override fun instant(): Instant = now
                }
            val cache = FilesystemYamlCache(dir, jacksonLikeParser, ttl = Duration.ZERO, clock = clock)

            val warnings =
                parseWarnings {
                    cache.getAll()
                    now = Instant.parse("2026-12-18T23:00:00Z")
                    cache.getAll()
                    now = Instant.parse("2026-12-19T00:05:00Z")
                    cache.getAll()
                }

            warnings shouldHaveSize 2
        }

        "a deleted unparsable file is forgotten: recreated identical, it is reported again" {
            val dir = tempDir()
            val file = writeYaml(dir, "bad.yaml", "bad")
            val modified = Files.getLastModifiedTime(file)
            val cache = FilesystemYamlCache(dir, jacksonLikeParser, ttl = Duration.ZERO)

            val warnings =
                parseWarnings {
                    cache.getAll()
                    Files.delete(file)
                    cache.getAll()
                    writeYaml(dir, "bad.yaml", "bad")
                    Files.setLastModifiedTime(file, modified)
                    cache.getAll()
                }

            warnings shouldHaveSize 2
        }
    })

