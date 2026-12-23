package io.whozoss.agentos.plugins.mcp

/**
 * The last lines a local MCP server wrote on its stderr, kept to explain a server that fails to start.
 *
 * The MCP SDK relays stderr at INFO by default, which ships the server's own words (paths, tokens, data) to the log
 * backend. [StdioMcpConnection] installs one of these as the SDK's stderr handler instead: every line is logged at
 * DEBUG only, and the tail is appended to the exception of a failed handshake, so the diagnosis still reaches whoever
 * reads that exception.
 *
 * Bounded twice: at most [maxLines] lines are kept (the oldest drops first) and each is cut to [maxLineChars].
 * Thread-safe: the SDK calls [add] from its stderr reader thread while another thread calls [lines].
 *
 * @property maxLines number of lines kept.
 * @property maxLineChars longest kept line; a longer one is cut and ends with an ellipsis.
 */
class StderrTail(
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxLineChars: Int = DEFAULT_MAX_LINE_CHARS,
) {
    private val buffer = ArrayDeque<String>(maxLines)

    init {
        require(maxLines >= 1) { "maxLines must be >= 1, was $maxLines" }
        require(maxLineChars >= 1) { "maxLineChars must be >= 1, was $maxLineChars" }
    }

    fun add(line: String) {
        val kept = if (line.length > maxLineChars) line.take(maxLineChars) + ELLIPSIS else line
        synchronized(buffer) {
            if (buffer.size == maxLines) buffer.removeFirst()
            buffer.addLast(kept)
        }
    }

    /** A copy of the kept lines, oldest first. */
    fun lines(): List<String> = synchronized(buffer) { buffer.toList() }

    /**
     * [message] followed by the kept lines, or [message] alone when the server wrote nothing. This text may carry the
     * server's own words: it belongs in an exception message, never in a log above DEBUG.
     */
    fun appendedTo(message: String): String =
        lines().let { kept ->
            if (kept.isEmpty()) {
                message
            } else {
                "$message\nServer stderr (last ${kept.size} line(s)):\n${kept.joinToString("\n") { "  $it" }}"
            }
        }

    companion object {
        const val DEFAULT_MAX_LINES = 20
        const val DEFAULT_MAX_LINE_CHARS = 500
        private const val ELLIPSIS = "..."
    }
}
