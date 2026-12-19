package io.whozoss.durable.slack

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.domain.EvidenceSample
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.pipeline.Candidate
import io.whozoss.durable.pipeline.GatherPage
import io.whozoss.durable.pipeline.InspectResult
import io.whozoss.durable.pipeline.Scrubber
import io.whozoss.durable.pipeline.SourceAdapter
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.net.URI
import java.time.Instant

/**
 * A Slack channel where users post their feedback (docs/slack-feedback-design.md), **lot 1: read only**. One candidate per root message
 * (`slack:<channel>:<ts>`, a reply belongs to its root and is not an item), its text scrubbed before it is stored. Nothing is ever written,
 * neither in the channel nor in Jira, and the judge is not called: the items are only shown in the cockpit, to see the real volume and noise
 * before the triage (lot 2) is switched on. The kind is alert-only and its items are never critical, so no Slack alert either.
 *
 * What can be pasted: the channel's link (`https://<workspace>.slack.com/archives/C0123ABCD`, also with a message part
 * `/p1700000000000200`, or `https://app.slack.com/client/T…/C0123ABCD`), or `slack:C0123ABCD`. A channel name (#feedback) is not resolved:
 * Slack's "Copy link" gives the id.
 *
 * Cursor: the `ts` of the newest message read. The first sweep starts at the creation of the watch (older messages are history, never
 * treated). At most [MAX_MESSAGES] messages per sweep. Slack returns the newest first, so a burst larger than that is read backwards: the
 * cursor becomes a backfill `B:<oldest>:<latest>:<newest>`, the next sweeps read the window (oldest, latest) that is still unread, moving
 * `latest` down, and once it is empty the cursor is back to `<newest>` (what was posted meanwhile comes after). No message is skipped, none
 * is read twice. Bot messages (durable's own included) and system messages (joins, topic...) are skipped.
 */
@Component
class SlackChannelAdapter(private val slack: SlackReader) : SourceAdapter {
    override val kind = SourceKind.SLACK_CHANNEL
    override val label = "Slack channel (feedback)"
    override val inspectHint = "Slack channel: its link (https://<workspace>.slack.com/archives/C0123ABCD) or slack:C0123ABCD"
    override val examples = listOf("https://acme.slack.com/archives/C0123ABCD", "slack:C0123ABCD")
    override val detectionPriority = SLACK_PRIORITY

    override fun recognizes(input: String): Boolean = parse(input.trim()) != null

    override fun inspect(namespaceId: String, owner: String?, url: String): InspectResult {
        val input = url.trim()
        val channel = parse(input)
            ?: throw IllegalArgumentException("Not a Slack channel: paste its link (https://<workspace>.slack.com/archives/C0123ABCD) or slack:C0123ABCD")
        // A real read: a missing operation, grant, scope or invitation fails HERE with what to do.
        slack.history(namespaceId, owner, channel.id, null, 1, null)
        val source = WatchSource(
            id = "slack-${channel.id.lowercase()}",
            kind = kind,
            title = "Slack channel ${channel.id}",
            query = channel.id,
            config = channel.workspace?.let { mapOf(WORKSPACE to it) }.orEmpty(),
        )
        val link = input.takeIf { it.startsWith("https://", ignoreCase = true) }
        return InspectResult(WatchOrigin(kind, input, "Slack channel ${channel.id} (read only)", link), listOf(source))
    }

    override fun validate(source: WatchSource) {
        require(CHANNEL_ID.matches(source.query.trim())) { "A Slack channel id looks like C0123ABCD (got: ${source.query.take(40)})" }
        val unknown = source.config.keys - setOf(WORKSPACE)
        require(unknown.isEmpty()) {
            "Unknown option(s) for a Slack channel: ${unknown.joinToString()} (lot 1 reads the channel only: nothing to set)"
        }
        (source.config[WORKSPACE] as? String)?.let { require(WORKSPACE_HOST.matches(it)) { "workspace must be <name>.slack.com" } }
    }

    override fun gather(watch: Watch, source: WatchSource, until: Instant): GatherPage {
        val channel = source.query.trim()
        val backfill = source.cursor?.let { BACKFILL.matchEntire(it) }?.groupValues
        val oldest = backfill?.get(1) ?: source.cursor?.takeIf { TS.matches(it) } ?: tsOf(watch.createdAt)
        val latest = backfill?.get(2)
        val held = backfill?.get(3)
        val read = ArrayList<JsonNode>()
        var cursor: String? = null
        var more: Boolean
        do {
            val page = slack.history(watch.namespaceId, watch.owner, channel, oldest, PAGE, cursor, latest)
            read += page.messages
            cursor = page.nextCursor
            more = page.hasMore && cursor != null
        } while (more && read.size < MAX_MESSAGES)
        val truncated = more
        val roots = read.filter { isFeedback(it) }.distinctBy { it.path("ts").asText() }
        val stamps = read.mapNotNull { it.path("ts").asText().takeIf { ts -> TS.matches(ts) } }.sortedBy { BigDecimal(it) }
        val newest = held ?: stamps.lastOrNull()
        val nextCursor = when {
            truncated && stamps.isNotEmpty() -> "B:$oldest:${stamps.first()}:$newest"
            else -> newest ?: source.cursor
        }
        return GatherPage(
            candidates = roots.map { candidate(source, channel, it) },
            truncated = truncated,
            nextCursor = nextCursor,
            windowFrom = instantOf(oldest),
            warnings = if (truncated) {
                listOf("More than $MAX_MESSAGES new messages in $channel: the newest were read, the older ones at the next sweeps")
            } else {
                emptyList()
            },
        )
    }

    override fun link(source: WatchSource, candidate: Candidate): String? = candidate.attributes[URL] as? String

    private fun candidate(source: WatchSource, channel: String, message: JsonNode): Candidate {
        val ts = message.path("ts").asText()
        val at = instantOf(ts)
        val text = Scrubber.scrub(message.path("text").asText("")).trim()
        val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        val workspace = source.config[WORKSPACE] as? String
        return Candidate(
            fingerprint = "slack:$channel:$ts",
            sourceId = source.id,
            sourceKind = kind,
            title = firstLine.ifEmpty { "(message without text)" }.take(TITLE_MAX),
            count = 1,
            firstSeen = at,
            lastSeen = at,
            evidence = listOf(EvidenceSample(timestamp = at, service = null, status = null, message = text.take(EVIDENCE_MAX))),
            externalKey = "$channel/$ts",
            attributes = buildMap {
                put("channel", channel)
                put("ts", ts)
                // The Slack id of the author, never a name or an email.
                message.path("user").textValue()?.let { put("author", it) }
                put("replyCount", message.path("reply_count").asInt(0))
                message.path("latest_reply").textValue()?.let { put("latestReply", it) }
                put("edited", message.has("edited"))
                if (message.path("files").isArray && message.path("files").size() > 0) put("files", message.path("files").size())
                workspace?.let { put(URL, "https://$it/archives/$channel/p${ts.replace(".", "")}") }
            },
        )
    }

    /** A root message written by a person: no bot (durable's own messages included), no system message, no reply. */
    private fun isFeedback(message: JsonNode): Boolean {
        if (message.path("type").asText("message") != "message") return false
        if (message.hasNonNull("bot_id") || message.hasNonNull("app_id")) return false
        val subtype = message.path("subtype").textValue()
        if (subtype != null && subtype !in KEPT_SUBTYPES) return false
        val ts = message.path("ts").asText()
        val thread = message.path("thread_ts").textValue()
        return TS.matches(ts) && (thread == null || thread == ts) && message.hasNonNull("user")
    }

    data class ChannelRef(val id: String, val workspace: String?)

    companion object {
        const val WORKSPACE = "workspace"
        private const val URL = "url"
        const val MAX_MESSAGES = 200
        private const val PAGE = 100
        private const val TITLE_MAX = 120
        private const val EVIDENCE_MAX = 4000
        /** Above Jira and Datadog, which read paths and query languages anywhere: a Slack link is recognised by its host. */
        private const val SLACK_PRIORITY = 30
        private val CHANNEL_ID = Regex("^[CG][A-Z0-9]{6,20}$")
        private val TS = Regex("^\\d{9,11}\\.\\d{1,6}$")
        private val BACKFILL = Regex("^B:(\\d{9,11}\\.\\d{1,6}):(\\d{9,11}\\.\\d{1,6}):(\\d{9,11}\\.\\d{1,6})$")
        private val WORKSPACE_HOST = Regex("^[a-z0-9-]+\\.(?:enterprise\\.)?slack\\.com$")
        private val KEPT_SUBTYPES = setOf("file_share")
        private val PREFIXED = Regex("^slack:#?([CG][A-Z0-9]{6,20})$", RegexOption.IGNORE_CASE)

        /** The channel of a pasted link or `slack:` reference, or null. Pure. */
        fun parse(input: String): ChannelRef? {
            PREFIXED.matchEntire(input)?.let { return ChannelRef(it.groupValues[1].uppercase(), null) }
            val uri = runCatching { URI(input) }.getOrNull() ?: return null
            if (uri.scheme?.lowercase() != "https") return null
            val host = uri.host?.lowercase() ?: return null
            if (host != "app.slack.com" && !WORKSPACE_HOST.matches(host)) return null
            val parts = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
            val id = when {
                parts.firstOrNull() == "archives" -> parts.getOrNull(1)
                parts.firstOrNull() == "client" -> parts.getOrNull(2)
                else -> null
            } ?: return null
            if (!CHANNEL_ID.matches(id)) return null
            return ChannelRef(id, host.takeIf { it != "app.slack.com" })
        }

        /** A Slack `ts` for an instant (seconds, 6 decimals). */
        fun tsOf(at: Instant): String = "%d.%06d".format(at.epochSecond, at.nano / 1000)

        fun instantOf(ts: String): Instant {
            val value = BigDecimal(ts)
            val seconds = value.toLong()
            val micros = value.subtract(BigDecimal(seconds)).movePointRight(6).toLong()
            return Instant.ofEpochSecond(seconds, micros * 1000)
        }
    }
}
