package io.whozoss.durable.agentos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.support.MutableClock
import org.springframework.web.client.HttpClientErrorException
import java.net.InetSocketAddress
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [AgentOsClient.upsert] against a local HTTP server standing for AgentOS. */
class AgentOsClientTest {
    private val mapper = jacksonObjectMapper()
    private val now = Instant.parse("2026-01-01T10:00:00Z")

    /** ("METHOD /path", body) of every request, in order. */
    private val requests = mutableListOf<Pair<String, JsonNode?>>()
    private var reply: (String) -> Pair<Int, Any?> = { 404 to null }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val raw = exchange.requestBody.readAllBytes()
            val call = "${exchange.requestMethod} ${exchange.requestURI.path}"
            synchronized(requests) { requests.add(call to raw.takeIf { it.isNotEmpty() }?.let { mapper.readTree(it) }) }
            val (status, payload) = reply(call)
            val bytes = payload?.let { mapper.writeValueAsBytes(it) } ?: ByteArray(0)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        start()
    }

    @AfterTest
    fun stop() = server.stop(0)

    private val client = AgentOsClient(
        DurableProperties(agentos = DurableProperties.AgentOs(url = "http://127.0.0.1:${server.address.port}", agentConfigId = "agent-1")),
        mapper,
        MutableClock(now),
    )

    private val watch = Watch(id = "w1234567-aaaa", name = "Jira JQL", namespaceId = "ns", createdAt = now, updatedAt = now)
    private val spName = "coday-durable · Jira JQL · w1234567"
    private val me = 200 to mapOf("id" to "u1")

    private fun calls() = requests.map { it.first }

    @Test
    fun `a ScheduledPrompt tagged with the watch id is adopted and updated, nothing is created`() {
        reply = { call ->
            when (call) {
                "GET /api/users/me" -> me
                "POST /api/scheduled-prompts/search" -> 200 to listOf(
                    mapOf("id" to "sp-other", "name" to "x", "removed" to false, "externalMetadata" to mapOf("codayDurableWatchId" to "other")),
                    mapOf("id" to "sp-9", "name" to "old name", "removed" to false, "externalMetadata" to mapOf("codayDurableWatchId" to watch.id)),
                )
                "GET /api/scheduled-prompts/sp-9" -> 200 to mapOf("id" to "sp-9", "namespaceId" to "ns", "userId" to "u1", "agentConfigId" to "agent-1")
                "PUT /api/scheduled-prompts/sp-9" -> 200 to mapOf("id" to "sp-9")
                else -> 404 to null
            }
        }

        assertEquals("sp-9", client.upsert(watch, enabled = true))

        assertTrue("POST /api/scheduled-prompts" !in calls())
        assertEquals(1, calls().count { it == "GET /api/users/me" })
        assertEquals(spName, requests.single { it.first == "PUT /api/scheduled-prompts/sp-9" }.second!!.path("name").asText())
    }

    @Test
    fun `a 409 caused by an orphan Prompt removes it and creates again once`() {
        var posts = 0
        reply = { call ->
            when (call) {
                "GET /api/users/me" -> me
                "POST /api/scheduled-prompts/search" -> 200 to emptyList<Any>()
                "POST /api/scheduled-prompts" -> if (++posts == 1) 409 to mapOf("message" to "A prompt named 'x' already exists") else 201 to mapOf("id" to "sp-new")
                "POST /api/prompts/search" -> 200 to listOf(
                    mapOf("id" to "p-agent", "name" to "scheduled--x", "title" to spName, "agentConfigId" to "agent-1"),
                    mapOf("id" to "p-other", "name" to "scheduled--y", "title" to "another", "agentConfigId" to null),
                    mapOf("id" to "p1", "name" to "scheduled--coday-durable-jira-jql-w1234567", "title" to spName, "agentConfigId" to null),
                )
                "DELETE /api/prompts/p1" -> 204 to null
                else -> 404 to null
            }
        }

        assertEquals("sp-new", client.upsert(watch, enabled = true))

        assertEquals(
            listOf(
                "POST /api/scheduled-prompts/search", "POST /api/scheduled-prompts", "POST /api/prompts/search",
                "DELETE /api/prompts/p1", "POST /api/scheduled-prompts",
            ),
            calls().filter { it != "GET /api/users/me" },
        )
        assertEquals(1, calls().count { it == "GET /api/users/me" })
    }

    @Test
    fun `schedule reads enabled, nextRunAt and lastRunAt of the ScheduledPrompt`() {
        reply = { call ->
            if (call == "GET /api/scheduled-prompts/sp-1") {
                200 to mapOf("id" to "sp-1", "enabled" to true, "nextRunAt" to "2026-01-01T10:05:00Z", "lastRunAt" to null)
            } else {
                404 to null
            }
        }

        val state = client.schedule(watch.copy(scheduledPromptId = "sp-1"))

        assertEquals(ScheduleState(true, Instant.parse("2026-01-01T10:05:00Z"), null), state)
    }

    @Test
    fun `schedule is null without ScheduledPrompt id and when AgentOS fails`() {
        reply = { 500 to null }

        assertNull(client.schedule(watch))
        assertTrue(requests.isEmpty())
        assertNull(client.schedule(watch.copy(scheduledPromptId = "sp-1")))
    }

    @Test
    fun `the prompt of a scheduled run is the JSON payload of the AgentLoop, with the watch id and no act`() {
        val prompt = AgentOsClient.sweepPrompt(watch)

        // Exactly what AgentOS' AgentLoop reads from the triggering message (after it strips the leading @agentName mention).
        val payload = mapper.readTree(prompt)
        assertEquals("CODAY_DURABLE__run_log_sweep", payload.path("search").path("tool").asText())
        assertEquals(watch.id, payload.path("search").path("params").path("body").path("watchId").asText())
        assertTrue(payload.path("act").isMissingNode, "no act: the loop only triggers the sweep")
        assertEquals(setOf("search"), payload.fieldNames().asSequence().toSet())
        // And what is sent to AgentOS is that text.
        reply = { call ->
            when (call) {
                "GET /api/users/me" -> me
                "POST /api/scheduled-prompts/search" -> 200 to emptyList<Any>()
                "POST /api/scheduled-prompts" -> 201 to mapOf("id" to "sp-1")
                else -> 404 to null
            }
        }
        client.upsert(watch, enabled = true)
        assertEquals(prompt, requests.single { it.first == "POST /api/scheduled-prompts" }.second!!.path("promptContent").asText())
    }

    @Test
    fun `a 409 without orphan Prompt is not masked`() {
        reply = { call ->
            when (call) {
                "GET /api/users/me" -> me
                "POST /api/scheduled-prompts/search", "POST /api/prompts/search" -> 200 to emptyList<Any>()
                "POST /api/scheduled-prompts" -> 409 to mapOf("message" to "A prompt named 'x' already exists")
                else -> 404 to null
            }
        }

        assertFailsWith<HttpClientErrorException.Conflict> { client.upsert(watch, enabled = true) }

        assertEquals(1, calls().count { it == "POST /api/scheduled-prompts" })
        assertTrue(calls().none { it.startsWith("DELETE") })
    }

    @Test
    fun `namespaces lists id, name and default, sorted by name, skipping entries without id`() {
        reply = { call ->
            if (call == "GET /api/namespaces") {
                200 to listOf(
                    mapOf("id" to "ns-b", "name" to "Beta", "role" to "MEMBER"),
                    mapOf("id" to "ns-a", "name" to "alpha", "default" to true, "role" to "ADMIN"),
                    mapOf("name" to "no id"),
                    mapOf("id" to "ns-c"),
                )
            } else {
                404 to null
            }
        }

        assertEquals(
            listOf(
                AgentOsNamespaceOption("ns-a", "alpha", true),
                AgentOsNamespaceOption("ns-b", "Beta", false),
                AgentOsNamespaceOption("ns-c", "ns-c", false),
            ),
            client.namespaces("alice"),
        )
    }

    @Test
    fun `agents lists the agents of the namespace sorted by name and leaves out FILESYSTEM ones`() {
        reply = { call ->
            if (call == "GET /api/agent-configs/by-parentId/ns-1") {
                200 to listOf(
                    mapOf("id" to "a2", "name" to "Zed", "namespaceId" to "ns-1", "description" to "last"),
                    mapOf("id" to "a1", "name" to "Durablay", "namespaceId" to null),
                    mapOf("id" to "a3", "name" to "FromDisk", "source" to "FILESYSTEM"),
                    mapOf("id" to "a4", "name" to "Stored", "source" to "DATABASE"),
                    mapOf("id" to "a5"),
                )
            } else {
                404 to null
            }
        }

        assertEquals(
            listOf(
                AgentOsAgentOption("a1", "Durablay"),
                AgentOsAgentOption("a4", "Stored"),
                AgentOsAgentOption("a2", "Zed", "ns-1", "last"),
            ),
            client.agents("ns-1", "alice"),
        )
    }

    @Test
    fun `the directory answers empty, never fails, when AgentOS does not answer or no namespace is given`() {
        reply = { 500 to null }

        assertTrue(client.namespaces("alice").isEmpty())
        assertTrue(client.agents("ns-1", "alice").isEmpty())

        requests.clear()
        assertTrue(client.agents("  ", "alice").isEmpty())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `recurrence maps everyMinutes to AgentOS unit and interval`() {
        assertEquals("MINUTE" to 15, AgentOsClient.toAgentOsRecurrence(15))
        assertEquals("MINUTE" to 59, AgentOsClient.toAgentOsRecurrence(59))
        assertEquals("HOUR" to 1, AgentOsClient.toAgentOsRecurrence(60))
        assertEquals("HOUR" to 12, AgentOsClient.toAgentOsRecurrence(720))
        assertEquals("DAY" to 1, AgentOsClient.toAgentOsRecurrence(1440))
        assertFailsWith<IllegalArgumentException> { AgentOsClient.toAgentOsRecurrence(0) }
        assertFailsWith<IllegalArgumentException> { AgentOsClient.toAgentOsRecurrence(90) }
        assertFailsWith<IllegalArgumentException> { AgentOsClient.toAgentOsRecurrence(1441) }

        reply = { call ->
            when (call) {
                "GET /api/users/me" -> me
                "POST /api/scheduled-prompts/search" -> 200 to emptyList<Any>()
                "POST /api/scheduled-prompts" -> 201 to mapOf("id" to "sp-1")
                else -> 404 to null
            }
        }
        client.upsert(watch, enabled = true)
        val rec = requests.single { it.first == "POST /api/scheduled-prompts" }.second!!.path("recurrence")
        assertEquals("MINUTE", rec.path("unit").asText())
        assertEquals(15, rec.path("interval").asInt())
        assertTrue(rec.path("every").isMissingNode)
    }

    @Test
    fun `models returns the dedicated supervisor models and queries by-namespaceId`() {
        reply = { call ->
            when (call) {
                "GET /api/ai-models/by-namespaceId/ns-1" -> 200 to listOf(
                    mapOf("alias" to "SMALL_SUPERVISOR", "apiModelName" to "claude-haiku"),
                    mapOf("alias" to "BIG_SUPERVISOR", "apiModelName" to "claude-sonnet"),
                    mapOf("alias" to "BIGGEST_SUPERVISOR", "apiModelName" to "claude-opus"),
                    mapOf("alias" to "SMALL", "apiModelName" to "claude-haiku"),
                )
                "GET /api/ai-models/platform" -> 200 to emptyList<Any>()
                else -> 404 to null
            }
        }

        assertEquals(
            listOf("BIGGEST_SUPERVISOR", "BIG_SUPERVISOR", "SMALL_SUPERVISOR"),
            client.models("ns-1", "alice"),
        )
        assertTrue("GET /api/ai-models/by-namespaceId/ns-1" in calls())
    }
}


