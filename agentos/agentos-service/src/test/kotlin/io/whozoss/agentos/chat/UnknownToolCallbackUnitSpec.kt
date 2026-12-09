package io.whozoss.agentos.chat

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.model.ToolContext
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions

class UnknownToolCallbackUnitSpec :
    StringSpec({
        fun response(vararg names: String) =
            ChatResponse(
                listOf(
                    Generation(
                        AssistantMessage
                            .builder()
                            .content("")
                            .toolCalls(names.mapIndexed { index, name -> AssistantMessage.ToolCall("call_$index", "function", name, "{}") })
                            .build(),
                    ),
                ),
            )

        fun prompt(toolContext: Map<String, Any> = emptyMap()) =
            Prompt(
                listOf(UserMessage("Open the PR")),
                ToolCallingChatOptions
                    .builder()
                    .internalToolExecutionEnabled(false)
                    .toolContext(toolContext)
                    .build(),
            )

        "without a handler, the model reads that the tool does not exist" {
            UnknownToolCallback("GH_PLACEHOLDER").call("{}", ToolContext(emptyMap())) shouldBe
                "Tool 'GH_PLACEHOLDER' does not exist. Call only the tools declared in this request, with their exact name."
            UnknownToolCallback("GH_PLACEHOLDER").call("{}") shouldBe UnknownToolCallback.message("GH_PLACEHOLDER")
        }

        "the message names the close declared tools when there are some" {
            UnknownToolCallback.message("FILES__readFile", listOf("repo__readFile", "docs__readFile")) shouldBe
                "Tool 'FILES__readFile' does not exist. Call only the tools declared in this request, with their exact " +
                "name. Declared tools with a close name: repo__readFile, docs__readFile."
        }

        "the handler of the tool context answers the call" {
            val calls = mutableListOf<Pair<String, String>>()
            val handler = UnknownToolHandler { toolName, toolInput, _ -> "handled".also { calls += toolName to toolInput } }
            val context = ToolContext(mapOf(UnknownToolCallback.HANDLER_KEY to handler))

            UnknownToolCallback("GH_PLACEHOLDER").call("""{"a":1}""", context) shouldBe "handled"
            calls shouldBe listOf("GH_PLACEHOLDER" to """{"a":1}""")
        }

        "a blank name, which Spring AI refuses in a definition, still gets a callback" {
            UnknownToolCallback("").toolDefinition.name() shouldBe "unknownTool"
            UnknownToolCallback("").call("{}") shouldBe UnknownToolCallback.message("")
        }

        "the tool calling manager answers a call to an undeclared tool instead of failing" {
            val result = agentToolCallingManager().executeToolCalls(prompt(), response("GH_PLACEHOLDER"))

            val toolResponses = result.conversationHistory().last().shouldBeInstanceOf<ToolResponseMessage>().responses
            toolResponses shouldHaveSize 1
            toolResponses.single().id() shouldBe "call_0"
            toolResponses.single().name() shouldBe "GH_PLACEHOLDER"
            toolResponses.single().responseData() shouldBe UnknownToolCallback.message("GH_PLACEHOLDER")
            result.returnDirect() shouldBe false
        }

        "the tool calling manager hands the call to the handler of the request" {
            val handler = UnknownToolHandler { toolName, _, _ -> "handled $toolName" }
            val result =
                agentToolCallingManager().executeToolCalls(
                    prompt(mapOf(UnknownToolCallback.HANDLER_KEY to handler)),
                    response("GH_PLACEHOLDER", "FILES__fetch"),
                )

            result.conversationHistory().last().shouldBeInstanceOf<ToolResponseMessage>().responses.map { it.responseData() } shouldBe
                listOf("handled GH_PLACEHOLDER", "handled FILES__fetch")
        }
    })
