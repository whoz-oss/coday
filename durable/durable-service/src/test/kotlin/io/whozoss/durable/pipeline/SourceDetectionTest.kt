package io.whozoss.durable.pipeline

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.datadog.DatadogLogsAdapter
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.jira.JiraAdapter
import io.whozoss.durable.support.FakeAppTools
import io.whozoss.durable.support.FakeDatadog
import io.whozoss.durable.support.FakeJira
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceDetectionTest {
    private val datadog = DatadogLogsAdapter(FakeDatadog(), DurableProperties())
    private val jira = JiraAdapter(DurableProperties(), FakeJira(), FakeAppTools())

    // Registered in reverse order on purpose: detection follows the kind order, not the registration one.
    private val adapters = SourceAdapters(listOf(jira, datadog))

    private fun kindOf(input: String) = adapters.detect(input)?.kind

    @Test
    fun `a Datadog dashboard URL is detected on any Datadog site`() {
        listOf(
            "https://app.datadoghq.com/dashboard/abc-def-ghi/my-dashboard",
            "https://app.datadoghq.eu/dashboard/abc-def-ghi/my-dashboard?fromUser=false",
            "https://us3.datadoghq.com/dashboard/abc-def-ghi",
            "https://ap1.datadoghq.com/dashboard/abc-def-ghi",
            "https://app.ddog-gov.com/dashboard/abc-def-ghi",
            "  https://app.datadoghq.com/dashboard/abc-def-ghi  ",
        ).forEach { assertEquals(SourceKind.DATADOG_LOGS, kindOf(it), it) }
    }

    @Test
    fun `a bare Datadog dashboard id is detected`() {
        assertEquals(SourceKind.DATADOG_LOGS, kindOf("abc-def-ghi"))
    }

    @Test
    fun `a Jira filter URL, a JQL URL and a dashboard URL are detected as Jira`() {
        assertEquals(SourceKind.JIRA, kindOf("https://acme.atlassian.net/issues/?filter=10042"))
        assertEquals(SourceKind.JIRA, kindOf("https://acme.atlassian.net/issues/?jql=project%20%3D%20PROJ"))
        assertEquals(SourceKind.JIRA, kindOf("https://acme.atlassian.net/jira/dashboards/10100"))
        assertEquals(SourceKind.JIRA, kindOf("https://jira.example.com/browse/CS-12"))
        assertEquals(SourceKind.JIRA, kindOf("https://jira.example.com/secure/Dashboard.jspa?filter=10042"))
    }

    @Test
    fun `a raw JQL is detected as Jira`() {
        listOf(
            "project = PROJ AND type = Bug",
            "assignee = currentUser() ORDER BY created DESC",
            "status in (Open, Reopened)",
            "STATUS NOT IN (Done)",
            "labels is EMPTY",
            "fixVersion != 1.2",
            "summary ~ crash AND project=CS",
        ).forEach { assertEquals(SourceKind.JIRA, kindOf(it), it) }
    }

    @Test
    fun `garbage is not recognised and resolve refuses it listing what can be pasted`() {
        listOf("", "   ", "hello world, nothing to see", "https://example.com/some/page", "abc-def").forEach {
            assertNull(kindOf(it), it)
        }

        val e = assertFailsWith<IllegalArgumentException> { adapters.resolve(null, "hello world") }
        val message = e.message!!
        assertTrue(message.startsWith("Unrecognised address: paste "))
        assertTrue(datadog.inspectHint in message && jira.inspectHint in message)
        assertTrue("; " in message)
    }

    @Test
    fun `resolve detects the kind when none is given and an explicit kind wins over detection`() {
        assertEquals(SourceKind.JIRA, adapters.resolve(null, "project = PROJ").kind)
        assertEquals(SourceKind.DATADOG_LOGS, adapters.resolve(null, "abc-def-ghi").kind)
        // The caller said Jira: even a Datadog-looking text goes to the Jira adapter.
        assertEquals(SourceKind.JIRA, adapters.resolve(SourceKind.JIRA, "abc-def-ghi").kind)
        assertEquals(SourceKind.DATADOG_LOGS, adapters.resolve(SourceKind.DATADOG_LOGS, "project = PROJ").kind)
    }

    @Test
    fun `every adapter gives examples that it recognises itself`() {
        listOf(datadog, jira).forEach { adapter ->
            assertTrue(adapter.examples.isNotEmpty())
            adapter.examples.forEach { assertEquals(adapter.kind, adapters.detect(it)?.kind, it) }
        }
    }
}
