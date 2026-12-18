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
        if (logger == null || format == null || level == null || level.isGreaterOrEqual(Level.ERROR)) return FilterReply.NEUTRAL
        return if (KNOWN_NOISE.any { (name, prefix) -> logger.name == name && format.startsWith(prefix) }) {
            FilterReply.DENY
        } else {
            FilterReply.NEUTRAL
        }
    }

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
    }
}
