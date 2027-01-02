package io.whozoss.agentos.plugins.file

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.tool.ToolEffect
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import kotlin.io.path.pathString

class FileToolEffectSpec :
    StringSpec({
        "every file tool declares its effect and none is UNKNOWN" {
            val root = Files.createTempDirectory("effects")
            try {
                val config = jacksonObjectMapper().readTree("""{"rootPath": "${root.pathString}"}""")
                val effects = FileToolProvider().provideTools(config, "F").associate { it.name.removePrefix("F__") to it.getEffect() }

                effects shouldBe
                    mapOf(
                        "listFiles" to ToolEffect.READ,
                        "readFile" to ToolEffect.READ,
                        "readAsImage" to ToolEffect.READ,
                        "readDocument" to ToolEffect.READ,
                        "readSpreadsheet" to ToolEffect.READ,
                        "searchFiles" to ToolEffect.READ,
                        "editFiles" to ToolEffect.WRITE,
                        "moveFile" to ToolEffect.WRITE,
                        "copyFile" to ToolEffect.WRITE,
                        "embedImages" to ToolEffect.WRITE,
                        "remove" to ToolEffect.DELETE,
                    )
            } finally {
                root.toFile().deleteRecursively()
            }
        }

        "the file tools return content of the platform, not external content" {
            val root = Files.createTempDirectory("effects")
            try {
                val config = jacksonObjectMapper().readTree("""{"rootPath": "${root.pathString}"}""")
                FileToolProvider().provideTools(config, "F").none { it.externalContent } shouldBe true
            } finally {
                root.toFile().deleteRecursively()
            }
        }
    })
