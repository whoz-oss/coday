package io.whozoss.agentos.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.spi.FilterReply
import org.slf4j.Marker

/**
 * Drops a few library messages that repeat on every write, model call or query and carry nothing to act on, and
 * only those: every other line of the same loggers, at any level, still goes through. Silencing a whole logger would
 * hide its unrelated warnings with them (the PR review of WZ-36531).
 *
 * Each entry is a logger name and the start of the message, matched on the raw message (before argument
 * substitution). Installed by logback-spring.xml for every profile.
 *
 * Two lists, with different reasons to drop:
 * - [KNOWN_NOISE]: harmless repetition. Never applied to an ERROR, so a real failure of the same logger stays visible.
 * - [CONTENT_LEAKS]: lines that print content of an external server. Applied at every level, ERROR included, since
 *   privacy is the reason and the level does not change it (see "Log volume" in `AGENTOS.md`).
 */
class KnownNoiseTurboFilter : TurboFilter() {
    override fun decide(
        marker: Marker?,
        logger: ch.qos.logback.classic.Logger?,
        level: Level?,
        format: String?,
        params: Array<out Any?>?,
        t: Throwable?,
    ): FilterReply {
        if (logger == null || format == null || level == null) return FilterReply.NEUTRAL
        val noise = !level.isGreaterOrEqual(Level.ERROR) && matches(KNOWN_NOISE, logger.name, format)
        return if (noise || matches(CONTENT_LEAKS, logger.name, format)) FilterReply.DENY else FilterReply.NEUTRAL
    }

    private fun matches(
        entries: List<Pair<String, String>>,
        loggerName: String,
        format: String,
    ): Boolean = entries.any { (name, prefix) -> loggerName == name && format.startsWith(prefix) }

    companion object {
        /** Logger name to message start. Keep the reason next to each entry. */
        val KNOWN_NOISE: List<Pair<String, String>> =
            listOf(
                // Once per node type with an assigned id: AgentOS assigns its ids by design, versions are not used.
                "org.springframework.data.neo4j.core.mapping.DefaultNeo4jIsNewStrategy" to "Instances of class",
                // On every projection over a primitive return type (int, long, void): harmless metadata lookup.
                "org.springframework.data.projection.DefaultProjectionInformation\$PropertyDescriptorSource" to
                    "Couldn't read class metadata",
                // On every non-streaming call (case titles, summaries): streamUsage is set on the shared options
                // for the streaming calls, which need it for the usage records (UsageConfigProperties).
                "org.springframework.ai.openai.OpenAiChatModel" to "Removing streamOptions",
            )

        /**
         * Logger name to message start, for lines that print the raw stdout of an MCP server at ERROR. Keep the reason
         * next to each entry.
         *
         * DEBT: dropping the line also loses its stack trace, and with it the cause of a malformed server message. The
         * failure itself still surfaces, as the timeout of the call that was waiting for that message. Replace this
         * entry when the SDK lets us hide the payload (or when its logger can be wrapped), not by raising the level
         * of the whole logger, which would hide its other errors.
         */
        val CONTENT_LEAKS: List<Pair<String, String>> =
            listOf(
                "io.modelcontextprotocol.client.transport.StdioClientTransport" to
                    "Error processing inbound message for line:",
                "io.modelcontextprotocol.client.transport.StdioClientTransport" to
                    "Failed to enqueue inbound message:",
            )
    }
}
