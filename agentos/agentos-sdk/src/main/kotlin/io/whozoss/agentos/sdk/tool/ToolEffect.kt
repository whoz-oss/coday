package io.whozoss.agentos.sdk.tool

/**
 * What one call of a [StandardTool] does to the world outside the conversation.
 *
 * A tool declares it through [StandardTool.getEffect]. The platform uses it, next to the tool's own
 * [ConfirmationMode] and what the run has read so far, to decide whether a call needs the user's confirmation.
 *
 * - [READ]: looks at something and changes nothing outside this case.
 * - [WRITE]: creates or changes something that outlives the turn (a file, a record, a setting).
 * - [OUTBOUND]: sends something to a person or a third-party system (a message, an invitation, an update of an
 *   external record). It reaches someone who is not in the conversation.
 * - [DELETE]: removes something.
 * - [UNKNOWN]: the tool does not say. Every policy treats it as [WRITE], see [assumed].
 *
 * The constants are ordered from the least to the most cautious reading of a tool that cannot be described
 * precisely; a tool picks the closest one and never [UNKNOWN] when it knows what it does.
 */
enum class ToolEffect {
    READ,
    WRITE,
    OUTBOUND,
    DELETE,
    UNKNOWN,
    ;

    /** What a policy must assume: a tool that does not declare its effect is treated as a write. */
    val assumed: ToolEffect get() = if (this == UNKNOWN) WRITE else this

    /** True when a call may change something: every effect but [READ], [UNKNOWN] included. */
    val mutates: Boolean get() = assumed != READ
}
