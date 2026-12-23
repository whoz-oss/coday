package io.whozoss.agentos.plugins.bash

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory

class BashToolProviderUnitSpec : StringSpec({

    val provider = BashToolProvider()
    val mapper = jacksonObjectMapper()

    fun json(block: String) = mapper.readTree(block)

    // --- integrationType ---

    "integrationType should be BASH" {
        provider.integrationType shouldBe "BASH"
    }

    // --- configSchema ---

    "configSchema should be a valid JSON object with required workingDirectory" {
        val schema = provider.configSchema
        schema.get("type").asText() shouldBe "object"
        schema.get("required").toString() shouldContain "workingDirectory"
    }

    // --- null / missing config ---

    "null config should return empty tool list" {
        provider.provideTools(null, "TEST").shouldBeEmpty()
    }

    "JSON null config should return empty tool list" {
        provider.provideTools(json("null"), "TEST").shouldBeEmpty()
    }

    // --- invalid config: provider must not throw, returns empty ---

    "missing workingDirectory should return empty tool list" {
        val config = json("""{"tools": [{"name": "t", "description": "d", "command": "ls"}]}""")
        provider.provideTools(config, "TEST").shouldBeEmpty()
    }

    "an invalid config is logged by integration and exception class only, the config value stays at DEBUG" {
        // the parser quotes the working directory it refuses
        val config = json("""{"workingDirectory": "relative/CONFIG-VALUE-MARKER", "tools": []}""")
        val logger = LoggerFactory.getLogger(BashToolProvider::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            provider.provideTools(config, "MY_BASH").shouldBeEmpty()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
            logger.level = previousLevel
        }

        val error = appender.list.single { it.level == Level.ERROR }
        error.formattedMessage shouldContain "MY_BASH"
        error.formattedMessage shouldContain "IllegalArgumentException"
        appender.list.filter { it.level.isGreaterOrEqual(Level.INFO) }.forEach {
            it.formattedMessage shouldNotContain "CONFIG-VALUE-MARKER"
        }
        appender.list.any { it.level == Level.DEBUG && it.formattedMessage.contains("CONFIG-VALUE-MARKER") } shouldBe true
    }

    "tool with PARAMETERS but no parametersDescription should return empty tool list" {
        val config = json("""
            {
                "workingDirectory": "/tmp",
                "tools": [{
                    "name": "search",
                    "description": "Searches",
                    "command": "grep -r PARAMETERS ."
                }]
            }
        """)
        provider.provideTools(config, "TEST").shouldBeEmpty()
    }

    "duplicate tool names should return empty tool list" {
        val config = json("""
            {
                "workingDirectory": "/tmp",
                "tools": [
                    {"name": "dup", "description": "d", "command": "echo a"},
                    {"name": "dup", "description": "d", "command": "echo b"}
                ]
            }
        """)
        provider.provideTools(config, "TEST").shouldBeEmpty()
    }

    // --- valid configs ---

    "valid config with one fixed tool should return one tool" {
        val config = json("""
            {
                "workingDirectory": "/tmp",
                "tools": [{
                    "name": "list",
                    "description": "Lists files",
                    "command": "ls -la"
                }]
            }
        """)
        val tools = provider.provideTools(config, "MY_PROJECT")
        tools shouldHaveSize 1
        tools[0].name shouldBe "MY_PROJECT__list"
    }

    "valid config with multiple tools should return all tools" {
        val config = json("""
            {
                "workingDirectory": "/repo",
                "tools": [
                    {"name": "test",   "description": "Run tests",  "command": "./gradlew test"},
                    {"name": "search", "description": "Search code", "command": "grep -r PARAMETERS src", "parametersDescription": "Pattern"},
                    {"name": "bash",   "description": "Raw bash",   "command": "PARAMETERS", "parametersDescription": "Full command"}
                ]
            }
        """)
        val tools = provider.provideTools(config, "PROJ")
        tools shouldHaveSize 3
        tools.map { it.name } shouldBe listOf("PROJ__test", "PROJ__search", "PROJ__bash")
    }

    "null configName should produce tools without prefix" {
        val config = json("""
            {
                "workingDirectory": "/tmp",
                "tools": [{"name": "list", "description": "Lists", "command": "ls"}]
            }
        """)
        val tools = provider.provideTools(config, null)
        tools[0].name shouldBe "list"
    }

    "empty tools array should return empty list" {
        val config = json("""{"workingDirectory": "/tmp", "tools": []}""")
        provider.provideTools(config, "TEST").shouldBeEmpty()
    }

    "valid config with no tools key should return empty list" {
        val config = json("""{"workingDirectory": "/tmp"}""")
        provider.provideTools(config, "TEST").shouldBeEmpty()
    }

    // --- tool input schema wiring ---

    "fixed tool should have empty properties schema" {
        val config = json("""
            {
                "workingDirectory": "/tmp",
                "tools": [{"name": "t", "description": "d", "command": "echo hi"}]
            }
        """)
        val tool = provider.provideTools(config, null)[0]
        tool.inputSchema shouldContain "\"properties\": {}"
    }

    "parameterised tool should expose parameters field in schema" {
        val config = json("""
            {
                "workingDirectory": "/tmp",
                "tools": [{
                    "name": "search",
                    "description": "Searches",
                    "command": "grep -r PARAMETERS .",
                    "parametersDescription": "The pattern to find"
                }]
            }
        """)
        val tool = provider.provideTools(config, null)[0]
        tool.inputSchema shouldContain "\"parameters\""
        tool.inputSchema shouldContain "The pattern to find"
    }
})
