package io.whozoss.agentos.sdk.tool

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class ToolEffectSpec :
    StringSpec({
        "UNKNOWN is assumed to be a write, every other effect is itself" {
            ToolEffect.UNKNOWN.assumed shouldBe ToolEffect.WRITE
            listOf(ToolEffect.READ, ToolEffect.WRITE, ToolEffect.OUTBOUND, ToolEffect.DELETE).forEach {
                it.assumed shouldBe it
            }
        }

        "only READ does not mutate, UNKNOWN included" {
            ToolEffect.entries.filterNot { it.mutates } shouldBe listOf(ToolEffect.READ)
        }

        "a tool that declares nothing has the UNKNOWN effect and no external content" {
            val tool =
                object : StandardTool<Unit> {
                    override val name = "Plain"
                    override val description = ""
                    override val version = "1"
                    override val paramType: Class<Unit>? = null
                    override val inputSchema = "{}"

                    override suspend fun execute(
                        input: Unit?,
                        context: ToolContext,
                    ) = ToolExecutionResult.success("")
                }
            tool.getEffect() shouldBe ToolEffect.UNKNOWN
            tool.externalContent shouldBe false
        }
    })
