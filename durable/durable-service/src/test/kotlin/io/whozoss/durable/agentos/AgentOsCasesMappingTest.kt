package io.whozoss.durable.agentos

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import io.whozoss.durable.config.DurableProperties
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The `AgentFinishedEvent` shape AgentOS serialises (`type` = class name, `contextTokens`, `contextWindow`) is mapped as the rotation reads it. */
class AgentOsCasesMappingTest {
    private val mapper = jacksonObjectMapper()
    private var body = "[]"
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        start()
    }

    @AfterTest
    fun stop() = server.stop(0)

    private val cases = HttpAgentOsCases(DurableProperties(agentos = DurableProperties.AgentOs(url = "http://127.0.0.1:${server.address.port}")))

    @Test
    fun `an AgentFinishedEvent keeps its type and its context metrics, absent metrics stay null`() {
        body = mapper.writeValueAsString(
            listOf(
                mapOf("id" to "a1", "type" to "AgentFinishedEvent", "agentName" to "Supervisor", "contextTokens" to 720, "contextWindow" to 1000, "llmUsage" to mapOf("inputTokens" to 5)),
                mapOf("id" to "a2", "type" to "AgentFinishedEvent", "agentName" to "Supervisor"),
                mapOf("id" to "s1", "type" to "CaseStatusEvent", "status" to "PENDING"),
            ),
        )

        val events = cases.events("c1", "alice")

        assertEquals(listOf("AgentFinishedEvent", "AgentFinishedEvent", "CaseStatusEvent"), events.map { it.type })
        assertEquals(720L, events[0].contextTokens)
        assertEquals(1000L, events[0].contextWindow)
        assertNull(events[1].contextTokens)
        assertNull(events[1].contextWindow)
        assertEquals("PENDING", events[2].status)
    }
}
