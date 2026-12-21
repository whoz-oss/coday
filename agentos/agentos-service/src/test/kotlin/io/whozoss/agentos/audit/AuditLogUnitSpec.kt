package io.whozoss.agentos.audit

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.MDC

class AuditLogUnitSpec : StringSpec({
    "an event carries its fields in the logging context and in the message, and leaves nothing behind" {
        AuditCapture().use { capture ->
            AuditLog.record("connection.tool.call", "SUCCESS", mapOf("toolName" to "GW__drive_list", "namespaceId" to "ns-1", "skipped" to null))

            val event = capture.events.single()
            event.fields["event"] shouldBe "connection.tool.call"
            event.fields["outcome"] shouldBe "SUCCESS"
            event.fields["toolName"] shouldBe "GW__drive_list"
            event.fields.containsKey("skipped") shouldBe false
            event.message shouldContain "toolName=GW__drive_list"
            // The context of the caller is the one it had before: nothing of the event stays on the thread.
            MDC.get("event") shouldBe null
            MDC.get("toolName") shouldBe null
        }
    }
    "a key the case run already set is restored after the event, not removed" {
        AuditCapture().use { capture ->
            MDC.put("caseId", "the-case")
            try {
                AuditLog.record("connection.tool.call", "SUCCESS", mapOf("caseId" to "another"))

                capture.events.single().fields["caseId"] shouldBe "another"
                MDC.get("caseId") shouldBe "the-case"
            } finally {
                MDC.remove("caseId")
            }
        }
    }
    "a value cannot forge a second line or flood the log" {
        AuditCapture().use { capture ->
            AuditLog.record("connection.tool.call", "SUCCESS", mapOf("objectIds" to "fileId=a\nAUDIT event=forged outcome=SUCCESS", "integrationName" to "x".repeat(5000)))

            val event = capture.events.single()
            event.message shouldNotContain "\n"
            event.fields.getValue("objectIds") shouldNotContain "\n"
            (event.fields.getValue("integrationName").length <= 254) shouldBe true
        }
    }
})
