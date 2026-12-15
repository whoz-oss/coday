package io.whozoss.agentos.handoff

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain

class AgentCatalogRendererSpec :
    StringSpec({
        fun tool(
            name: String,
            vararg agents: ReachableAgent,
            usage: String = "does something with one of them",
        ) = object : AgentHandoffTool {
            override val name = name
            override val reachableAgents = agents.toList()
            override val catalogUsage = usage
        }

        "renders nothing when no tool reaches an agent" {
            AgentCatalogRenderer.buildBlock(emptyList(), "Main") shouldBe null
            AgentCatalogRenderer.buildBlock(listOf(tool("DELEGATE__delegate")), "Main") shouldBe null
        }

        "lists each agent on one line, sorted by name, with the integrations it declares" {
            val block =
                AgentCatalogRenderer.buildBlock(
                    listOf(
                        tool(
                            "DELEGATE__delegate",
                            ReachableAgent(
                                "searcher",
                                "Finds files.",
                                listOf(
                                    ReachableAgent.Integration("FILES", listOf("readFile", "searchFiles")),
                                    ReachableAgent.Integration("GIT", null),
                                    ReachableAgent.Integration("CASE_FILE_EXCHANGE", emptyList()),
                                ),
                            ),
                            ReachableAgent("Builder", "Builds the project."),
                            ReachableAgent("mute", null, listOf(ReachableAgent.Integration("QUERY_USER", null))),
                            ReachableAgent("blank", "   "),
                            usage = "runs one of them on a task in a sub-case and returns its report",
                        ),
                    ),
                    "Main",
                )

            block shouldBe
                """
                ## Available Agents

                Agents you can hand work to, with what each one does and the integrations it declares (integrations every agent gets are not listed).
                `DELEGATE__delegate` runs one of them on a task in a sub-case and returns its report.

                - blank
                - Builder: Builds the project.
                - mute (integrations: QUERY_USER)
                - searcher: Finds files. (integrations: FILES [readFile, searchFiles], GIT)
                """.trimIndent()
        }

        "keeps a description on one line, and cuts a long one after a whole word" {
            val long = "word ".repeat(AgentCatalogRenderer.MAX_DESCRIPTION_CHARS)
            val block =
                AgentCatalogRenderer.buildBlock(
                    listOf(
                        tool(
                            "DELEGATE__delegate",
                            ReachableAgent("multi", "First line.\n\n  Second   line."),
                            ReachableAgent("long", long),
                        ),
                    ),
                    "Main",
                )!!
            val lines = block.lines()
            lines.single { it.startsWith("- multi") } shouldBe "- multi: First line. Second line."
            val longLine = lines.single { it.startsWith("- long") }
            longLine shouldEndWith "word…"
            (longLine.length <= "- long: ".length + AgentCatalogRenderer.MAX_DESCRIPTION_CHARS + 1) shouldBe true
        }

        "never cuts a description with no space between the two halves of a character" {
            // An emoji straddles the limit: its high surrogate is the last char a cut at the limit would keep.
            val description = "x".repeat(AgentCatalogRenderer.MAX_DESCRIPTION_CHARS - 1) + "😀" + "y".repeat(10)
            val block =
                AgentCatalogRenderer.buildBlock(
                    listOf(tool("DELEGATE__delegate", ReachableAgent("emoji", description))),
                    "Main",
                )!!
            val line = block.lines().last()
            line shouldBe "- emoji: " + "x".repeat(AgentCatalogRenderer.MAX_DESCRIPTION_CHARS - 1) + "…"
            line.none { Character.isSurrogate(it) } shouldBe true
        }

        "marks the calling agent, which a delegation reaches as a fresh copy" {
            val block =
                AgentCatalogRenderer.buildBlock(
                    listOf(tool("DELEGATE__delegate", ReachableAgent("Main", "Does everything."))),
                    "Main",
                )!!
            block.lines().last() shouldBe "- Main (you): Does everything."
        }

        "lists an agent once for several tools, and names the tools of an agent only some of them reach" {
            val searcher = ReachableAgent("Searcher", "Finds files.")
            val reviewer = ReachableAgent("Reviewer", "Reviews changes.")
            val block =
                AgentCatalogRenderer.buildBlock(
                    listOf(
                        tool("ROUTER__redirect", searcher, usage = "hands this conversation over to one of them"),
                        tool("DELEGATE__delegate", searcher, reviewer, usage = "runs one of them on a task"),
                    ),
                    "Main",
                )!!
            val lines = block.lines()
            lines.filter { it.startsWith("`") } shouldBe
                listOf(
                    "`DELEGATE__delegate` runs one of them on a task.",
                    "`ROUTER__redirect` hands this conversation over to one of them.",
                )
            lines.filter { it.startsWith("- ") } shouldBe
                listOf(
                    "- Reviewer: Reviews changes. [only via DELEGATE__delegate]",
                    "- Searcher: Finds files.",
                )
        }

        "leaves out a tool that reaches no agent" {
            val block =
                AgentCatalogRenderer.buildBlock(
                    listOf(tool("ROUTER__redirect"), tool("DELEGATE__delegate", ReachableAgent("Searcher", null))),
                    "Main",
                )!!
            block shouldNotContain "ROUTER__redirect"
            block.lines().last() shouldBe "- Searcher"
        }
    })
