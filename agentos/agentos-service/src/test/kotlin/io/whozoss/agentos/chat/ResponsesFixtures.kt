package io.whozoss.agentos.chat

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper

/** The streams of the Responses API recorded in `src/test/resources/openai-responses`, as text and as events. */
internal object ResponsesFixtures {
    private val mapper = ObjectMapper()

    /** The stream `name`.sse exactly as the provider sent it. */
    fun sse(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/openai-responses/$name.sse")) { "No fixture $name" }
            .use { it.readAllBytes().toString(Charsets.UTF_8) }

    /** The JSON of each `data:` line of [sse], in order. */
    fun events(sse: String): List<JsonNode> =
        sse
            .lineSequence()
            .filter { it.startsWith("data:") }
            .map { it.removePrefix("data:").trim() }
            .filter { it != "[DONE]" }
            .map { mapper.readTree(it) }
            .toList()

    /** The `response` the last event of the stream `name` carries: the body a blocking call would have received. */
    fun completedResponse(name: String): JsonNode = events(sse(name)).last().path("response")
}
