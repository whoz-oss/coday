package io.whozoss.durable.factory

import com.sun.net.httpserver.HttpServer
import io.whozoss.durable.config.DurableProperties
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What [FactoryClient] really asks Factory for the lists the Factory executions source reads: the route (the workstream facade, not the generic
 * one), the explicit `limit` (the facade defaults to 50 and caps at 200) and the `truncated` flag it hands back. A loopback JDK server, no mock.
 */
class FactoryClientRouteTest {
    private val requests = CopyOnWriteArrayList<String>()
    private var body = """{"data":{"items":[],"truncated":false}}"""
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            requests += exchange.requestURI.toString()
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val client = FactoryClient(DurableProperties(factory = DurableProperties.Factory(url = "http://127.0.0.1:${server.address.port}")))

    @AfterTest
    fun stop() = server.stop(0)

    @Test
    fun `the workflow list is the facade of the workstream, always with an explicit limit of at most 200, and its truncated flag is kept`() {
        body = """{"data":{"items":[{"workflowId":"wf-1","workflowType":"bug-fix","title":"t","status":"running","revision":3}],"truncated":true}}"""

        val read = client.listWorkflows("ns", 500)

        assertEquals(listOf("/api/factory/workstream-service/workflows?namespaceId=ns&limit=200"), requests.toList())
        assertTrue(read.truncated, "Factory said it cut the list")
        assertEquals(listOf("wf-1"), read.items.map { it.workflowId })
        // Nothing but the configured server was asked: no URL comes from data.
        assertFalse(requests.any { it.startsWith("http") })
    }

    @Test
    fun `a smaller limit is sent as is and a list longer than asked is truncated here, never silently`() {
        body = """{"data":{"items":[{"workflowId":"a","status":"running"},{"workflowId":"b","status":"running"}],"truncated":false}}"""

        val read = client.listWorkflows("ns", 1)

        assertEquals("/api/factory/workstream-service/workflows?namespaceId=ns&limit=1", requests.single())
        assertEquals(1, read.items.size)
        assertTrue(read.truncated)
    }

    @Test
    fun `the registry of workstreams is read on the configured server, from a list or an items envelope, and an unexpected answer fails instead of being empty`() {
        body = """[{"workstreamId":"payments","slug":"payments","name":"Payments","status":"active","namespaceId":" 0f8fad5b-d9cb-469f-a165-70867728950e "},{"slug":"billing","title":"Billing","status":"paused"}]"""

        val read = client.listWorkstreams()

        assertEquals(listOf("/api/factory/workstreams"), requests.toList())
        assertFalse(read.truncated)
        assertEquals(listOf("payments", "billing"), read.items.map { it.workstreamId })
        assertEquals("Payments", read.items[0].name)
        assertEquals("0f8fad5b-d9cb-469f-a165-70867728950e", read.items[0].namespaceId)
        assertEquals(null, read.items[1].namespaceId)
        assertEquals("Billing", read.items[1].name)

        body = """{"items":[{"workstreamId":"w","status":"active"}]}"""
        assertEquals(listOf("w"), client.listWorkstreams().items.map { it.workstreamId })

        body = """{"data":{"unexpected":true}}"""
        assertFailsWith<FactoryReadException> { client.listWorkstreams() }
        body = """[{"status":"active"}]"""
        assertFailsWith<FactoryReadException> { client.listWorkstreams() }
    }

    @Test
    fun `the detail lists keep the truncated flag Factory sends`() {
        body = """{"data":{"items":[{"attemptId":"a1","stepId":"s","attemptNumber":1,"status":"waiting_human"}],"truncated":true}}"""
        assertTrue(client.attempts("ns", "wf-1").truncated)
        assertEquals("/api/factory/workstream-service/workflows/wf-1/attempts?namespaceId=ns", requests.last())

        body = """{"data":{"items":[{"interactionId":"i-1","stepId":"s","prompt":"ok?"}],"truncated":true}}"""
        assertTrue(client.openInteractions("ns", "wf-1").truncated)
        assertEquals("/api/factory/workstream-service/workflows/wf-1/human-actions?namespaceId=ns", requests.last())
    }
}
