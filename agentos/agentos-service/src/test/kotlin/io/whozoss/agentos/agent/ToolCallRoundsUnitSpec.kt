package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ToolContext as SpringToolContext

class ToolCallRoundsUnitSpec :
    StringSpec({
        fun call(
            id: String,
            name: String = "shell__run",
            args: String = "{}",
        ) = AssistantMessage.ToolCall(id, "function", name, args)

        /** The tool context Spring AI builds for the calls of one model response. */
        fun contextOf(
            text: String,
            vararg calls: AssistantMessage.ToolCall,
        ) = SpringToolContext(
            mapOf(
                SpringToolContext.TOOL_CALL_HISTORY to
                    listOf(
                        UserMessage("go"),
                        AssistantMessage.builder().content(text).toolCalls(calls.toList()).build(),
                    ),
            ),
        )

        "the calls of one response share a round, and only the first carries the response's text" {
            val rounds = ToolCallRounds()
            val context =
                contextOf("Let me look.", call("toolu_a", args = """{"n":1}"""), call("toolu_b", args = """{"n":2}"""))

            val first = rounds.roundOf(context, "shell__run", """{"n":1}""").shouldNotBeNull()
            val second = rounds.roundOf(context, "shell__run", """{"n":2}""").shouldNotBeNull()

            second.id shouldBe first.id
            first.text shouldBe "Let me look."
            second.text.shouldBeNull()
            first.providerCallId shouldBe "toolu_a"
            second.providerCallId shouldBe "toolu_b"
        }

        "a new response starts a new round" {
            val rounds = ToolCallRounds()
            val first = rounds.roundOf(contextOf("", call("toolu_a")), "shell__run", "{}").shouldNotBeNull()
            val next = rounds.roundOf(contextOf("", call("toolu_b")), "shell__run", "{}").shouldNotBeNull()

            next.id shouldNotBe first.id
            next.providerCallId shouldBe "toolu_b"
        }

        "a response without text gives no text" {
            ToolCallRounds().roundOf(contextOf("", call("toolu_a")), "shell__run", "{}")?.text.shouldBeNull()
        }

        "calls are matched by name and arguments, so a skipped call does not shift the others" {
            val rounds = ToolCallRounds()
            val context =
                contextOf(
                    "",
                    call("toolu_unknown", name = "missing__tool"),
                    call("toolu_read", name = "repo__readFile", args = """{"filePath":"a"}"""),
                    call("toolu_run", args = """{"parameters":"ls"}"""),
                )

            rounds.roundOf(context, "shell__run", """{"parameters":"ls"}""")?.providerCallId shouldBe "toolu_run"
            rounds.roundOf(context, "repo__readFile", """{"filePath":"a"}""")?.providerCallId shouldBe "toolu_read"
        }

        "a call whose arguments were rewritten is still matched by name" {
            val rounds = ToolCallRounds()
            val context = contextOf("", call("toolu_a", args = """{ "n": 1 }"""))

            rounds.roundOf(context, "shell__run", """{"n":1}""")?.providerCallId shouldBe "toolu_a"
        }

        "without the response in the tool context there is no round" {
            val rounds = ToolCallRounds()

            rounds.roundOf(null, "shell__run", "{}").shouldBeNull()
            rounds.roundOf(SpringToolContext(emptyMap()), "shell__run", "{}").shouldBeNull()
        }
    })
