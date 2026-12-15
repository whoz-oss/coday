package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.chat.UnknownToolCallback
import io.whozoss.agentos.sdk.tool.ToolContext
import java.util.UUID

class UnknownToolUnitSpec :
    StringSpec({
        val context = ToolContext(UUID.randomUUID(), null, null, emptyList())

        "the call fails with the message of UnknownToolCallback and the close declared names" {
            val result = UnknownTool("FILES__readFile", listOf("repo__readFile", "repo__editFiles")).execute(null, context)

            result.success shouldBe false
            result.errorType shouldBe UnknownTool.ERROR_TYPE
            result.output shouldBe UnknownToolCallback.message("FILES__readFile", listOf("repo__readFile"))
        }

        "a declared name equal but for case is close" {
            UnknownTool("Repo__ReadFile", listOf("repo__readFile", "repo__listFiles")).closeNames() shouldBe
                listOf("repo__readFile")
        }

        "a declared tool with the same name after another integration prefix is close, whatever the case" {
            UnknownTool("FILES__READFILE", listOf("repo__readFile", "docs__readFile", "readFile")).closeNames() shouldBe
                listOf("repo__readFile", "docs__readFile", "readFile")
        }

        "at most three close names are given" {
            val declared = (1..5).map { "integration$it" + "__readFile" }
            UnknownTool("FILES__readFile", declared).closeNames() shouldBe declared.take(UnknownTool.MAX_CLOSE_NAMES)
        }

        "an invented name has no close name, and neither has a blank one" {
            UnknownTool("GH_PLACEHOLDER", listOf("repo__readFile")).closeNames().shouldBeEmpty()
            UnknownTool("", listOf("repo__readFile")).closeNames().shouldBeEmpty()
        }
    })
