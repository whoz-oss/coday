package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchSource
import org.springframework.stereotype.Component
import java.time.Instant

/** What a pasted URL offers: where it came from, the sources it proposes, what was left out and why it is listed. */
data class InspectResult(
    val origin: WatchOrigin,
    val sources: List<WatchSource>,
    val ignored: List<String> = emptyList(),
)

/** One read of a source up to [Instant] `until`. */
data class GatherPage(
    val candidates: List<Candidate>,
    val truncated: Boolean,
    /** New cursor of the source, opaque for the engine; stored once the candidates are checkpointed. */
    val nextCursor: String?,
    /** Source entirely read (finite sources): a FINITE watch may end. Not used yet. */
    val exhausted: Boolean = false,
    /** Known items that are no longer in the source (ticket reassigned or closed). Not used yet. */
    val gone: List<String> = emptyList(),
    /** Start of the window actually read, when the source is time-windowed (the sweep reports the earliest). */
    val windowFrom: Instant? = null,
    /**
     * The candidates are the whole current content of the source (not truncated, not a time window): the sweep
     * then computes `gone` itself, as the known open items of this source missing from them (Jira).
     */
    val snapshot: Boolean = false,
    /**
     * Things the sweep must say but that do not fail it (an item that could not be read this time and was kept as it was). Shown in the
     * note of the GATHER phase: a source never swallows a problem silently.
     */
    val warnings: List<String> = emptyList(),
)

/**
 * An option of a source kind, shown as a field of the cockpit's watch form (stored in [WatchSource.config]).
 * [type]: `boolean`, `string` or `choice` (then [choices] lists the accepted values).
 */
data class SourceOption(
    val key: String,
    val label: String,
    val type: String = "boolean",
    val default: Any? = null,
    val choices: List<String> = emptyList(),
)

/** A source kind, pluggable into the engine: the engine never talks to Datadog, Jira... directly. */
interface SourceAdapter {
    val kind: SourceKind

    /** Name of the kind in the cockpit. */
    val label: String get() = kind.name

    /** What to paste when inspecting (placeholder of the cockpit's field). */
    val inspectHint: String get() = ""

    /** Per-source options of the kind (`WatchSource.config`). */
    val options: List<SourceOption> get() = emptyList()

    /** Sample pastes shown by the cockpit, to tell what this kind understands. */
    val examples: List<String> get() = emptyList()

    /**
     * Tried first when detecting what a pasted address is, the highest first (ties keep the [SourceKind] order). An adapter
     * that recognises a HOST exactly (GitHub) has a higher one than those that recognise paths and query languages anywhere
     * (Jira reads any `/issues` path as its own).
     */
    val detectionPriority: Int get() = 0

    /**
     * True when the pasted text is unambiguously this kind's (its URL, its id, its query language). Pure: no I/O, no
     * exception; false when in doubt, so that kinds can be tried in turn by [SourceAdapters.detect].
     */
    fun recognizes(input: String): Boolean = false

    /** URL pasted in the cockpit → sources proposed (widgets, filters, sections). */
    fun inspect(namespaceId: String, owner: String?, url: String): InspectResult

    /** Reads the source from its cursor. */
    fun gather(watch: Watch, source: WatchSource, until: Instant): GatherPage

    /** Deep link for a candidate (Log Explorer, ticket, case, workflow). */
    fun link(source: WatchSource, candidate: Candidate): String?

    /**
     * Checks a source about to be stored (options of the kind, query): throws [IllegalArgumentException] with a message that
     * says what to fix. No I/O. The default accepts everything (Datadog, Jira keep their behaviour).
     */
    fun validate(source: WatchSource) {}

    /**
     * Checks, WITH I/O, that [watch] as it is about to be stored or started may read its sources: an authorization or an existence the adapter owns
     * (Factory executions: which workstreams the owner may read). Throws [ForbiddenException] or [IllegalArgumentException] with what to fix. The default
     * checks nothing.
     */
    fun verify(watch: Watch) {}
}

/** A watch source whose kind has no adapter (yet): the sweep fails with this message, the service keeps running. */
class UnsupportedSourceKindException(val kind: SourceKind) :
    IllegalArgumentException("No adapter for source kind $kind: this kind cannot be swept yet")

/** The adapters by [SourceKind]. */
@Component
class SourceAdapters(adapters: List<SourceAdapter>) {
    private val byKind = adapters.associateBy { it.kind }

    fun find(kind: SourceKind): SourceAdapter? = byKind[kind]

    /** The kinds that can be swept, in [SourceKind] order. */
    fun all(): List<SourceAdapter> = byKind.values.sortedBy { it.kind.ordinal }

    fun require(kind: SourceKind): SourceAdapter = byKind[kind] ?: throw UnsupportedSourceKindException(kind)

    /** The first adapter ([detectionPriority] then [all] order) that [SourceAdapter.recognizes] the pasted text, or null. */
    fun detect(input: String): SourceAdapter? {
        val text = input.trim()
        return all().sortedByDescending { it.detectionPriority }.firstOrNull { it.recognizes(text) }
    }

    /** The adapter to read [input] with: the explicit [kind] when given, else the detected one, else a clear refusal. */
    fun resolve(kind: SourceKind?, input: String): SourceAdapter =
        kind?.let { require(it) }
            ?: detect(input)
            ?: throw IllegalArgumentException(
                "Unrecognised address: paste " + all().joinToString("; ") { it.inspectHint },
            )
}
