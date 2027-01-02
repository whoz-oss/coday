package io.whozoss.agentos.toolPolicy

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.ConfirmationMode
import io.whozoss.agentos.sdk.tool.ToolEffect
import java.util.UUID

class ConfirmationPolicySpec :
    StringSpec({
        val clean = RunTaint.CLEAN
        val tainted = RunTaint.CLEAN.after("WEB__get")

        fun decide(
            mode: ConfirmationMode,
            effect: ToolEffect,
            run: RunTaint,
            settings: ConfirmationSettings = ConfirmationSettings(),
        ): ToolCallDecision = ConfirmationPolicy(settings).decide(ToolCall("T__t", mode, effect), run)

        fun confirm(
            mode: ConfirmationMode,
            reason: ConfirmReason,
        ) = ToolCallDecision.Confirm(mode, reason)

        "truth table with the platform defaults" {
            val none = ConfirmationMode.NONE
            val infer = ConfirmationMode.INFER
            val every = ConfirmationMode.EVERY_TIME
            val always = ConfirmationMode.EVERY_TIME

            // mode, effect, tainted -> expected
            val table: List<Triple<Pair<ConfirmationMode, ToolEffect>, RunTaint, ToolCallDecision>> =
                listOf(
                    Triple(none to ToolEffect.READ, clean, ToolCallDecision.Allow),
                    Triple(none to ToolEffect.READ, tainted, ToolCallDecision.Allow),
                    Triple(none to ToolEffect.WRITE, clean, ToolCallDecision.Allow),
                    Triple(none to ToolEffect.WRITE, tainted, confirm(always, ConfirmReason.EXTERNAL_CONTENT)),
                    Triple(none to ToolEffect.DELETE, clean, ToolCallDecision.Allow),
                    Triple(none to ToolEffect.DELETE, tainted, confirm(always, ConfirmReason.EXTERNAL_CONTENT)),
                    Triple(none to ToolEffect.UNKNOWN, clean, ToolCallDecision.Allow),
                    Triple(none to ToolEffect.UNKNOWN, tainted, confirm(always, ConfirmReason.EXTERNAL_CONTENT)),
                    Triple(none to ToolEffect.OUTBOUND, clean, confirm(always, ConfirmReason.OUTBOUND)),
                    Triple(none to ToolEffect.OUTBOUND, tainted, confirm(always, ConfirmReason.OUTBOUND)),
                    Triple(infer to ToolEffect.READ, clean, confirm(infer, ConfirmReason.TOOL_REQUIRES)),
                    Triple(infer to ToolEffect.READ, tainted, confirm(infer, ConfirmReason.TOOL_REQUIRES)),
                    Triple(infer to ToolEffect.WRITE, clean, confirm(infer, ConfirmReason.TOOL_REQUIRES)),
                    Triple(infer to ToolEffect.WRITE, tainted, confirm(always, ConfirmReason.EXTERNAL_CONTENT)),
                    Triple(infer to ToolEffect.OUTBOUND, clean, confirm(always, ConfirmReason.OUTBOUND)),
                    Triple(every to ToolEffect.READ, clean, confirm(every, ConfirmReason.TOOL_REQUIRES)),
                    Triple(every to ToolEffect.READ, tainted, confirm(every, ConfirmReason.TOOL_REQUIRES)),
                    Triple(every to ToolEffect.WRITE, clean, confirm(every, ConfirmReason.TOOL_REQUIRES)),
                    Triple(every to ToolEffect.WRITE, tainted, confirm(every, ConfirmReason.TOOL_REQUIRES)),
                    Triple(every to ToolEffect.DELETE, clean, confirm(every, ConfirmReason.TOOL_REQUIRES)),
                    Triple(every to ToolEffect.OUTBOUND, clean, confirm(always, ConfirmReason.OUTBOUND)),
                )
            table.forEach { (call, run, expected) ->
                decide(call.first, call.second, run) shouldBe expected
            }
        }

        "UNKNOWN is decided like WRITE for every mode and taint" {
            for (mode in ConfirmationMode.entries) {
                for (run in listOf(clean, tainted)) {
                    decide(mode, ToolEffect.UNKNOWN, run) shouldBe decide(mode, ToolEffect.WRITE, run)
                }
            }
        }

        "with afterExternalRead off a tainted write runs" {
            val off = ConfirmationSettings(afterExternalRead = false)
            decide(ConfirmationMode.NONE, ToolEffect.WRITE, tainted, off) shouldBe ToolCallDecision.Allow
            decide(ConfirmationMode.NONE, ToolEffect.UNKNOWN, tainted, off) shouldBe ToolCallDecision.Allow
            decide(ConfirmationMode.EVERY_TIME, ToolEffect.WRITE, tainted, off) shouldBe
                confirm(ConfirmationMode.EVERY_TIME, ConfirmReason.TOOL_REQUIRES)
        }

        "with outboundAlways off an outbound call follows the other rules" {
            val off = ConfirmationSettings(outboundAlways = false)
            decide(ConfirmationMode.NONE, ToolEffect.OUTBOUND, clean, off) shouldBe ToolCallDecision.Allow
            decide(ConfirmationMode.NONE, ToolEffect.OUTBOUND, tainted, off) shouldBe
                confirm(ConfirmationMode.EVERY_TIME, ConfirmReason.EXTERNAL_CONTENT)
            decide(ConfirmationMode.INFER, ToolEffect.OUTBOUND, clean, off) shouldBe
                confirm(ConfirmationMode.INFER, ConfirmReason.TOOL_REQUIRES)
        }

        "a rule never lowers the mode the tool declared" {
            for (effect in ToolEffect.entries) {
                for (run in listOf(clean, tainted)) {
                    for (settings in listOf(ConfirmationSettings(), ConfirmationSettings(false, false))) {
                        val decision = decide(ConfirmationMode.EVERY_TIME, effect, run, settings)
                        (decision is ToolCallDecision.Confirm && decision.mode == ConfirmationMode.EVERY_TIME) shouldBe true
                    }
                }
            }
        }

        "a namespace can tighten the platform settings and never loosen them" {
            val platformOff = ConfirmationSettings(afterExternalRead = false, outboundAlways = false)
            val platformOn = ConfirmationSettings()
            val loosening = ConfirmationSettings(afterExternalRead = false, outboundAlways = false)
            val tightening = ConfirmationSettings(afterExternalRead = true, outboundAlways = true)

            platformOn.tightenedBy(loosening) shouldBe platformOn
            platformOn.tightenedBy(null) shouldBe platformOn
            platformOff.tightenedBy(tightening) shouldBe tightening
            platformOff.tightenedBy(ConfirmationSettings(afterExternalRead = true, outboundAlways = false)) shouldBe
                ConfirmationSettings(afterExternalRead = true, outboundAlways = false)

            val policy = ConfirmationPolicy(platformOff).tightenedBy(tightening)
            policy.decide(ToolCall("T__t", ConfirmationMode.NONE, ToolEffect.OUTBOUND), clean) shouldBe
                confirm(ConfirmationMode.EVERY_TIME, ConfirmReason.OUTBOUND)
            ConfirmationPolicy(platformOn).tightenedBy(loosening)
                .decide(ToolCall("T__t", ConfirmationMode.NONE, ToolEffect.OUTBOUND), clean) shouldBe
                confirm(ConfirmationMode.EVERY_TIME, ConfirmReason.OUTBOUND)
        }

        "the properties give the safe settings by default" {
            val config = ToolsConfigProperties()
            config.untrustedEnvelope.enabled shouldBe true
            config.confirmationSettings() shouldBe ConfirmationSettings(afterExternalRead = true, outboundAlways = true)
            config.confirmation.simpleAgentWithoutConfirmation shouldBe false
            config.recipients.requireAllowlist shouldBe true
            config.calendar.notifyAttendeesByDefault shouldBe false
            val recipient = config.recipientPolicy(listOf("corp.com"))
            recipient.requireAllowlist shouldBe true
            recipient.notifyAttendeesByDefault shouldBe false
        }

        // ---- RunTaint ----

        val ns = UUID.randomUUID()
        val case = UUID.randomUUID()

        fun user(text: String = "go") =
            MessageEvent(
                namespaceId = ns,
                caseId = case,
                actor = Actor("u", "User", ActorRole.USER),
                content = listOf(MessageContent.Text(text)),
            )

        fun passiveUser() = user("just chatting").copy(startsAgentTurn = false)

        fun toolResponse(
            tool: String,
            success: Boolean = true,
            marked: Boolean = false,
        ) = ToolResponseEvent(
            namespaceId = ns,
            caseId = case,
            toolRequestId = UUID.randomUUID().toString(),
            toolName = tool,
            output = MessageContent.Text("out"),
            success = success,
            toolMetadata = RunTaint.markedMetadata(emptyMap(), marked),
        )

        val external = { name: String -> name == "WEB__get" }

        "a clean history gives a clean run" {
            RunTaint.rebuild(emptyList(), external).tainted shouldBe false
            RunTaint.rebuild(listOf(user()), external).tainted shouldBe false
        }

        "a successful external read of the turn taints it, and names its source" {
            val run = RunTaint.rebuild(listOf(user(), toolResponse("WEB__get")), external)
            run.tainted shouldBe true
            run.source shouldBe "WEB__get"
        }

        "a failed external read does not taint" {
            RunTaint.rebuild(listOf(user(), toolResponse("WEB__get", success = false)), external).tainted shouldBe false
        }

        "a read by a tool that is not external does not taint" {
            RunTaint.rebuild(listOf(user(), toolResponse("FILES__read")), external).tainted shouldBe false
        }

        "the mark on the event taints even when the tool is no longer known, so a restart rebuilds it" {
            val events: List<CaseEvent> = listOf(user(), toolResponse("GONE__tool", marked = true))
            RunTaint.rebuild(events).tainted shouldBe true
            RunTaint.rebuild(events) { false }.tainted shouldBe true
        }

        "an external read of an earlier turn does not taint the next one" {
            val events = listOf(user("first"), toolResponse("WEB__get", marked = true), user("second"))
            RunTaint.rebuild(events, external).tainted shouldBe false
        }

        "a passive message of a team discussion does not start a new turn" {
            val events = listOf(user(), toolResponse("WEB__get", marked = true), passiveUser())
            RunTaint.rebuild(events, external).tainted shouldBe true
        }

        "the reply that answers a pending confirmation stays in the turn that asked" {
            val pendingId = UUID.randomUUID()
            val pending =
                PendingConfirmationEvent(
                    metadata = EntityMetadata(id = pendingId),
                    namespaceId = ns,
                    caseId = case,
                    toolRequestId = "r",
                    toolName = "T__t",
                    inputJson = "{}",
                )
            val resolved =
                ConfirmationResolvedEvent(
                    namespaceId = ns,
                    caseId = case,
                    pendingEventId = pendingId,
                    confirmed = true,
                    resultText = "ok",
                )
            val waiting = listOf(user(), toolResponse("WEB__get", marked = true), pending, user("yes"))
            RunTaint.rebuild(waiting, external).tainted shouldBe true
            // Once resolved, the next message starts a new turn.
            RunTaint.rebuild(waiting + resolved + user("next"), external).tainted shouldBe false
        }

        "taint is a pure function of the events: the same events give the same answer" {
            val events = listOf(user(), toolResponse("WEB__get", marked = true))
            RunTaint.rebuild(events, external).source shouldBe RunTaint.rebuild(events.toList(), external).source
        }
    })
