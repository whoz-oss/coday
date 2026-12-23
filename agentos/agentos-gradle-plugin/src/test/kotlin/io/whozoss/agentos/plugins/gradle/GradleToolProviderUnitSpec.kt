package io.whozoss.agentos.plugins.gradle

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
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files

class GradleToolProviderUnitSpec :
    StringSpec({

        val provider = GradleToolProvider()
        val mapper = jacksonObjectMapper()

        fun json(block: String) = mapper.readTree(block)

        fun <T> withTempProject(block: (String) -> T): T {
            val dir = Files.createTempDirectory("agentos-gradle-provider").toFile()
            try {
                // forward slashes: the path is embedded in a JSON string
                return block(dir.absolutePath.replace('\\', '/'))
            } finally {
                dir.deleteRecursively()
            }
        }

        // --- integrationType ---

        "integrationType should be GRADLE" {
            provider.integrationType shouldBe "GRADLE"
        }

        // --- configSchema ---

        "configSchema should be a JSON object schema requiring projectDirectory" {
            val schema = provider.configSchema
            schema.get("type").asText() shouldBe "object"
            schema.get("required").toString() shouldContain "projectDirectory"
            schema.get("additionalProperties").asBoolean() shouldBe false
        }

        "configSchema should document the path tokens of projectDirectory" {
            val description =
                provider.configSchema
                    .get("properties")
                    .get("projectDirectory")
                    .get("description")
                    .asText()

            description shouldContain "{{NAMESPACE_CONFIG_PATH}}"
            description shouldContain "follows the case's Git worktree"
            description shouldContain "{{CASE_EXCHANGE}}"
            ("/repo" in description) shouldBe false
        }

        // --- null / missing / invalid config: the provider must not throw, returns empty ---

        "null config should return empty tool list" {
            provider.provideTools(null, "TEST").shouldBeEmpty()
        }

        "JSON null config should return empty tool list" {
            provider.provideTools(json("null"), "TEST").shouldBeEmpty()
        }

        "missing projectDirectory should return empty tool list" {
            provider.provideTools(json("{}"), "TEST").shouldBeEmpty()
        }

        "relative projectDirectory should return empty tool list" {
            provider.provideTools(json("""{"projectDirectory": "relative/path"}"""), "TEST").shouldBeEmpty()
        }

        "an invalid config is logged by integration and exception class only, the config value stays at DEBUG" {
            val logger = LoggerFactory.getLogger(GradleToolProvider::class.java) as Logger
            val previousLevel = logger.level
            logger.level = Level.DEBUG
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            try {
                provider.provideTools(json("""{"projectDirectory": "relative/CONFIG-VALUE-MARKER"}"""), "MY_GRADLE").shouldBeEmpty()
            } finally {
                logger.detachAppender(appender)
                appender.stop()
                logger.level = previousLevel
            }

            val error = appender.list.single { it.level == Level.ERROR }
            error.formattedMessage shouldContain "MY_GRADLE"
            error.formattedMessage shouldContain "IllegalArgumentException"
            appender.list.filter { it.level.isGreaterOrEqual(Level.INFO) }.forEach {
                it.formattedMessage shouldNotContain "CONFIG-VALUE-MARKER"
            }
            appender.list.any { it.level == Level.DEBUG && it.formattedMessage.contains("CONFIG-VALUE-MARKER") } shouldBe true
        }

        // --- valid config ---

        "configSchema should describe the gradlewDirectory next to the projectDirectory" {
            val properties = provider.configSchema.get("properties")

            properties.has("gradlewDirectory") shouldBe true
            properties
                .get("gradlewDirectory")
                .get("description")
                .asText() shouldContain "relative to the project directory"
            provider.configSchema.get("required").toString() shouldBe """["projectDirectory"]"""
        }

        "a gradlewDirectory that climbs out of the project directory should return an empty tool list" {
            withTempProject { dir ->
                provider
                    .provideTools(
                        json("""{"projectDirectory": "$dir", "gradlewDirectory": "../elsewhere"}"""),
                        "TEST",
                    ).shouldBeEmpty()
            }
        }

        "a gradlewDirectory inside the project directory should return the three tools" {
            withTempProject { dir ->
                provider.provideTools(
                    json("""{"projectDirectory": "$dir", "gradlewDirectory": "backend"}"""),
                    "TEST",
                ) shouldHaveSize 3
            }
        }

        "configSchema should declare the optional worktreesDirectory, never required" {
            val properties = provider.configSchema.get("properties")

            properties.has("worktreesDirectory") shouldBe true
            properties.get("worktreesDirectory").get("description").asText() shouldContain "relative to the project directory"
            provider.configSchema.get("required").toString() shouldBe """["projectDirectory"]"""
        }

        "a worktreesDirectory that climbs out of the project directory should return an empty tool list" {
            withTempProject { dir ->
                provider
                    .provideTools(
                        json("""{"projectDirectory": "$dir", "worktreesDirectory": "../elsewhere"}"""),
                        "TEST",
                    ).shouldBeEmpty()
            }
        }

        "tools mention the worktree parameter only when worktreesDirectory is configured" {
            withTempProject { dir ->
                val without = provider.provideTools(json("""{"projectDirectory": "$dir"}"""), null)
                val with = provider.provideTools(json("""{"projectDirectory": "$dir", "worktreesDirectory": ".worktrees"}"""), null)

                with shouldHaveSize 3
                without.forEach { it.inputSchema shouldNotContain "worktree" }
                with.forEach { it.inputSchema shouldContain "\"worktree\"" }
            }
        }

        "valid config should return the three tools prefixed with the config name" {
            withTempProject { dir ->
                val tools = provider.provideTools(json("""{"projectDirectory": "$dir"}"""), "MY_PROJECT")

                tools shouldHaveSize 3
                tools.map { it.name } shouldBe
                    listOf(
                        "MY_PROJECT__gradle_tests",
                        "MY_PROJECT__gradle_compile",
                        "MY_PROJECT__gradle_dependency_insight",
                    )
            }
        }

        "null configName should produce tools without prefix" {
            withTempProject { dir ->
                val tools = provider.provideTools(json("""{"projectDirectory": "$dir"}"""), null)

                tools.map { it.name } shouldBe listOf("gradle_tests", "gradle_compile", "gradle_dependency_insight")
            }
        }

        "every tool should declare a version and a schema requiring timeoutSeconds" {
            withTempProject { dir ->
                val tools = provider.provideTools(json("""{"projectDirectory": "$dir"}"""), null)

                tools.forEach {
                    it.version shouldBe "1.0.0"
                    it.inputSchema shouldContain "timeoutSeconds"
                }
            }
        }
    })
