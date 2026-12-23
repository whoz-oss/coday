package io.whozoss.environments

import com.sun.net.httpserver.HttpServer
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.net.InetSocketAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class HttpGatewayTest {
    private val releases = AtomicInteger()
    private val starts = AtomicInteger()
    private val requests = AtomicInteger()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private fun mvc(available: Boolean = true) = MockMvcBuilders.standaloneSetup(
        HttpGateway(object : EnvironmentControl {
            override fun acquire(auth: String, profile: String, method: String): Lease {
                if (!available) throw ControlFailure(503)
                if (profile == "readonly" && method == "POST") throw ControlFailure(405)
                assertEquals("Bearer test", auth)
                starts.incrementAndGet()
                return Lease(UUID.randomUUID(), URI("http://127.0.0.1:${server.address.port}"), "/app/", 60)
            }
            override fun renew(auth: String, profile: String, id: UUID) = Unit
            override fun release(auth: String, profile: String, id: UUID) { releases.incrementAndGet() }
        }),
    ).build()

    @BeforeTest fun start() {
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            val headers = exchange.requestHeaders
            val response = exchange.responseHeaders
            response.add("Set-Cookie", "secret=hidden")
            response.add("Content-Type", "application/octet-stream")
            val bytes = exchange.requestBody.readAllBytes()
            val status = when {
                listOf("Cookie", "Authorization", "X-User-Id", "Forwarded").any { headers.getFirst(it) != null } -> 403
                exchange.requestURI.path == "/app/redirect" -> {
                    response.add("Location", "/app/other")
                    302
                }
                exchange.requestURI.path == "/app/events" -> {
                    response.set("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { it.write("data: test\n\n".toByteArray()) }
                    return@createContext
                }
                exchange.requestMethod == "POST" && exchange.requestURI.toString() == "/app/files?x=a%2Bb" -> 201
                else -> 404
            }
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterTest fun close() = server.stop(0)

    @Test fun `refusals before provisioning`() {
        val client = mvc()
        assertEquals(401, client.perform(get("/services/example/files").header("X-User-Id", "alice")).andReturn().response.status)
        assertEquals(405, client.perform(post("/services/readonly/files").header("Authorization", "Bearer test")).andReturn().response.status)
        assertEquals(503, mvc(false).perform(get("/services/example/files").header("Authorization", "Bearer test")).andReturn().response.status)
        assertEquals(0, starts.get())
        assertEquals(0, requests.get())
    }

    @Test fun `binary round trip and raw query without credentials`() {
        val payload = ByteArray(40000) { it.toByte() }
        val result = mvc().perform(post(URI("/services/example/files?x=a%2Bb"))
            .header("Authorization", "Bearer test").header("Cookie", "session=private")
            .header("X-User-Id", "bob").header("Forwarded", "for=hidden")
            .contentType("application/octet-stream").content(payload)).andReturn().response
        assertEquals(201, result.status)
        assertNull(result.getHeader("Set-Cookie"))
        assertContentEquals(payload, result.contentAsByteArray)
        assertEquals(1, requests.get())
    }

    @Test fun `no redirect and no upstream location disclosure`() {
        val result = mvc().perform(get("/services/example/redirect").header("Authorization", "Bearer test")).andReturn().response
        assertEquals(502, result.status)
        assertNull(result.getHeader("Location"))
        assertEquals(1, requests.get())
    }

    @Test fun `event stream ends before the lease is released`() {
        val result = mvc().perform(get("/services/example/events").header("Authorization", "Bearer test")).andReturn().response
        assertEquals(200, result.status)
        assertEquals("data: test\n\n", result.contentAsString)
        assertEquals(1, releases.get())
    }
}
