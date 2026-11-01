package io.whozoss.durable.pipeline

import io.whozoss.durable.datadog.LogEvent
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class FingerprinterTest {
    private fun event(message: String, service: String = "api", kind: String? = "NullPointerException", stack: String? = null, issue: String? = null) =
        LogEvent(
            id = "x", timestamp = Instant.EPOCH, service = service, status = "error", host = "h", message = message,
            errorKind = kind, errorMessage = message, errorStack = stack, issueId = issue,
        )

    @Test
    fun `variable parts do not change the fingerprint`() {
        val a = Fingerprinter.of(event("User 1234 not found for order 9f1c2a3b-0000-4000-8000-000000000001 at 2026-01-01T10:00:00Z"))
        val b = Fingerprinter.of(event("User 98 not found for order 11111111-2222-4333-8444-555555555555 at 2026-02-03T11:12:13Z"))
        assertEquals(a.value, b.value)
        assertEquals("User <n> not found for order <uuid> at <ts>", a.pattern)
    }

    @Test
    fun `service and error type are part of the identity`() {
        val base = Fingerprinter.of(event("boom"))
        assertNotEquals(base.value, Fingerprinter.of(event("boom", service = "billing")).value)
        assertNotEquals(base.value, Fingerprinter.of(event("boom", kind = "IllegalStateException")).value)
    }

    @Test
    fun `top application frames are kept without line numbers`() {
        val stack = """
            java.lang.NullPointerException: boom
                at com.acme.orders.OrderService.place(OrderService.kt:42)
                at com.acme.orders.OrderController.post(OrderController.kt:17)
                at org.springframework.web.servlet.FrameworkServlet.service(FrameworkServlet.java:900)
        """.trimIndent()
        assertEquals(
            listOf("com.acme.orders.OrderService.place", "com.acme.orders.OrderController.post"),
            Fingerprinter.topFrames(stack),
        )
        val moved = stack.replace("42", "57")
        assertEquals(Fingerprinter.of(event("boom", stack = stack)).value, Fingerprinter.of(event("boom", stack = moved)).value)
    }

    @Test
    fun `an Error Tracking issue id wins`() {
        assertEquals(
            Fingerprinter.of(event("one", issue = "ISSUE-1")).value,
            Fingerprinter.of(event("completely different", service = "other", issue = "ISSUE-1")).value,
        )
    }

    @Test
    fun `scrubber masks secrets and personal data`() {
        val scrubbed = Scrubber.scrub(
            "login failed for jane.doe@acme.com from 10.0.0.12 token=abcd1234efgh Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N card 4111 1111 1111 1111",
        )
        assertFalse("jane.doe" in scrubbed)
        assertFalse("10.0.0.12" in scrubbed)
        assertFalse("abcd1234efgh" in scrubbed)
        assertFalse("4111 1111" in scrubbed)
        assertTrue("<email>" in scrubbed && "<ip>" in scrubbed && "<secret>" in scrubbed)
    }
}
