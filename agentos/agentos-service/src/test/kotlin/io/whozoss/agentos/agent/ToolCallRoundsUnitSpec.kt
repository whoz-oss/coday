package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.springframework.ai.chat.messages.AssistantMessage

class ToolCallRoundsUnitSpec :
    StringSpec({
        fun call(
            id: String,
            name: String = "shell__run",
            args: String = "{}",
        ) = AssistantMessage.ToolCall(id, "function", name, args)

        /** One model response requesting [calls]. */
        fun responseOf(
            text: String,
            vararg calls: AssistantMessage.ToolCall,
        ): AssistantMessage = AssistantMessage.builder().content(text).toolCalls(calls.toList()).build()

        "the calls of one response share a round, and only the first carries the response's text" {
            val rounds = ToolCallRounds()
            val response =
                responseOf("Let me look.", call("toolu_a", args = """{"n":1}"""), call("toolu_b", args = """{"n":2}"""))

            val first = rounds.roundOf(response, "shell__run", """{"n":1}""").shouldNotBeNull()
            val second = rounds.roundOf(response, "shell__run", """{"n":2}""").shouldNotBeNull()

            second.id shouldBe first.id
            first.text shouldBe "Let me look."
            second.text.shouldBeNull()
            first.providerCallId shouldBe "toolu_a"
            second.providerCallId shouldBe "toolu_b"
        }

        "a new response starts a new round" {
            val rounds = ToolCallRounds()
            val first = rounds.roundOf(responseOf("", call("toolu_a")), "shell__run", "{}").shouldNotBeNull()
            val next = rounds.roundOf(responseOf("", call("toolu_b")), "shell__run", "{}").shouldNotBeNull()

            next.id shouldNotBe first.id
            next.providerCallId shouldBe "toolu_b"
        }

        "a response without text gives no text" {
            ToolCallRounds().roundOf(responseOf("", call("toolu_a")), "shell__run", "{}")?.text.shouldBeNull()
        }

        "calls are matched by name and arguments, so a skipped call does not shift the others" {
            val rounds = ToolCallRounds()
            val response =
                responseOf(
                    "",
                    call("toolu_unknown", name = "missing__tool"),
                    call("toolu_read", name = "repo__readFile", args = """{"filePath":"a"}"""),
                    call("toolu_run", args = """{"parameters":"ls"}"""),
                )

            rounds.roundOf(response, "shell__run", """{"parameters":"ls"}""")?.providerCallId shouldBe "toolu_run"
            rounds.roundOf(response, "repo__readFile", """{"filePath":"a"}""")?.providerCallId shouldBe "toolu_read"
        }

        "a call whose arguments were rewritten is still matched by name" {
            val rounds = ToolCallRounds()
            val response = responseOf("", call("toolu_a", args = """{ "n": 1 }"""))

            rounds.roundOf(response, "shell__run", """{"n":1}""")?.providerCallId shouldBe "toolu_a"
        }

        "without the response there is no round" {
            ToolCallRounds().roundOf(null, "shell__run", "{}").shouldBeNull()
        }

        "the requested calls are counted, whether or not the response is known" {
            val rounds = ToolCallRounds()
            rounds.requestedCalls shouldBe 0

            rounds.callRequested()
            rounds.callRequested()

            rounds.requestedCalls shouldBe 2
        }

        "the current response is the one exposed on this thread, and only while it is" {
            val response = responseOf("", call("toolu_a"))

            ToolCallRounds.currentResponse().shouldBeNull()
            ToolCallRounds.withResponse(response) { ToolCallRounds.currentResponse() } shouldBe response
            ToolCallRounds.currentResponse().shouldBeNull()
        }
    })
