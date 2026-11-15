package io.whozoss.durable.tracker

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlin.test.Test
import kotlin.test.assertEquals

class AdfTextTest {
    private val mapper = jacksonObjectMapper()

    private fun adf(text: String): JsonNode = mapper.valueToTree(AdfText.document(text))

    private fun expected(json: String): JsonNode = mapper.readTree(json)

    @Test
    fun `a blank line separates paragraphs, the lines of a paragraph are joined by hard breaks`() {
        assertEquals(
            expected(
                """{"type":"doc","version":1,"content":[
                  {"type":"paragraph","content":[{"type":"text","text":"Hello"},{"type":"hardBreak"},{"type":"text","text":"world"}]},
                  {"type":"paragraph","content":[{"type":"text","text":"second"}]}]}""",
            ),
            adf("Hello\nworld\n\n\nsecond\n"),
        )
    }

    @Test
    fun `a fenced block becomes a codeBlock that keeps its blank lines and indentation, the fence language is dropped`() {
        assertEquals(
            expected(
                """{"type":"doc","version":1,"content":[
                  {"type":"paragraph","content":[{"type":"text","text":"before"}]},
                  {"type":"codeBlock","content":[{"type":"text","text":"val a = 1\n\n    val b = 2"}]},
                  {"type":"paragraph","content":[{"type":"text","text":"after"}]}]}""",
            ),
            adf("before\n```kotlin\nval a = 1\n\n    val b = 2\n```\nafter"),
        )
    }

    @Test
    fun `a fence glued to the previous text still ends the paragraph, an unclosed fence runs to the end, an empty one has no content`() {
        val unclosed = adf("text\n```\nabc\ndef")
        assertEquals(listOf("paragraph", "codeBlock"), unclosed["content"].map { it["type"].asText() })
        assertEquals("abc\ndef", unclosed["content"][1]["content"][0]["text"].asText())

        val empty = adf("```\n```")
        assertEquals(expected("""{"type":"codeBlock"}"""), empty["content"].single())
    }

    @Test
    fun `an inline triple backtick stays text, nothing else is interpreted as structure`() {
        val inline = adf("use ```code``` inline\n<script>alert(1)</script>\n# not a heading\n- not a list")

        val paragraph = inline["content"].single()
        assertEquals("paragraph", paragraph["type"].asText())
        assertEquals(
            listOf("use ```code``` inline", "<script>alert(1)</script>", "# not a heading", "- not a list"),
            paragraph["content"].filter { it["type"].asText() == "text" }.map { it["text"].asText() },
        )
    }

    @Test
    fun `windows line endings are handled, an empty text still gives a valid document`() {
        val crlf = adf("a\r\nb\r\n\r\nc")
        assertEquals(2, crlf["content"].size())

        assertEquals(
            expected("""{"type":"doc","version":1,"content":[{"type":"paragraph","content":[]}]}"""),
            adf("  \n\n "),
        )
    }
}
