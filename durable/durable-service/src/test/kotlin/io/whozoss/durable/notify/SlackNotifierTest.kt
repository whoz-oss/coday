package io.whozoss.durable.notify

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.domain.DurableSettings
import io.whozoss.durable.support.InMemorySettingsRepository
import io.whozoss.durable.support.FakeAppTools
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackNotifierTest {
    private val mapper = jacksonObjectMapper()

    @Test
    fun `without a bot token in durable, SlackNotifier sends through AgentOS SLACK__postMessage as the watch owner`() {
        val tools = FakeAppTools { tool, _ ->
            if (tool == "SLACK__postMessage") {
                AppToolResult(true, """{"ok":true,"ts":"123.456"}""")
            } else {
                AppToolResult(false, "", errorType = "TOOL_NOT_AVAILABLE")
            }
        }
        val notifier = SlackNotifier(DurableProperties(), mapper, tools)

        assertTrue(notifier.send("#alerts", "1 critical incident", "ns-1", "alice"))

        val (owner, tool, payload) = tools.calls.single()
        assertEquals("alice", owner)
        assertEquals("SLACK__postMessage", tool)
        @Suppress("UNCHECKED_CAST")
        val body = payload["body"] as Map<String, Any?>
        assertEquals("#alerts", body["channel"])
        assertEquals("1 critical incident", body["text"])
        assertEquals(false, body["unfurl_links"])
    }

    @Test
    fun `settings changed at runtime select the next AgentOS Slack tool`() {
        val repository = InMemorySettingsRepository()
        val settings = DurableSettingsService(DurableProperties(), repository)
        val tools = FakeAppTools { _, _ -> AppToolResult(true, "{\"ok\":true}") }
        val notifier = SlackNotifier(DurableProperties(), mapper, tools, settings)

        settings.update(DurableSettings(slackIntegration = "TEAM_SLACK", slackTool = "send"))
        assertTrue(notifier.send("#alerts", "hi", "ns-1", "alice"))

        assertEquals("TEAM_SLACK__send", tools.calls.single().second)
    }

    @Test
    fun `a Slack API error (ok false) or transport error returns false so the action is retried, while missing integration is logged only`() {
        val refusedTools = FakeAppTools { _, _ -> AppToolResult(true, """{"ok":false,"error":"channel_not_found"}""") }
        assertFalse(SlackNotifier(DurableProperties(), mapper, refusedTools).send("#nope", "hi", "ns-1", "alice"))

        val unconfiguredTools = FakeAppTools { _, _ -> AppToolResult(false, "", errorType = "TOOL_NOT_AVAILABLE", errorMessage = "No SLACK integration") }
        assertTrue(SlackNotifier(DurableProperties(), mapper, unconfiguredTools).send("#alerts", "hi", "ns-1", "alice"))
    }
}
