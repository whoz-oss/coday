package io.whozoss.durable.tracker

/**
 * Plain text to Atlassian Document Format (what Jira Cloud REST v3 wants for a description or a comment).
 * Deliberately small and safe: a blank line ends a paragraph, the lines of a paragraph are joined by hard breaks, a
 * ``` fenced block becomes a `codeBlock` (an unclosed fence runs to the end of the text, a fence opened and closed on
 * one line stays text). No other markup is interpreted: whatever the text holds is sent as text, never as structure.
 */
object AdfText {
    fun document(text: String): Map<String, Any?> =
        linkedMapOf("type" to "doc", "version" to 1, "content" to blocks(text))

    private fun blocks(text: String): List<Map<String, Any?>> {
        val blocks = mutableListOf<Map<String, Any?>>()
        val paragraph = mutableListOf<String>()
        val code = mutableListOf<String>()
        var inCode = false

        fun flushParagraph() {
            if (paragraph.isNotEmpty()) {
                blocks += paragraphOf(paragraph.toList())
                paragraph.clear()
            }
        }

        for (raw in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            val trimmed = raw.trim()
            when {
                inCode && trimmed == FENCE -> {
                    blocks += codeBlockOf(code.toList())
                    code.clear()
                    inCode = false
                }
                inCode -> code += raw
                opensFence(trimmed) -> {
                    flushParagraph()
                    inCode = true
                }
                trimmed.isEmpty() -> flushParagraph()
                else -> paragraph += raw.trimEnd()
            }
        }
        if (inCode) blocks += codeBlockOf(code.toList())
        flushParagraph()
        if (blocks.isEmpty()) blocks += linkedMapOf<String, Any?>("type" to "paragraph", "content" to emptyList<Any?>())
        return blocks
    }

    /** A line starting with ``` and not closing it again on the same line (inline ```code``` stays text). */
    private fun opensFence(trimmed: String): Boolean = trimmed.startsWith(FENCE) && !trimmed.drop(FENCE.length).contains(FENCE)

    private fun paragraphOf(lines: List<String>): Map<String, Any?> =
        linkedMapOf(
            "type" to "paragraph",
            "content" to lines.flatMapIndexed { i, line ->
                if (i == 0) listOf(textOf(line)) else listOf(linkedMapOf<String, Any?>("type" to "hardBreak"), textOf(line))
            },
        )

    private fun codeBlockOf(lines: List<String>): Map<String, Any?> {
        val text = lines.joinToString("\n")
        val block = linkedMapOf<String, Any?>("type" to "codeBlock")
        if (text.isNotBlank()) block["content"] = listOf(textOf(text))
        return block
    }

    private fun textOf(text: String): Map<String, Any?> = linkedMapOf("type" to "text", "text" to text)

    private const val FENCE = "```"
}
