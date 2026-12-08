package io.whozoss.agentos.plugin.filesystem

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.util.substituteJsonTokens

class ConfigPathSubstitutionUnitSpec :
    StringSpec({

        val configPath = "/home/alice/repos/myproject/.agentos"

        "tokenizeConfigPath puts the token back wherever the whole configPath appears" {
            val input =
                JsonNodeFactory.instance.objectNode().apply {
                    put("workingDirectory", configPath)
                    put("command", "$configPath/scripts/build.sh --config=$configPath/x.json")
                    putArray("args").add("$configPath/../repo").add("unrelated")
                    put("timeout", 30)
                }

            val result = tokenizeConfigPath(input, configPath)!!

            result.get("workingDirectory").textValue() shouldBe "{{NAMESPACE_CONFIG_PATH}}"
            result.get("command").textValue() shouldBe
                "{{NAMESPACE_CONFIG_PATH}}/scripts/build.sh --config={{NAMESPACE_CONFIG_PATH}}/x.json"
            result.get("args").values().map { it.textValue() } shouldBe listOf("{{NAMESPACE_CONFIG_PATH}}/../repo", "unrelated")
            result.get("timeout").intValue() shouldBe 30
            substituteJsonTokens(result, mapOf(NAMESPACE_CONFIG_PATH_TOKEN to configPath)) shouldBe input
        }

        "tokenizeConfigPath leaves a path that only starts with configPath alone" {
            val input = JsonNodeFactory.instance.objectNode().put("rootPath", "$configPath-old/x")

            tokenizeConfigPath(input, configPath)!!.get("rootPath").textValue() shouldBe "$configPath-old/x"
        }

        "tokenizeConfigPath leaves configPath alone inside a longer path or word" {
            val input =
                JsonNodeFactory.instance
                    .objectNode()
                    .put("backup", "/backup$configPath/data")
                    .put("relative", "myconfig/x")

            val result = tokenizeConfigPath(input, configPath)!!

            result.get("backup").textValue() shouldBe "/backup$configPath/data"
            tokenizeConfigPath(input, "config")!!.get("relative").textValue() shouldBe "myconfig/x"
        }
    })
