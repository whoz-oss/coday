package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.pipeline.UnauthenticatedException
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentCredentialsTest {
    private val aliceHash = AgentCredentials.hash("alice-secret")
    private val bobHash = AgentCredentials.hash("bob-secret")

    private fun credentials(raw: String) =
        AgentCredentials(DurableProperties(security = DurableProperties.Security(agentCredentials = raw)))

    @Test
    fun `the owner is the one of the credential, from a bearer header only`() {
        val c = credentials("alice@acme.com=$aliceHash, bob@acme.com=$bobHash")

        assertEquals("alice@acme.com", c.require("Bearer alice-secret"))
        assertEquals("bob@acme.com", c.require("bearer  bob-secret "))
    }

    @Test
    fun `a missing, unknown or non bearer credential is refused, never guessed`() {
        val c = credentials("alice@acme.com=$aliceHash")

        assertFailsWith<UnauthenticatedException> { c.require(null) }
        assertFailsWith<UnauthenticatedException> { c.require("") }
        assertFailsWith<UnauthenticatedException> { c.require("Bearer ") }
        assertFailsWith<UnauthenticatedException> { c.require("Basic alice-secret") }
        assertFailsWith<UnauthenticatedException> { c.require("Bearer nobody-secret") }
        // The hash itself is not the credential.
        assertFailsWith<UnauthenticatedException> { c.require("Bearer $aliceHash") }
    }

    @Test
    fun `without configured credentials steering is disabled`() {
        val c = credentials("")

        assertFalse(c.configured)
        val refused = assertFailsWith<UnauthenticatedException> { c.require("Bearer anything") }
        assertTrue("disabled" in refused.message!!, refused.message)
    }

    @Test
    fun `a malformed table fails at startup without echoing a secret`() {
        val notAHash = assertFailsWith<IllegalArgumentException> { credentials("alice@acme.com=alice-secret") }
        assertTrue("alice-secret" !in notAHash.message!!, notAHash.message)
        assertFailsWith<IllegalArgumentException> { credentials("no-separator") }
        assertFailsWith<IllegalArgumentException> { credentials("a=$aliceHash,b=$aliceHash") }
    }
}

/**
 * The static `DURABLE_API_TOKEN` is the trusted service credential (scheduled Durablay, cockpit). A personal steering
 * credential must open NOTHING the filter protects: only the steering routes, which check it themselves.
 */
class ApiTokenFilterTest {
    private val filter = ApiTokenFilter(
        DurableProperties(
            security = DurableProperties.Security(
                apiToken = "static-token",
                agentCredentials = "alice=${AgentCredentials.hash("alice-secret")}",
            ),
        ),
    )

    /** Status of the answer; 200 means the chain was reached (OncePerRequestFilter skips what shouldNotFilter excludes). */
    private fun status(uri: String, authorization: String? = null): Int {
        val request = MockHttpServletRequest("POST", uri).apply {
            requestURI = uri
            authorization?.let { addHeader("Authorization", it) }
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(request, response, chain)
        return if (chain.request != null) 200 else response.status
    }

    private val technicalRoutes = listOf(
        "/api/durable/agent/sweeps",
        "/api/durable/agent/incidents/i1/ticket",
        "/api/durable/agent/incidents/i1/workflow",
        "/api/durable/agent/incidents/i1/skip",
        "/api/durable/agent/pull-requests",
        "/api/durable/agent/sweeps/s1/complete",
    )
    private val cockpitRoutes = listOf(
        "/api/durable/watches", "/api/durable/watches/w1/stop", "/api/durable/watches/w1/start",
        "/api/durable/inspect", "/api/durable/connections/probe", "/api/durable/incidents/i1/resolve",
    )

    @Test
    fun `a personal steering token opens no technical sweep route`() {
        technicalRoutes.forEach { route ->
            assertEquals(401, status(route, "Bearer alice-secret"), "personal token accepted on $route")
            assertEquals(401, status(route), "no credential accepted on $route")
        }
    }

    @Test
    fun `a personal steering token opens no cockpit route`() {
        cockpitRoutes.forEach { route -> assertEquals(401, status(route, "Bearer alice-secret"), route) }
    }

    @Test
    fun `the scheduled integration keeps working with the static service token, unchanged`() {
        technicalRoutes.forEach { route -> assertEquals(200, status(route, "Bearer static-token"), route) }
        cockpitRoutes.forEach { route -> assertEquals(200, status(route, "Bearer static-token"), route) }
    }

    @Test
    fun `a personal token cannot reach a technical route through the steering prefix`() {
        // The servlet container normalises these onto /api/durable/agent/...; the exemption only covers a strict match.
        listOf(
            "/api/durable/steering/../agent/sweeps",
            "/api/durable/steering/%2e%2e/agent/sweeps",
            "/api/durable/steering/./../agent/sweeps",
            "/api/durable/steering/watches/..%2f..%2fagent/sweeps",
            "/api/durable/steering/watches;x=1/../../agent/sweeps",
        ).forEach { uri -> assertEquals(401, status(uri, "Bearer alice-secret"), uri) }
    }

    @Test
    fun `only the strict steering routes are left to their own authentication`() {
        listOf(
            "/api/durable/steering/watches", "/api/durable/steering/watches/w-1/start",
            "/api/durable/steering/watches/w_1/items", "/api/durable/steering/sources/inspect",
        ).forEach { assertTrue(ApiTokenFilter.isSteeringRoute(it), it) }
        listOf(
            "/api/durable/steering", "/api/durable/agent/sweeps", "/api/durable/steering/../agent/sweeps",
            "/api/durable/steering/%2e%2e/x", "/api/durable/steeringx/watches", "/api/durable/watches",
        ).forEach { assertFalse(ApiTokenFilter.isSteeringRoute(it), it) }
    }

    @Test
    fun `the contract stays public`() {
        assertEquals(200, status(ApiTokenFilter.OPENAPI_PATH))
    }

    @Test
    fun `with no static token configured the filter lets everything through (loopback deployment, as before)`() {
        val open = ApiTokenFilter(DurableProperties())
        val request = MockHttpServletRequest("POST", "/api/durable/agent/sweeps").apply { requestURI = "/api/durable/agent/sweeps" }
        val chain = MockFilterChain()
        open.doFilter(request, MockHttpServletResponse(), chain)
        assertTrue(chain.request != null)
    }
}
