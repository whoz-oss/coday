package io.whozoss.agentos.plugins.mcp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import io.modelcontextprotocol.spec.McpSchema.Tool
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations
import io.whozoss.agentos.sdk.tool.ToolEffect

class McpToolEffectSpec :
    StringSpec({
        fun annotations(
            readOnly: Boolean? = null,
            destructive: Boolean? = null,
            openWorld: Boolean? = null,
        ): ToolAnnotations =
            ToolAnnotations
                .builder()
                .readOnlyHint(readOnly)
                .destructiveHint(destructive)
                .openWorldHint(openWorld)
                .build()

        fun tool(annotations: ToolAnnotations?): McpTool =
            McpTool(Tool.builder().name("t").annotations(annotations).build(), mockk(), "SRV")

        "a tool without annotations is UNKNOWN, which every policy treats as a write" {
            tool(null).getEffect() shouldBe ToolEffect.UNKNOWN
            tool(null).externalContent shouldBe false
            tool(annotations()).getEffect() shouldBe ToolEffect.UNKNOWN
        }

        "readOnlyHint is a READ" {
            tool(annotations(readOnly = true)).getEffect() shouldBe ToolEffect.READ
        }

        "destructiveHint is a DELETE" {
            tool(annotations(destructive = true)).getEffect() shouldBe ToolEffect.DELETE
        }

        "openWorldHint without readOnlyHint is OUTBOUND" {
            tool(annotations(openWorld = true)).getEffect() shouldBe ToolEffect.OUTBOUND
            tool(annotations(openWorld = true, readOnly = false)).getEffect() shouldBe ToolEffect.OUTBOUND
        }

        "readOnlyHint wins over the other hints" {
            tool(annotations(readOnly = true, openWorld = true)).getEffect() shouldBe ToolEffect.READ
            tool(annotations(readOnly = true, destructive = true)).getEffect() shouldBe ToolEffect.READ
        }

        "an explicit false is not a declaration" {
            tool(annotations(readOnly = false, destructive = false, openWorld = false)).getEffect() shouldBe ToolEffect.UNKNOWN
        }

        "openWorldHint marks the content as external, whatever the effect" {
            tool(annotations(openWorld = true)).externalContent shouldBe true
            tool(annotations(readOnly = true, openWorld = true)).externalContent shouldBe true
            tool(annotations(readOnly = true)).externalContent shouldBe false
            tool(annotations(openWorld = false)).externalContent shouldBe false
        }
    })
