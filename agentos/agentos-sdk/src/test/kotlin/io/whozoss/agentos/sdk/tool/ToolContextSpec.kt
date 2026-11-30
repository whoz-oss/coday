package io.whozoss.agentos.sdk.tool

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import java.util.UUID

/** Tests for the case a [ToolContext] carries: the explicit run case id, else the case of its events. */
class ToolContextSpec :
    StringSpec({

        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()

        fun context(vararg events: WarnEvent) =
            ToolContext(
                namespaceId = namespaceId,
                userId = null,
                userExternalId = null,
                caseEvents = events.toList(),
            )

        fun event(caseId: UUID) = WarnEvent(namespaceId = namespaceId, caseId = caseId, message = "x")

        "caseId is the case of the case events" {
            context(event(caseId), event(caseId)).caseId shouldBe caseId
        }

        "caseId is null without case events" {
            context().caseId shouldBe null
        }

        "caseId follows the events across copy when no runCaseId is set" {
            val other = UUID.randomUUID()

            context(event(caseId)).copy(caseEvents = listOf(event(other))).caseId shouldBe other
        }

        "runCaseId wins when set, even without case events" {
            val context =
                ToolContext(
                    namespaceId = namespaceId,
                    userId = null,
                    userExternalId = null,
                    caseEvents = emptyList(),
                    runCaseId = caseId,
                )

            context.caseId shouldBe caseId
        }

        "runCaseId wins over the case of the events" {
            val other = UUID.randomUUID()

            context(event(other)).copy(runCaseId = caseId).caseId shouldBe caseId
        }
    })
