package io.whozoss.agentos.toolPolicy

import io.whozoss.agentos.sdk.tool.ConfirmationMode
import io.whozoss.agentos.sdk.tool.ToolEffect

/**
 * The confirmation rules that hold whatever a namespace decides.
 *
 * @property afterExternalRead a call whose effect changes something needs confirmation once the turn is tainted
 * @property outboundAlways a call whose effect is [ToolEffect.OUTBOUND] always needs confirmation
 */
data class ConfirmationSettings(
    val afterExternalRead: Boolean = true,
    val outboundAlways: Boolean = true,
) {
    /**
     * These settings with [other] applied on top: a rule that either side turns on stays on. A namespace can tighten
     * the platform settings and never loosen them.
     */
    fun tightenedBy(other: ConfirmationSettings?): ConfirmationSettings =
        ConfirmationSettings(
            afterExternalRead = afterExternalRead || other?.afterExternalRead == true,
            outboundAlways = outboundAlways || other?.outboundAlways == true,
        )
}

/**
 * Decides from the tool's own [ConfirmationMode], the [ToolEffect] of the call and what the turn has read:
 *
 * 1. an [ToolEffect.OUTBOUND] call asks for confirmation every time ([ConfirmationSettings.outboundAlways]);
 * 2. a call the tool asks to confirm every time does;
 * 3. a call that changes something asks every time once the run is tainted ([ConfirmationSettings.afterExternalRead]).
 *    [ToolEffect.UNKNOWN] counts as a write;
 * 4. a call the tool asks to confirm by inference does, as the tool says;
 * 5. any other call runs.
 *
 * A rule can only raise the mode the tool declared, never lower it: a tool that asks for confirmation keeps asking.
 */
class ConfirmationPolicy(
    private val settings: ConfirmationSettings = ConfirmationSettings(),
) : ToolCallPolicy {
    /** This policy with the settings of a namespace applied on top, see [ConfirmationSettings.tightenedBy]. */
    fun tightenedBy(namespace: ConfirmationSettings?): ConfirmationPolicy = ConfirmationPolicy(settings.tightenedBy(namespace))

    override fun decide(
        call: ToolCall,
        run: RunTaint,
    ): ToolCallDecision {
        val effect = call.effect.assumed
        val outbound = settings.outboundAlways && effect == ToolEffect.OUTBOUND
        val afterExternalRead = settings.afterExternalRead && run.tainted && effect.mutates
        return when {
            outbound -> ToolCallDecision.Confirm(ConfirmationMode.EVERY_TIME, ConfirmReason.OUTBOUND)
            call.confirmationMode == ConfirmationMode.EVERY_TIME ->
                ToolCallDecision.Confirm(ConfirmationMode.EVERY_TIME, ConfirmReason.TOOL_REQUIRES)
            afterExternalRead -> ToolCallDecision.Confirm(ConfirmationMode.EVERY_TIME, ConfirmReason.EXTERNAL_CONTENT)
            call.confirmationMode == ConfirmationMode.INFER ->
                ToolCallDecision.Confirm(ConfirmationMode.INFER, ConfirmReason.TOOL_REQUIRES)
            else -> ToolCallDecision.Allow
        }
    }
}
